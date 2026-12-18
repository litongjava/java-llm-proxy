"""Matched Responses transports. All peers are local; only the client may resend over HTTP."""
import base64
import hashlib
import json
import os
import socket
import sqlite3
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
import zlib
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from codex_websocket_fixtures import PRELUDE, wire
from websocket_integration_test import create, event, frame, free_port, send_frame, USAGE


ROOT = Path(__file__).resolve().parents[1]
ROUTE = '/v1/responses'
DECLINE = 'websocket_not_supported'


class Proxy:
    def __init__(self, directory):
        self.directory = directory
        self.port = free_port()
        self.url = f'http://127.0.0.1:{self.port}'

    def call(self, path, body=None, session=None, headers=None):
        token = 'local-client' if session else 'local-admin'
        extra = {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token, **(headers or {})}
        if session:
            extra['X-Dcl-Session-Id'] = session
        req = urllib.request.Request(self.url + path, headers=extra,
                                     data=json.dumps(body).encode() if body is not None else None)
        with urllib.request.urlopen(req, timeout=65) as response:
            return response.read(), response.headers

    def configure(self, groups):
        self.call('/v8/management/config/api-keys', {'operation': 'PUT', 'value': groups})

    @contextmanager
    def socket(self, session, path=ROUTE, case='ok', auth='Authorization: Bearer local-client', deflate=False):
        with socket.create_connection(('127.0.0.1', self.port), timeout=65) as conn, conn.makefile('rwb') as stream:
            key = base64.b64encode(os.urandom(16)).decode()
            extensions = 'Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits\r\n' if deflate else ''
            stream.write((f'GET {path} HTTP/1.1\r\nHost: 127.0.0.1:{self.port}\r\nUpgrade: websocket\r\n'
                          f'Connection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n'
                          f'{extensions}X-Dcl-Session-Id: {session}\r\nX-Case: {case}\r\n{auth}\r\n\r\n').encode())
            stream.flush()
            status = stream.readline()
            assert b' 101 ' in status, status
            headers = {}
            while line := stream.readline().strip():
                name, value = line.split(b':', 1)
                headers[name.lower()] = value.strip()
            assert headers[b'x-llm-proxy-responses-websocket'] == b'1'
            if deflate:
                extension, *params = [part.strip() for part in headers[b'sec-websocket-extensions'].split(b';')]
                assert extension == b'permessage-deflate'
                assert sorted(params) == [b'client_no_context_takeover', b'server_no_context_takeover']
            else:
                assert b'sec-websocket-extensions' not in headers
            yield stream

    def records(self, session):
        with sqlite3.connect(self.directory/'proxy.db') as db:
            return [json.loads(row[0]) for row in db.execute('SELECT body FROM requests WHERE session_id=? ORDER BY rowid', (session,))]

    @contextmanager
    def running(self, log=subprocess.DEVNULL):
        args = ['java', '-jar', str(ROOT/'target/java-llm-proxy-1.0.0.jar'), '--server.address=127.0.0.1',
                f'--server.port={self.port}', f'--proxy.data-dir={self.directory}', f'--proxy.config={self.directory}/config.yaml',
                f'--proxy.auth-dir={self.directory}/auth', '--proxy.management-token=local-admin',
                '--proxy.api-key=local-client', '--proxy.outbound-proxy=direct']
        process = subprocess.Popen(args, cwd=self.directory, stdout=log, stderr=log)
        try:
            for _ in range(150):
                assert process.poll() is None, 'isolated proxy exited'
                try:
                    self.call('/api/status')
                    break
                except OSError:
                    time.sleep(.1)
            else:
                raise TimeoutError('proxy startup')
            yield self
        finally:
            process.terminate()
            process.wait(timeout=15)


