"""Exercise the packaged proxy with loopback HTTP, OAuth and WebSocket peers only."""
import base64
import hashlib
import json
import os
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import time
import traceback
import urllib.request
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from codex_websocket_fixtures import COMPACTION, PRELUDE, REASONING, sequences
from oauth_integration_test import free_port


def read_exact(stream, size):
    data = bytearray()
    while len(data) < size:
        chunk = stream.read(size - len(data))
        if not chunk:
            raise EOFError('WebSocket ended')
        data.extend(chunk)
    return bytes(data)


def mask_bytes(payload, mask):
    data = bytearray(payload)
    for i, byte in enumerate(mask):
        data[i::4] = data[i::4].translate(bytes(n ^ byte for n in range(256)))
    return data


def frame(stream):
    header = read_exact(stream, 2)
    size = header[1] & 127
    if size == 126:
        size = struct.unpack('!H', read_exact(stream, 2))[0]
    elif size == 127:
        size = struct.unpack('!Q', read_exact(stream, 8))[0]
    assert size <= 34 * 1024 * 1024
    mask = read_exact(stream, 4) if header[1] & 128 else None
    payload = read_exact(stream, size)
    if mask:
        payload = mask_bytes(payload, mask)
    return header[0] & 15, bytes(payload)


def send_frame(stream, value, masked=False, opcode=1):
    payload = value if isinstance(value, bytes) else json.dumps(value).encode()
    size = len(payload)
    flag = size if size < 126 else 126 if size <= 65535 else 127
    header = bytes([128 | opcode, (128 if masked else 0) | flag])
    if flag >= 126:
        header += struct.pack('!H' if flag == 126 else '!Q', size)
    if masked:
        mask = os.urandom(4)
        header += mask
        payload = mask_bytes(payload, mask)
    stream.write(header + payload)
    stream.flush()


PATH = '/tools/codex/v1/responses'
BETA = 'responses_websockets=2026-02-06'
CLIENT = {'User-Agent': 'local-test', 'originator': 'local-origin', 'X-Dcl-Session-Id': 'local-session',
          'X-DCL-Future': 'private', 'X-App': 'client', 'X-Client-Request-Id': 'local-request',
          'Accept': 'text/event-stream', 'Content-Type': 'application/json', 'OpenAI-Beta': BETA}
ERROR = b'{"type":"error", "status":429,"headers":{"Retry-After":"11"},"error":{"code":"rate_limit_exceeded","message":"busy"}}'
LIMIT = b'{"type":"error","status":400,"error":{"code":"websocket_connection_limit_reached","message":"60 min"}}'
USAGE = {'input_tokens': 3, 'output_tokens': 5, 'input_tokens_details': {'cached_tokens': 2}}
COMPLETE = {'type': 'response.completed', 'response': {'id': 'r1', 'usage': USAGE}}


def create(stream, value='hello', model='normal', previous=None):
    body = {'type': 'response.create', 'input': value, 'store': False}
    if model:
        body['model'] = model
    if previous:
        body['previous_response_id'] = previous
    send_frame(stream, body, True)


def event(stream):
    opcode, data = frame(stream)
    assert opcode == 1, opcode
    return json.loads(data)


def completed(stream):
    assert event(stream).get('delta') == 'websocket answer'
    assert event(stream)['type'] == 'response.completed'


