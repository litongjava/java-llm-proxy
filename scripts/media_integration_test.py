"""Check typed media on the wire and small SQLite captures, using only loopback peers."""
import base64
import hashlib
import json
import os
import socket
import sqlite3
import struct
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue

from media_fixtures import DIR
from oauth_integration_test import free_port
from protocol_matrix_test import PROTOCOLS, endpoint, upstream_body
from websocket_integration_test import BETA, PATH, event, send_frame


MIMES = {'pdf': 'application/pdf', 'wav': 'audio/wav', 'mp3': 'audio/mpeg', 'mp4': 'video/mp4', 'webm': 'video/webm'}


def attachment(protocol, ext, data):
    mime = MIMES[ext]
    url = f'data:{mime};base64,{data}'
    if protocol == 'gemini':
        return dict(inlineData=dict(mimeType=mime, data=data))
    if protocol == 'anthropic':
        assert ext == 'pdf'
        return dict(type='document', source=dict(type='base64', media_type=mime, data=data))
    file = dict(filename='attachment.' + ext, file_data=url)
    if protocol == 'responses':
        return dict(type='input_audio', audio_url=url) if mime.startswith('audio/') else dict(type='input_file', **file)
    if mime.startswith('audio/'):
        return dict(type='input_audio', input_audio=dict(format=ext, data=data))
    if mime.startswith('video/'):
        return dict(type='video_url', video_url=dict(url=url))
    return dict(type='file', file=file)


def history(protocol, user, tool):
    ref = dict(id='call_1', name='Read')
    if protocol == 'gemini':
        return dict(contents=[dict(role='user', parts=user),
                              dict(role='model', parts=[dict(functionCall=dict(**ref, args={}))]),
                              dict(role='user', parts=[dict(functionResponse=dict(**ref, response={'ok': True}, parts=tool))]),
                              dict(role='user', parts=[dict(text='after-media')])])
    first = dict(role='user', content=user)
    last = dict(role='user', content='after-media')
    if protocol == 'responses':
        return dict(input=[first, dict(type='function_call', name='Read', call_id='call_1', arguments='{}'),
                           dict(type='function_call_output', call_id='call_1', output=tool), last])
    if protocol == 'anthropic':
        call = dict(role='assistant', content=[dict(type='tool_use', **ref, input={})])
        result = dict(role='user', content=[dict(type='tool_result', tool_use_id='call_1', content=tool)])
    else:
        call = dict(role='assistant', tool_calls=[dict(type='function', id='call_1', function=dict(name='Read', arguments='{}'))])
        result = dict(role='tool', tool_call_id='call_1', content=tool)
    return dict(messages=[first, call, result, last], max_tokens=100)


def positions(protocol, payload):
    if protocol == 'gemini':
        rows = payload['contents']
        result = next(p['functionResponse'] for r in rows for p in r['parts'] if 'functionResponse' in p)
        return rows[0]['parts'], result['parts']
    if protocol == 'responses':
        rows = payload['input']
        return rows[0]['content'], next(r['output'] for r in rows if r.get('type') == 'function_call_output')
    rows = payload['messages']
    if protocol == 'anthropic':
        return rows[0]['content'], rows[2]['content'][0]['content']
    return rows[0]['content'], next(r['content'] for r in rows if r['role'] == 'tool')