class Mock(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    gets, posts, turns, tunnels = [], [], [], []
    holding = threading.Event()
    cancelled = threading.Event()
    upgrading = threading.Event()
    upgrade_cancelled = threading.Event()

    def log_message(self, *args): pass

    def reply(self, status, value):
        data = json.dumps(value).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        self.posts.append((self.path, self.headers, body))
        self.reply(200, {'object': 'response', 'id': 'http-id', 'status': 'completed', 'output': [], 'usage': USAGE})

    def do_CONNECT(self):
        # Act as the tunneled peer on the same connection; never open a connection to the target.
        self.tunnels.append(self.path)
        self.send_response(200)
        self.end_headers()

    def do_GET(self):
        self.close_connection = True
        case = self.headers['X-Case']
        self.gets.append((self.path, self.headers))
        if self.path == '/api/responses':
            case = 'ok'
        if case.startswith('refuse'):
            return self.reply(int(case[-3:]), {'error': {'message': 'no upgrade'}})
        if case == 'no-length':
            self.send_response(405)
            self.end_headers()
            self.rfile.read(1)
            return
        if case == 'no-model':
            return self.reply(404, {'error': {'message': 'unknown model', 'code': 'model_not_found'}})
        if case in ('timeout', 'cancel-upgrade'):
            if case == 'cancel-upgrade': self.upgrading.set()
            self.rfile.read(1)
            if case == 'cancel-upgrade': self.upgrade_cancelled.set()
            return
        key = self.headers['Sec-WebSocket-Key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'
        self.send_response(101)
        self.send_header('Upgrade', 'websocket')
        self.send_header('Connection', 'Upgrade')
        self.send_header('Sec-WebSocket-Accept', base64.b64encode(hashlib.sha1(key.encode()).digest()).decode())
        if case == 'deflate':
            offer = self.headers['Sec-WebSocket-Extensions']
            assert offer.split(';')[0] == 'permessage-deflate' and ',' not in offer, offer
            self.send_header('Sec-WebSocket-Extensions', 'permessage-deflate')
            decoder = zlib.decompressobj(-15)
            encoder = zlib.compressobj(wbits=-15)
        self.end_headers()
        try:
            for index in range(20):
                compressed = self.rfile.peek(1)[:1] == b'\xc1'
                opcode, data = frame(self.rfile)
                if opcode != 1:
                    return
                assert compressed == (case == 'deflate')
                if compressed:
                    size = len(data)
                    data = decoder.decompress(data + b'\x00\x00\xff\xff')
                    assert size < len(data)
                    print(f'PASS: upstream permessage-deflate turn {index + 1}: {len(data)} -> {size} bytes')
                body = json.loads(data)
                self.turns.append((self.headers['X-Dcl-Session-Id'], body))
                action = body['input']
                if case in ('deflate', 'plain'):
                    reply = {'type': 'response.completed', 'response': {'id': f'r{index}', 'usage': USAGE}}
                    if index == 0:
                        reply['response']['output_text'] = 'answer ' * 512
                    if compressed:
                        encoded = encoder.compress(json.dumps(reply).encode()) + encoder.flush(zlib.Z_SYNC_FLUSH)
                        send_frame(self.wfile, encoded[:-4], opcode=0x41)
                    else:
                        send_frame(self.wfile, reply)
                    continue
                if action.startswith('after-'):
                    _, stage, action = action.split('-')
                    send_frame(self.wfile, {'created': {'type': 'response.created', 'response': {'id': 'partial'}},
                        'text': {'type': 'response.output_text.delta', 'delta': 'hello'},
                        'tool': {'type': 'response.output_item.done', 'output_index': 0,
                                 'item': {'type': 'function_call', 'call_id': 'call', 'name': 'tool', 'arguments': '{}'}}}[stage])
                if action.startswith('prelude-'):
                    action = action.removeprefix('prelude-')
                    for line in PRELUDE + [wire('rate_limits.updated'), wire('response.unknown.done'), wire('keepalive')]:
                        send_frame(self.wfile, line)
                if action == 'close':
                    return
                if action in ('silent', 'hold'):
                    if action == 'hold': self.holding.set()
                    self.rfile.read(1)
                    if action == 'hold': self.cancelled.set()
                    return
                if action == 'bad':
                    send_frame(self.wfile, b'{bad')
                elif action == 'binary':
                    send_frame(self.wfile, b'bytes', opcode=2)
                elif action == 'heartbeats':
                    for _ in range(35):
                        send_frame(self.wfile, wire('vendor.keepalive'))
                        time.sleep(.2)
                elif action == 'protocol':
                    send_frame(self.wfile, {'type': 'error', 'status': 400, 'error': {'code': 'protocol_error'}})
                elif action == 'model':
                    send_frame(self.wfile, {'type': 'response.failed', 'status_code': 400, 'response': {
                        'error': {'code': 'model_not_found', 'message': 'not included'}}})
                elif action == 'envelope':
                    send_frame(self.wfile, {'status': 403, 'error': {'code': 'denied'}})
                elif action == 'scalar':
                    send_frame(self.wfile, {'type': 'error', 'status': 401, 'error': 'denied'})
                elif action in ('401', '403', '429'):
                    send_frame(self.wfile, {'type': 'error', 'status': int(action), 'error': {'code': 'denied'}})
                else:
                    if action == 'telemetry':
                        send_frame(self.wfile, {'type': 'codex.rate_limits'})
                    send_frame(self.wfile, {'type': 'response.completed', 'response': {'id': f'r{index}', 'usage': USAGE}})
        except (ConnectionError, EOFError):
            pass


def decline(stream, reason):
    answer = event(stream)
    assert answer['type'] == 'error' and answer['status'] == 400, answer
    assert answer['error']['code'] == DECLINE and answer['error']['reason'] == reason, answer
    return answer['error']['fallback_id']


def exercise(proxy, base):
    group = {'name': 'Multi', 'prefix': 'group', 'force-model-prefix': True, 'keys': [{'api-key': 'dummy'}],
             'protocol-endpoints': {'responses': base+'/native', 'openai': base+'/wrong'}, 'default-protocol': 'openai',
             'headers': {'X-Group': 'shared', 'X-Copied': '$X-Dcl-Session-Id'}, 'disable-cooling': True}
    groups = {'multi-protocol': [group], 'codex': [{'name': 'API', 'base-url': base + '/api',
        'models': [{'name': 'api-model'}], 'keys': [{'api-key': 'api-test'}]}]}
    for section in ('openai-compatibility', 'claude', 'gemini'):
        groups[section] = [{'name': section, 'base-url': base + '/' + section, 'models': [{'name': section}],
                            'keys': [{'api-key': 'dummy'}]}]
    proxy.configure(groups)
    with proxy.socket('prefix', auth='x-api-key: local-client') as ws:
        create(ws, model='bare')
        answer = event(ws)
        assert answer['status'] == 503 and answer['error']['code'] == 'NO_PROVIDER', answer
        send_frame(ws, b'{bad', True)
        assert event(ws)['status'] == 400
        for name in ('openai-compatibility', 'claude', 'gemini'):
            create(ws, model=name)
            decline(ws, 'non_responses')
        assert not Mock.gets and not Mock.posts
        create(ws, model='group/good')
        assert event(ws)['response']['id'] == 'r0'
        path, headers = Mock.gets[-1]
        assert path == '/native/responses' and headers['X-Group'] == 'shared' and headers['X-Copied'] == 'prefix'
        assert headers['Authorization'] == 'Bearer dummy' and Mock.turns[-1][1]['model'] == 'good'
        nested = {'model': 'group/good', 'input': 'delta', 'previous_response_id': 'r0'}
        send_frame(ws, {'type': 'response.create', 'response': nested, 'previous_response_id': 'other'}, True)
        assert event(ws)['error']['code'] == 'previous_response_not_found' and len(Mock.turns) == 1
        send_frame(ws, {'type': 'response.create', 'response': nested}, True)
        assert event(ws)['response']['id'] == 'r1'
        assert Mock.turns[-1][1] == dict(nested, model='good', type='response.create')
        create(ws, model='api-model', previous='r0')
        assert event(ws)['error']['code'] == 'previous_response_not_found'
        assert len(Mock.turns) == 2
        create(ws, model='api-model')
        assert event(ws)['response']['id'] == 'r0'
        assert Mock.gets[-1][0] == '/api/responses' and Mock.gets[-1][1]['Authorization'] == 'Bearer api-test'
    with proxy.socket('no-length', case='no-length') as ws:
        start = time.monotonic()
        create(ws, model='group/no-length')
        decline(ws, 'upgrade_405')
        assert time.monotonic() - start < 1
    with proxy.socket('gateway') as ws:
        create(ws, 'scalar', 'group/gateway')
        answer = event(ws)
        assert answer == {'type': 'error', 'status': 401, 'error': 'denied'}, answer
        create(ws, 'telemetry', 'group/gateway')
        assert event(ws) == {'type': 'codex.rate_limits'}
        assert event(ws)['response']['id'] == 'r1'
    print('PASS: auth, prefixes, API group, native over non-native default, converted routes declined, account change')

    tools = [{'type': 'function', 'name': f'tool_{i}', 'description': 'Read source files. ' * 100} for i in range(19)]
    for case, downstream in (('deflate', False), ('plain', False), ('deflate', True), ('plain', True)):
        before = len(Mock.gets)
        with proxy.socket(case, case=case, deflate=downstream) as ws:
            body = {'type': 'response.create', 'model': 'group/compression', 'input': 'full', 'tools': tools}
            for i, value in enumerate(('full', 'delta', 'abc中🚀' * 180000, 'after large')):
                if i:
                    body.update(input=value, previous_response_id=f'r{i-1}')
                if downstream:
                    encoder = zlib.compressobj(wbits=-15)
                    payload = encoder.compress(json.dumps(body).encode()) + encoder.flush(zlib.Z_SYNC_FLUSH)
                    send_frame(ws, payload[:-4], masked=True, opcode=0x41)
                else:
                    send_frame(ws, body, True)
                # Only the first reply exceeds t-io's 1 KiB compression threshold.
                compressed = downstream and i == 0
                assert ws.peek(1)[:1] == (b'\xc1' if compressed else b'\x81')
                opcode, data = frame(ws)
                assert opcode == 1
                if compressed:
                    data = zlib.decompressobj(-15).decompress(data + b'\x00\x00\xff\xff')
                reply = json.loads(data)
                if i == 0:
                    assert reply['response']['output_text'] == 'answer ' * 512
                assert reply['response']['id'] == f'r{i}'
                assert Mock.turns[-1] == (case, dict(body, model='compression'))
            assert len(Mock.gets) == before + 1 and not Mock.posts
            assert 'permessage-deflate' in Mock.gets[-1][1]['Sec-WebSocket-Extensions']
    print('PASS: independent downstream/upstream deflate negotiation preserves tools and incremental input')

    def upgrade(args):
        position, code = args
        case = 'refuse' + str(code) if isinstance(code, int) else code
        model = f'group/{case}-{position}'
        with proxy.socket(f'{case}-{position}', '/backend-api/codex/responses', case) as ws:
            # A fresh upgrade can also happen after earlier successful turns on another endpoint.
            for i in range(position):
                create(ws, model='api-model', previous=f'r{i-1}' if i else None)
                assert event(ws)['response']['id'] == f'r{i}'
            start = time.monotonic()
            create(ws, model=model)
            if code in (401, 403, 429, 'no-model'):
                answer = event(ws)
                assert answer['error']['code'] == ('model_not_found' if code == 'no-model' else 'upstream_handshake_failed'), answer
                assert answer['status'] == (404 if code == 'no-model' else code)
                return
            decline(ws, 'upgrade_' + str(code))
            duration = time.monotonic() - start
            assert (4 <= duration < 6.5 if case == 'timeout' else duration < 1), (case, duration)
            print(f'PASS: {case} turn {position+1} {duration:.3f}s')
    codes = (400, 404, 405, 426, 500, 503, 401, 403, 429, 'no-model', 'timeout')
    with ThreadPoolExecutor(max_workers=3) as pool:
        list(pool.map(upgrade, [(i, code) for code in codes for i in range(3)]))
    assert not Mock.posts

    def loss(args):
        position, action, reason = args
        session = f'loss-{action}-{position}'
        model = 'group/' + session
        with proxy.socket(session) as ws:
            for i in range(position):
                create(ws, 'ok', model, f'r{i-1}' if i else None)
                assert event(ws)['response']['id'] == f'r{i}'
            start = time.monotonic()
            create(ws, action, model, f'r{position-1}' if position else None)
            decline(ws, reason)
            if reason == 'first_event_timeout':
                elapsed = time.monotonic() - start
                assert 4 <= elapsed <= 6.5, elapsed
                print(f'PASS: silent turn {position+1} {elapsed:.3f}s')
            assert len(proxy.records(session)) == position
            if position:
                create(ws, 'delta', model, f'r{position-1}')
                assert event(ws)['error']['code'] == 'previous_response_not_found'
    failures = [('silent', 'first_event_timeout'), ('close', 'closed_before_event')]
    failures += [(value, 'protocol_error') for value in ('bad', 'binary')]
    failures += [('prelude-' + action, reason) for action, reason in failures]
    failures.append(('prelude-heartbeats', 'first_event_timeout'))
    with ThreadPoolExecutor(max_workers=3) as pool:
        list(pool.map(loss, [(i, action, reason) for action, reason in failures for i in range(3)]))
    print('PASS: 27 losses on first/second/third turn; telemetry discarded, no deadline extension or duplicate usage')

    for stage in ('created', 'text', 'tool'):
        for loss_type in ('close', 'bad', 'binary'):
            case = f'after-{stage}-{loss_type}'
            with proxy.socket(case) as ws:
                create(ws, case, 'group/' + case)
                assert event(ws)['type'].startswith('response.')
                assert event(ws)['error']['code'] == 'websocket_error'
                assert len(proxy.records(case)) == 1
                assert sum(a == case for a, _ in Mock.turns) == 1
    for action in ('model', '401', '403', '429', 'envelope', 'protocol'):
        with proxy.socket('real-' + action) as ws:
            for pos in range(3):
                create(ws, action, 'group/real-' + action, f'r{2*pos-1}' if pos else None)
                answer = event(ws)
                code = {'model': 'model_not_found', 'protocol': 'protocol_error'}.get(action, 'denied')
                assert (answer.get('response') or answer)['error']['code'] == code, answer
                if pos < 2:
                    create(ws, 'ok', 'group/real-' + action)
                    assert event(ws)['response']['id'] == f'r{2*pos+1}'
    assert not Mock.posts
    print('PASS: no replay after created/text/tool, real model/account errors, no mixed transport')

    with proxy.socket('cancel-upgrade', case='cancel-upgrade') as ws:
        create(ws, model='group/upgrade')
        assert Mock.upgrading.wait(2)
        send_frame(ws, {'type': 'response.cancel'}, True)
        assert Mock.upgrade_cancelled.wait(2) and event(ws)['error']['code'] == 'response_cancelled'
        assert int(proxy.records('cancel-upgrade')[0]['status']) == 499
    with proxy.socket('cancel') as ws:
        create(ws, 'prelude-hold', 'group/hold')
        assert Mock.holding.wait(2)
        create(ws, 'concurrent', 'group/hold')
        assert event(ws)['error']['code'] == 'response_in_progress'
        send_frame(ws, {'type': 'response.cancel'}, True)
        assert event(ws)['error']['code'] == 'response_cancelled' and Mock.cancelled.wait(2)
        assert int(proxy.records('cancel')[0]['status']) == 499
        create(ws, 'fresh', 'group/hold')
        assert event(ws)['response']['id'] == 'r0'
    with proxy.socket('change') as ws:
        create(ws, model='group/change')
        assert event(ws)['response']['id'] == 'r0'
        create(ws, 'close', 'group/change', 'r0')
        decline(ws, 'closed_before_event')
    with proxy.socket('cache') as ws:
        before = len(Mock.gets)
        create(ws, model='group/change')
        decline(ws, 'cached_closed_before_event')
        assert len(Mock.gets) == before
        create(ws, model='group/other-model')
        assert event(ws)['response']['id'] == 'r0'
    time.sleep(3.1)  # Actual negative-cache expiry, not a server startup wait.
    with proxy.socket('retry') as ws:
        create(ws, model='group/change')
        assert event(ws)['response']['id'] == 'r0'
        group['responses-transport'] = 'http'
        proxy.configure(groups)
        before = len(Mock.gets), len(Mock.turns)
        create(ws, model='group/change', previous='r0')
        correlation = decline(ws, 'configured_http')
        assert before == (len(Mock.gets), len(Mock.turns)) and not Mock.posts
        body = {'model': 'group/change', 'input': [{'role': 'user', 'content': 'full input'}]}
        proxy.call(ROUTE, body, 'retry', {'X-LLM-Proxy-Fallback-Id': correlation})
        assert len(Mock.posts) == 1
        path, headers, payload = Mock.posts[0]
        assert path == '/native/responses' and headers['X-Group'] == 'shared' and headers['X-Copied'] == 'retry'
        assert headers['X-LLM-Proxy-Fallback-Id'] is None and payload == dict(body, model='change')
        rows = proxy.records('retry')
        assert len(rows) == 2 and rows[1]['fallbackReason'] == 'configured_http'
        assert [r['transport'] for r in rows] == [r['upstreamTransport'] for r in rows] == ['websocket', 'http']
        assert [sum(int(r[key]) for r in rows) for key in ('inputTokens', 'outputTokens', 'cachedTokens')] == [6, 10, 4]
        with sqlite3.connect(proxy.directory/'proxy.db') as db:
            assert db.execute('SELECT count(*) FROM usage_queue q JOIN requests r ON q.id=r.id WHERE session_id=?', ('retry',)).fetchone()[0] == 2
        group['responses-transport'] = 'auto'
        proxy.configure(groups)
    with proxy.socket('one-shot') as ws:
        create(ws, 'bad', 'group/one-shot')
        decline(ws, 'protocol_error')
        for _ in range(2):
            proxy.call(ROUTE, {'model': 'group/one-shot', 'input': 'full'}, 'one-shot')
        assert [row.get('fallbackReason') for row in proxy.records('one-shot')] == ['protocol_error', None]
    group['proxy-url'] = base
    group['protocol-endpoints']['responses'] = 'http://127.0.0.1:1/proxied'
    proxy.configure(groups)
    with proxy.socket('tunnel', '/tools/opencode/v1/responses') as ws:
        create(ws, 'ok', 'group/tunnel')
        assert event(ws)['response']['id'] == 'r0'
        assert Mock.tunnels == ['127.0.0.1:1'] and Mock.gets[-1][0] == '/proxied/responses'
    proxy.call(ROUTE, {'model': 'group/tunnel', 'input': 'full'}, 'tunnel')
    assert Mock.posts[-1][0] == 'http://127.0.0.1:1/proxied/responses'
    del group['proxy-url']
    group['protocol-endpoints']['responses'] = base + '/native'
    proxy.configure(groups)
    print('PASS: cancel, concurrent create, cache, config change, HTTP resend, usage exactly once, outbound proxy on both transports')

    # A large cold timeout must not poison another session or a live incremental socket.
    model = 'group/large-cold'
    full = {'model': model, 'input': 'silent', 'instructions': 'x' * (2 * 1024 * 1024)}
    with proxy.socket('cold') as ws:
        send_frame(ws, dict(full, type='response.create'), True)
        token = decline(ws, 'first_event_timeout')
    proxy.call(ROUTE, full, 'cold', {'X-LLM-Proxy-Fallback-Id': token})
    for session in ('other', 'cold'):
        with proxy.socket(session) as ws:
            create(ws, 'ok', model)
            assert event(ws)['response']['id'] == 'r0'
            send_frame(ws, dict(full, type='response.create', input='delta', previous_response_id='r0'), True)
            assert event(ws)['response']['id'] == 'r1'
    before = len(Mock.gets), len(Mock.turns), len(Mock.posts)
    with proxy.socket('cold') as ws:
        send_frame(ws, dict(full, type='response.create'), True)
        token = decline(ws, 'session_first_event_timeout')
        assert before == (len(Mock.gets), len(Mock.turns), len(Mock.posts))
    proxy.call(ROUTE, full, 'cold', {'X-LLM-Proxy-Fallback-Id': token})
    with proxy.socket('cold') as ws:
        send_frame(ws, dict(full, type='response.create', input='ok'), True)
        assert event(ws)['response']['id'] == 'r0'
    rows = proxy.records('cold')
    assert [r.get('fallbackReason') for r in rows] == ['first_event_timeout', None, None, 'session_first_event_timeout', None]
    assert len(Mock.posts) == before[2] + 1 and len(Mock.gets) == before[0] + 1
    print('PASS: confirmed large cold timeout skips exactly one fresh probe, no cross-session or delta suppression')


def run():
    (ROOT/'temp').mkdir(exist_ok=True)
    with ThreadingHTTPServer(('127.0.0.1', 0), Mock) as mock:
        threading.Thread(target=mock.serve_forever, daemon=True).start()
        directory = Path(tempfile.mkdtemp(prefix='ws-matrix-', dir=ROOT/'temp'))
        proxy = Proxy(directory)
        with (directory/'server.log').open('wb') as log:
            with proxy.running(log):
                exercise(proxy, f'http://127.0.0.1:{mock.server_port}')
            with proxy.running(log), proxy.socket('restart') as ws:
                before = len(Mock.gets)
                create(ws, 'delta', 'group/change', 'r0')
                assert event(ws)['error']['code'] == 'previous_response_not_found' and len(Mock.gets) == before
                create(ws, 'full', 'group/change')
                assert event(ws)['response']['id'] == 'r0'
                print('PASS: restart requires full input; no delta forwarded')
        mock.shutdown()


if __name__ == '__main__': run()