def run():
    root = Path(__file__).resolve().parents[1]
    fixtures = sequences(USAGE)
    requests = []
    attempts, turns, refreshes, http, errors = [], [], [], [], []
    waiting, cancelled, slow, slow_cancelled = (threading.Event() for _ in range(4))

    class Mock(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, *args):
            pass

        def reply(self, code, data=b'', content_type='application/json'):
            self.send_response(code)
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Content-Type', content_type)
            self.send_header('Retry-After', '17')
            self.end_headers()
            self.wfile.write(data)

        def check_identity(self, websocket):
            h = self.headers
            assert h['user-agent'].startswith('codex-tui/0.166.0 (') and h['user-agent'].endswith('(codex-tui; 0.167.0)')
            assert h['originator'] == 'codex_cli_rs'
            assert h['ChatGPT-Account-Id'] == 'account-' + self.path.split('/')[1]
            assert h['session-id'] == h['thread-id'] == 'local-session'
            assert h['x-client-request-id'] == 'local-request'
            assert h['x-codex-beta-features'] == 'remote_compaction_v2'
            assert all(not k.lower().startswith('x-dcl-') and k.lower() != 'x-app' for k in h)
            if websocket:
                assert h['OpenAI-Beta'] == BETA
                assert not any(k in h for k in ('Accept', 'Content-Type', 'Content-Length', 'Transfer-Encoding', 'Origin'))
            else:
                assert h['OpenAI-Beta'] == 'responses=experimental' and h['Accept'] == 'text/event-stream'

        def do_POST(self):
            data = read_exact(self.rfile, int(self.headers['Content-Length']))
            if self.path == '/token':
                refreshes.append(b'refresh_token' in data)
                return self.reply(200, json.dumps({'access_token': 'fake-renewed', 'expires_in': 999999}).encode())
            assert self.path == '/main/responses' and 'Upgrade' not in self.headers
            self.check_identity(False)
            http.append(json.loads(data)['model'])
            self.reply(200, b'data: ' + json.dumps(COMPLETE).encode() + b'\n\n', 'text/event-stream')

        def do_GET(self):
            self.close_connection = True
            try:
                self.websocket()
            except (EOFError, ConnectionError):
                pass
            except Exception:
                errors.append(traceback.format_exc())

        def websocket(self):
            account = self.path.split('/')[1]
            scenario = self.headers.get('X-Test-Case')
            attempts.append((scenario, account))
            connection = len(attempts)
            if account == 'v1':
                assert self.headers['Authorization'] == 'Bearer fake-ws'
                assert self.path in ('/v1/responses', '/v1/realtime?model=ws-model')
            else:
                assert self.path == f'/{account}/responses'
                if scenario == 'headers':
                    self.check_identity(True)
                if scenario == 'refresh' and self.headers['Authorization'] != 'Bearer fake-renewed':
                    return self.reply(401)
                if scenario in ('denied', 'limited'):
                    return self.reply(401 if scenario == 'denied' else 429)
                if account == 'main' and scenario in ('pool429', 'pool503'):
                    return self.reply(int(scenario[-3:]))
            key = self.headers['Sec-WebSocket-Key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'
            self.send_response(101)
            self.send_header('Upgrade', 'websocket')
            self.send_header('Connection', 'Upgrade')
            self.send_header('Sec-WebSocket-Accept', base64.b64encode(hashlib.sha1(key.encode()).digest()).decode())
            self.end_headers()
            if self.path.startswith('/v1/realtime'):
                send_frame(self.wfile, {'type': 'session.created'})
            while True:
                opcode, payload = frame(self.rfile)
                if opcode == 8:
                    return
                assert opcode == 1
                body = json.loads(payload)
                if scenario == 'wire':
                    requests.append(body)
                    for line in fixtures[body.get('response', body)['instructions']]:
                        send_frame(self.wfile, line)
                    continue
                value = body.get('input', '')
                turns.append((connection, len(value), body.get('previous_response_id')))
                if scenario == 'codex-prelude':
                    for line in PRELUDE:
                        send_frame(self.wfile, line)
                    if value == 'malformed':
                        send_frame(self.wfile, b'{bad')
                        continue
                    if value == 'telemetry-only':
                        self.rfile.read(1)
                        return
                if value == 'drop':
                    return
                if value == 'after-text-silent':
                    send_frame(self.wfile, {'type': 'response.output_text.delta', 'delta': 'started'})
                    self.rfile.read(1)
                    return
                if value == 'hold':
                    waiting.set()
                    try:
                        while self.rfile.read(1):
                            pass
                    finally:
                        cancelled.set()
                    return
                if value == 'slow':
                    try:
                        for _ in range(128):
                            send_frame(self.wfile, {'type': 'response.output_text.delta', 'delta': 's' * 65536})
                            slow.set()
                        self.rfile.read(1)
                    finally:
                        slow_cancelled.set()
                    return
                if value == 'limit':
                    send_frame(self.wfile, LIMIT)
                    continue
                if value == 'refresh-event' and self.headers['Authorization'] != 'Bearer fake-renewed':
                    send_frame(self.wfile, {'type': 'error', 'status': 401, 'error': {'message': 'expired'}})
                    continue
                if value in ('error', 'partial', 'retry-event') and account == 'main':
                    if value == 'partial':
                        send_frame(self.wfile, {'type': 'response.created'})
                    send_frame(self.wfile, ERROR)
                    continue
                if value == 'incomplete':
                    send_frame(self.wfile, {'type': 'response.incomplete', 'response': {'id': 'ri', 'usage': USAGE}})
                    continue
                if value == 'failed':
                    send_frame(self.wfile, {'type': 'response.failed', 'status_code': 422, 'response': {'error': {'message': 'failed'}}})
                    continue
                send_frame(self.wfile, {'type': 'response.output_text.delta', 'delta': 'websocket answer'})
                send_frame(self.wfile, COMPLETE)
                if value == 'close':
                    send_frame(self.wfile, struct.pack('!H', 1000), opcode=8)
                    return

    mock = ThreadingHTTPServer(('127.0.0.1', 0), Mock)
    threading.Thread(target=mock.serve_forever, daemon=True).start()
    upstream = f'http://127.0.0.1:{mock.server_port}'
    (root/'temp').mkdir(exist_ok=True)
    data = Path(tempfile.mkdtemp(prefix='websocket-', dir=root/'temp'))
    auth = data/'oauth'
    auth.mkdir()
    pooled = ['pool429', 'pool503', 'retry-event', 'partial', 'pinned']
    for name, models in [('main', ['normal', 'limited', 'error', 'failed', 'drop', 'gpt-6.3-astra'] + pooled), ('backup', pooled),
                         ('renew', ['refresh']), ('renew-event', ['refresh-event']), ('denied', ['denied'])]:
        (auth/f'{name}.json').write_text(json.dumps({'type': 'codex', 'access_token': 'fake-' + name,
            'account_id': 'account-' + name, 'models': models, 'refresh_token': 'fake-refresh',
            'priority': 1 if name == 'main' else 0, 'base_url': upstream + '/' + name}))
    port = free_port()

    def call(path, body=None, client=False):
        headers = dict(CLIENT) if client else {'Content-Type': 'application/json'}
        headers['Authorization'] = 'Bearer ' + ('ws-client' if client else 'ws-admin')
        request = urllib.request.Request(f'http://127.0.0.1:{port}' + path, headers=headers,
                                         data=None if body is None else json.dumps(body).encode())
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.load(response)

    @contextmanager
    def connect(case, path=PATH, valid=True):
        with socket.create_connection(('127.0.0.1', port), timeout=8) as connection, connection.makefile('rwb') as stream:
            key = base64.b64encode(os.urandom(16)).decode()
            headers = dict(CLIENT, **{'X-Test-Case': case, 'Authorization': 'Bearer ' + ('ws-client' if valid else 'invalid')})
            extra = ''.join(f'{k}: {v}\r\n' for k, v in headers.items())
            stream.write((f'GET {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n'
                          f'Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\n{extra}\r\n').encode())
            stream.flush()
            status = stream.readline().decode()
            while stream.readline() not in (b'\r\n', b''):
                pass
            assert ('101' if valid else '401') in status, status
            yield stream

    def records(case):
        with sqlite3.connect(data/'proxy.db') as db:
            rows = db.execute('SELECT summary FROM requests WHERE json_extract(body,\'$.requestHeaders."x-test-case"\')=? ORDER BY rowid', (case,))
            return [json.loads(row[0]) for row in rows]

    def codex_wire():
        digest = hashlib.sha256()
        count = 0
        with connect('wire') as stream:
            for name, expected in fixtures.items():
                body = {'model': 'gpt-6.3-astra', 'instructions': name, 'store': False, 'input': 'example'}
                if name == 'compaction':
                    # A restored signed window may include ids the proxy has never seen.
                    body.update(input=[{**REASONING, 'id': 'restored'}, COMPACTION], generate=True, stream=False,
                                prompt_cache_retention='24h', safety_identifier='example')
                if name == 'extension':
                    body = {'response': body}
                body['type'] = 'response.create'
                if name in ('reasoning-tool', 'tool'):
                    body['previous_response_id'] = 'example'
                send_frame(stream, body, True)
                for index, line in enumerate(expected):
                    opcode, raw = frame(stream)
                    assert (opcode, raw) == (1, line), (name, index, json.loads(line)['type'], raw[:250])
                    digest.update(struct.pack('!I', len(raw)) + raw)
                    count += 1
                assert requests[-1] == body, name
                if name == 'limit':
                    create(stream, 'delta', 'gpt-6.3-astra', 'example')
                    assert event(stream)['error']['code'] == 'previous_response_not_found'
        with sqlite3.connect(data/'proxy.db') as db:
            rows = [json.loads(row[0]) for row in db.execute(
                '''SELECT body FROM requests WHERE json_extract(body,'$.requestHeaders."x-test-case"')='wire' ORDER BY rowid''')]
        assert len(rows) == len(fixtures)
        for row, expected in zip(rows, fixtures.values()):
            capture = ''.join('data: ' + line.decode() + '\n\n' for line in expected)
            assert row['responseBody'] == row['upstreamResponseBody'] == capture
            if json.loads(expected[-1])['type'] in ('response.completed', 'response.incomplete'):
                assert [int(row[k]) for k in ('inputTokens', 'outputTokens', 'cachedTokens')] == [3, 5, 2]
        print('Codex wire:', len(fixtures), 'turns,', count, 'frames, sha256:', digest.hexdigest())

    def codex_prelude():
        # No capability cache may turn a transient failure into a Codex-wide outage.
        for action, reason in [('malformed', 'protocol_error'), ('drop', 'closed_before_event'),
                               ('telemetry-only', 'first_event_timeout')]:
            with connect('codex-prelude') as stream:
                create(stream, action, 'gpt-6.3-astra')
                failure = event(stream)
                assert failure['error']['code'] == 'websocket_not_supported' and failure['error']['reason'] == reason, failure
            with connect('codex-prelude') as stream:
                create(stream, 'fresh', 'gpt-6.3-astra')
                for line in PRELUDE:
                    assert frame(stream) == (1, line)
                completed(stream)
        assert len(records('codex-prelude')) == 3

    def basic():
        with connect('invalid', valid=False):
            pass
        with connect('basic', '/v1/responses') as stream:
            create(stream, 'drop', 'ws-drop')
            assert event(stream)['error']['code'] == 'websocket_not_supported'
            create(stream, 'fresh', 'ws-model')
            completed(stream)
            create(stream, 'after drop', None)
            completed(stream)
        with connect('basic', '/v1/realtime?model=ws-model') as stream:
            assert event(stream)['type'] == 'session.created'
            send_frame(stream, {'type': 'response.create', 'response': {'instructions': 'prompt'}}, True)
            completed(stream)

    def headers():
        with connect('headers') as stream:
            create(stream)
            completed(stream)
        assert call(PATH, {'input': 'http', 'model': 'normal', 'stream': False}, True)['id'] == 'r1'
        assert http == ['normal'] and attempts.count(('headers', 'main')) == 1

    def large():
        with connect('large') as stream:
            overhead = len(json.dumps({'type': 'response.create', 'input': '', 'store': False, 'model': 'normal'}))
            for size in (3 * 1024**2, 17 * 1024**2, 32 * 1024**2 - overhead):
                create(stream, 'x' * size)
                completed(stream)
                assert turns[-1][1] == size
            stream.write(b'\x81\xff' + struct.pack('!Q', 32 * 1024**2 + 1) + os.urandom(4))
            stream.flush()
            opcode, close = frame(stream)
            assert opcode == 8 and struct.unpack('!H', close[:2])[0] == 1009 and close[2:]
        log = (data/'server.log').read_text(errors='replace')
        assert 'Failed to decode for' not in log and log.count('closing with 1009') == 1

    def refresh():
        for case, account in [('refresh', 'renew'), ('refresh-event', 'renew-event')]:
            with connect(case) as stream:
                before = len(refreshes)
                create(stream, case, case)
                completed(stream)
                assert refreshes[before:] == [True] and attempts.count((case, account)) == 2

    def rejected():
        for case, status in [('limited', 429), ('denied', 401)]:
            with connect(case) as stream:
                before = len(refreshes)
                create(stream, model=case)
                failure = event(stream)
                assert failure.get('status') == status and failure['headers']['retry-after'] == '17'
                assert failure['type'] == 'error' and failure['error']['code'] and failure['error']['message']
                assert len(refreshes) - before == int(status == 401)
                assert int(records(case)[0]['status']) == status
        assert list((data/'logs').glob('error-*.log'))

    def failover():
        with connect('pool503') as stream:
            create(stream, model='pool503')
            assert event(stream)['error']['code'] == 'websocket_not_supported'
            assert not records('pool503')
        for case in ('pool429', 'retry-event'):
            for _ in range(2):
                with connect(case) as stream:
                    create(stream, case, case)
                    completed(stream)
            assert [a for c, a in attempts if c == case] == ['main', 'backup', 'backup']
            assert len(records(case)) == 2

    def continuity():
        with connect('continuity') as stream:
            def missing():
                before = len(attempts), len(turns)
                create(stream, 'delta', 'normal', 'r1')
                assert event(stream)['error']['code'] == 'previous_response_not_found'
                assert before == (len(attempts), len(turns))
            missing()
            create(stream)
            completed(stream)
            create(stream, 'delta', None, 'r1')
            completed(stream)
            assert turns[-1][0] == turns[-2][0] and turns[-1][2] == 'r1'
            create(stream, 'drop', 'drop')
            assert event(stream)['error']['code'] == 'websocket_not_supported'
            missing()
            create(stream, 'limit', 'normal')
            assert frame(stream)[1] == LIMIT
            missing()
            create(stream, 'close', None)
            completed(stream)
            time.sleep(.15)  # allow the peer close callback to arrive before the next request
            missing()
            create(stream, 'new full', None)
            completed(stream)
            assert turns[-1][0] != turns[-2][0]

    def terminal():
        with connect('terminal') as stream:
            create(stream, 'incomplete')
            assert event(stream)['type'] == 'response.incomplete'
            create(stream, 'new items', None, 'ri')
            completed(stream)
            create(stream, 'failed')
            assert event(stream)['type'] == 'response.failed'
            rows = records('terminal')
            assert [int(row['status']) for row in rows] == [200, 200, 422]
            assert [row['incremental'] for row in rows] == [False, True, False]
            for row in rows[:2]:
                assert row['transport'] == 'websocket' and row['method'] == 'WEBSOCKET'
                assert row['session_id'] == row['thread_id'] == 'local-session'
                assert row['originator'] == 'local-origin' and int(row['firstByteMs']) >= 1
                assert [int(row[k]) for k in ('inputTokens', 'outputTokens', 'cachedTokens')] == [3, 5, 2]

    def passthrough():
        for case in ('partial', 'pinned', 'error'):
            with connect(case) as stream:
                if case == 'pinned':
                    create(stream, model=case)
                    completed(stream)
                create(stream, 'partial' if case == 'partial' else 'error', case, 'r1' if case == 'pinned' else None)
                if case == 'partial':
                    assert event(stream)['type'] == 'response.created'
                assert frame(stream)[1] == ERROR
                assert int(records(case)[-1]['status']) == 429
                assert [a for c, a in attempts if c == case] == ['main']

    def disconnect():
        with connect('cancel') as stream:
            create(stream, 'hold')
            assert waiting.wait(2)
            create(stream, 'concurrent')
            assert event(stream)['error']['code'] == 'response_in_progress'
        assert cancelled.wait(2)
        with connect('slow') as stream:
            create(stream, 'slow')
            assert slow.wait(2)
            with connect('other') as other:
                create(other)
                completed(other)
        assert slow_cancelled.wait(2)

    def idle():
        with connect('silent-after-output') as stream:
            create(stream, 'after-text-silent')
            assert event(stream)['delta'] == 'started'
            assert frame(stream)[0] == 8
            assert [int(row['status']) for row in records('silent-after-output')] == [504]
            assert attempts.count(('silent-after-output', 'main')) == 1
        with connect('idle') as stream:
            create(stream)
            completed(stream)
            send_frame(stream, b'probe', True, 9)
            assert frame(stream) == (10, b'probe')
            assert frame(stream)[0] == 8
            assert stream.read(1) == b''

    tests = [codex_wire, codex_prelude, basic, headers, large, refresh, rejected, failover, continuity, terminal, passthrough, disconnect, idle]
    jar = Path(os.environ.get('PROXY_JAR', root/'target/java-llm-proxy-1.0.0.jar')).resolve()
    args = ['java', '-jar', str(jar), '--server.address=127.0.0.1',
            f'--server.port={port}', '--proxy.store.keep-stream=true', f'--proxy.data-dir={data}',
            f'--proxy.config={data}/config.yaml', f'--proxy.auth-dir={auth}', '--proxy.management-token=ws-admin',
            '--proxy.api-key=ws-client', '--proxy.websocket.idle-timeout-seconds=2', '--proxy.outbound-proxy=direct',
            f'--proxy.oauth.codex.token-url={upstream}/token', f'--proxy.oauth.codex.api-base-url={upstream}/main']
    failures = []
    with (data/'server.log').open('wb') as log:
        process = subprocess.Popen(args, stdout=log, stderr=log, cwd=data, creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
        try:
            for _ in range(150):
                try:
                    call('/api/status')
                    break
                except OSError:
                    time.sleep(.1)
            call('/api/providers/save', {'name': 'WebSocket test', 'protocol': 'responses', 'baseUrl': upstream+'/v1',
                                         'apiKey': 'fake-ws', 'models': ['ws-model', 'ws-drop']})
            for test in tests:
                if len(sys.argv) > 1 and test.__name__ not in sys.argv[1:]:
                    continue
                try:
                    test()
                    print('PASS:', test.__name__, flush=True)
                except Exception:
                    failures.append(test.__name__)
                    traceback.print_exc()
            if errors:
                print(''.join(errors), file=sys.stderr)
            assert not failures and not errors, (failures, len(errors))
        finally:
            process.terminate()
            process.wait(timeout=15)
            mock.shutdown()


if __name__ == '__main__':
    run()