def run(work):
    received = Queue()

    class Peer(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def log_message(self, *args):
            pass

        def do_POST(self):
            payload = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            received.put(payload)
            stream = payload.get('stream', False) or ':streamGenerateContent' in self.path
            body = upstream_body(target, stream)
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream' if stream else 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            self.close_connection = True
            assert self.path == '/codex/responses'
            key = self.headers['Sec-WebSocket-Key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'
            self.send_response(101)
            self.send_header('Upgrade', 'websocket')
            self.send_header('Connection', 'Upgrade')
            self.send_header('Sec-WebSocket-Accept', base64.b64encode(hashlib.sha1(key.encode()).digest()).decode())
            self.end_headers()
            for i in range(2):
                received.put(event(self.rfile))
                send_frame(self.wfile, {'type': 'response.completed', 'response': {'id': f'resp_{i}'}})
            self.rfile.read(1)

    mock = ThreadingHTTPServer(('127.0.0.1', 0), Peer)
    threading.Thread(target=mock.serve_forever, daemon=True).start()
    base = f'http://127.0.0.1:{mock.server_port}'
    auth = work/'oauth'
    auth.mkdir()
    (auth/'local.json').write_text(json.dumps(dict(type='codex', access_token='local-only', base_url=base+'/codex',
                                                  account_id='synthetic', models=['local-astra'])))
    port = free_port()
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def call(path, data=None, admin=False):
        headers = {'Authorization': 'Bearer ' + ('media-admin' if admin else 'media-client'), 'Content-Type': 'application/json'}
        request = urllib.request.Request(f'http://127.0.0.1:{port}'+path, headers=headers,
                                         data=None if data is None else json.dumps(data).encode())
        with http.open(request, timeout=60) as response:
            return response.read()

    jar = Path(__file__).resolve().parents[1]/'target/java-llm-proxy-1.0.0.jar'
    with (work/'stdout.log').open('wb') as log:
        proxy = subprocess.Popen(['java', f'-Duser.home={work}', '-Dhttps.proxyHost=127.0.0.1', '-Dhttps.proxyPort=1',
            '-jar', str(jar), f'--server.port={port}', f'--proxy.data-dir={work}', f'--proxy.auth-dir={auth}',
            f'--proxy.config={work}/config.yaml', '--proxy.management-token=media-admin', '--proxy.api-key=media-client',
            '--proxy.outbound-proxy=direct'], cwd=work, stdout=log, stderr=log)
        try:
            for _ in range(100):
                try:
                    call('/api/status', admin=True)
                    break
                except OSError:
                    time.sleep(.1)
            else:
                raise RuntimeError('isolated proxy did not start')
            samples = {ext: base64.b64encode((DIR/f'sample.{ext}').read_bytes()).decode() for ext in MIMES}
            count = 0
            for target in PROTOCOLS:
                url = base + ('/v1beta/models' if target == 'gemini' else '/v1')
                model = dict(id='matrix-model', supportedInputModalities=['TEXT', 'audio'])
                provider = dict(id='matrix', name='Matrix', protocol=target, baseUrl=url, apiKey='fake',
                                models=[model['id']], metadata=dict(models=[model]))
                call('/api/settings', dict(providers=[provider]), admin=True)
                models = json.loads(call('/v1/models'))['data']
                detail = json.loads(call('/v1/models/matrix-model'))
                assert detail['modalities']['input'] == ['text', 'audio']
                assert next(m for m in models if m['id'] == model['id'])['modalities'] == detail['modalities']
                if target == 'anthropic':
                    for ext in ('wav', 'mp4'):
                        part = attachment('responses', ext, samples[ext])
                        try:
                            call('/v1/responses', dict(model=model['id'], input=[dict(role='user', content=[part])]))
                            raise AssertionError('incompatible attachment was forwarded')
                        except urllib.error.HTTPError as error:
                            assert error.code == 400 and b'Anthropic conversion' in error.read(), (ext, error.code)
                            assert received.empty()
                for source in PROTOCOLS:
                    formats = ['pdf'] if 'anthropic' in (source, target) else list(samples)
                    for stream in (False, True):
                        parts = [attachment(source, ext, samples[ext]) for ext in formats]
                        body = history(source, parts, parts[::-1])
                        body.update(model=model['id'], stream=stream)
                        label = (source, target, stream)
                        assert b'matrix answer' in call(endpoint(source, stream), body), label
                        payload = received.get(timeout=3)
                        user, tool = positions(target, payload)
                        expected = [attachment(target, ext, samples[ext]) for ext in formats]
                        assert user == expected, (label, 'user')
                        assert [p for p in tool if 'text' not in p] == expected[::-1], (label, 'tool')
                        assert 'after-media' in json.dumps(payload), label
                        count += 1
            print(f'PASS: {count} HTTP route/stream pairs, 2 rejected conversions, models list and detail')

            wav = (DIR/'sample.wav').read_bytes()
            size = 20*1024*1024
            padding = size - len(wav) - 8
            padded = b'RIFF' + struct.pack('<I', size-8) + wav[8:] + b'JUNK' + struct.pack('<I', padding) + bytes(padding)
            large = attachment('responses', 'wav', base64.b64encode(padded).decode())
            first = [dict(role='user', content=[large, dict(type='input_text', text='after-media')])]
            body = dict(model='local-astra', store=False, stream=True, input=first)
            assert b'matrix answer' in call(PATH, body)
            assert received.get(timeout=3)['input'] == first
            with socket.create_connection(('127.0.0.1', port), timeout=60) as conn, conn.makefile('rwb') as ws:
                key = base64.b64encode(os.urandom(16)).decode()
                ws.write((f'GET {PATH} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n'
                          f'Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {key}\r\nOpenAI-Beta: {BETA}\r\n'
                          'Authorization: Bearer media-client\r\n\r\n').encode())
                ws.flush()
                assert b'101' in ws.readline()
                while ws.readline() not in (b'\r\n', b''):
                    pass
                send_frame(ws, dict(type='response.create', **body), True)
                assert event(ws)['response']['id'] == 'resp_0'
                assert received.get(timeout=3)['input'] == first
                mixed = [attachment('responses', ext, data) for ext, data in samples.items()]
                items = history('responses', mixed, mixed[::-1])['input']
                send_frame(ws, dict(type='response.create', model='local-astra', previous_response_id='resp_0', input=items), True)
                assert event(ws)['response']['id'] == 'resp_1'
                follow = received.get(timeout=3)
                assert follow['previous_response_id'] == 'resp_0' and follow['input'] == items
                send_frame(ws, b'', True, 8)
            print('PASS: Codex OAuth 20 MiB WAV over HTTP and WS, same-connection WS continuation with mixed media')
            with sqlite3.connect(work/'proxy.db') as db:
                for _ in range(100):
                    rows = db.execute('SELECT body FROM requests').fetchall()
                    if len(rows) >= count + 3:
                        break
                    time.sleep(.05)
                assert len(rows) == count + 3, len(rows)
                for i, (raw,) in enumerate(rows):
                    assert len(raw) < 16384, (i, len(raw))
                    record = json.loads(raw)
                    assert not record.get('requestTruncated')
                    for field in ['requestBody', 'upstreamRequestBody']:
                        value = record[field]
                        assert '[media omitted:' in value and 'after-media' in value and ';base64,' not in value, (i, field)
                        json.loads(value)
            print(f'PASS: {len(rows)} small SQLite records with complete, sanitized incoming and outgoing bodies')
        finally:
            proxy.terminate()
            proxy.wait(timeout=15)
            mock.shutdown()
            mock.server_close()


if __name__ == '__main__':
    with tempfile.TemporaryDirectory(prefix='media-', dir=Path(__file__).resolve().parents[1]/'target') as folder:
        run(Path(folder))
