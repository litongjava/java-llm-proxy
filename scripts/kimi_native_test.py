"""Run Kimi OAuth routing and OpenCode billing checks against loopback upstreams."""
import json
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from oauth_integration_test import free_port
from protocol_matrix_test import request_body, endpoint, upstream_body


def run():
    root = Path(__file__).resolve().parents[1]
    captured = []
    billing = {'cost': 0, 'opencode': {'billing_source': 'go-plus', 'list_cost': 0.026196, 'allowance': 0.052392}}

    class Upstream(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def handle(self):
            try:
                super().handle()
            except ConnectionResetError:
                pass

        def log_message(self, *args):
            pass

        def do_POST(self):
            payload = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            captured.append((self.path, payload, self.headers))
            protocol = {'responses': 'responses', 'messages': 'anthropic', 'completions': 'openai'}[self.path.split('/')[-1]]
            stream = payload.get('stream', False)
            result = upstream_body(protocol, stream)
            if self.path.startswith('/gateway/'):
                result = result.replace(b'"input_tokens": 9', json.dumps(billing).encode()[1:-1] + b', "input_tokens": 9')
            self.send_response(200)
            self.send_header('Content-Type', 'text/event-stream' if stream else 'application/json')
            self.send_header('Content-Length', str(len(result)))
            self.end_headers()
            self.wfile.write(result)

    upstream = ThreadingHTTPServer(('127.0.0.1', 0), Upstream)
    threading.Thread(target=upstream.serve_forever, daemon=True).start()
    base = f'http://127.0.0.1:{upstream.server_port}'
    port = free_port()
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def call(path, body=None):
        request = urllib.request.Request(f'http://127.0.0.1:{port}{path}',
            data=None if body is None else json.dumps(body).encode(),
            headers={'Authorization': 'Bearer test', 'Content-Type': 'application/json', 'Accept': '*/*',
                     'x-dcl-session-id': 'local-session', 'x-opencode-session': 'other-session',
                     'x-stainless-lang': 'python', 'x-msh-device-id': 'incoming-device'})
        try:
            with client.open(request, timeout=20) as response:
                return response.read().decode()
        except urllib.error.HTTPError as error:
            if path == '/api/status' and error.code == 503:
                raise
            raise AssertionError((path, error.code, error.read().decode())) from None

    (root / 'temp').mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='kimi-', dir=root / 'temp') as directory:
        data = Path(directory)
        auth = data / 'oauth'
        auth.mkdir()
        model = 'kimi-k3.1-pro'
        for kind, url, models, priority in [('kimi', '/coding/', [model], 10), ('kimi-ai', '/intl/v1/', ['kimi-k2.7-code'], 0)]:
            credential = {'type': kind, 'access_token': kind + '-token', 'base_url': base + url,
                          'models': models, 'device_id': 'account-device', 'prefix': kind, 'priority': priority,
                          'headers': {'X-Test-Custom': 'account'}}
            (auth / (kind + '-test.json')).write_text(json.dumps(credential), encoding='utf-8')
        with (data / 'server.log').open('wb') as log:
            process = subprocess.Popen(['java', '-jar', str(root / 'target/java-llm-proxy-1.0.0.jar'),
                f'--server.port={port}', '--server.address=127.0.0.1', f'--proxy.data-dir={data}', f'--proxy.auth-dir={auth}',
                f'--proxy.config={data}/config.yaml', '--proxy.management-token=test', '--proxy.api-key=test',
                '--proxy.outbound-proxy=direct'], cwd=data, stdout=log, stderr=log,
                creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
            try:
                for _ in range(150):
                    try:
                        call('/api/status')
                        break
                    except OSError:
                        time.sleep(.1)
                else:
                    raise AssertionError('Backend did not start')
                call('/api/settings', {'providers': [{'id': 'gateway', 'name': 'OpenCode', 'protocol': 'responses',
                    'baseUrl': base + '/gateway/v1', 'apiKey': 'gateway-token', 'models': [model, 'kimi-k2.7-code', 'gateway-only']}]})
                for protocol in ('responses', 'openai', 'anthropic'):
                    for stream in (False, True):
                        path = endpoint(protocol, stream)
                        body = dict(request_body(protocol, stream), model=model, native_extension=True)
                        prefix = '/tools/codex' if protocol == 'responses' else '/tools/kimi-code'
                        assert 'matrix answer' in call(prefix + path, body)
                        target, payload, headers = captured[-1]
                        assert target == '/coding' + path, (protocol, stream, [entry[0] for entry in captured])
                        assert payload['native_extension'] and payload['model'] == 'k3.1-pro', payload
                        assert headers['Authorization'] == 'Bearer kimi-token'
                        assert headers['X-Msh-Device-Id'] == 'account-device' and headers['X-Test-Custom'] == 'account'
                        assert headers['X-Msh-Platform'] and headers['X-Msh-Version'] and headers['X-Msh-Device-Model']
                        assert headers['Accept'] == ('text/event-stream' if stream else 'application/json')
                        assert bool(headers['anthropic-version']) == (protocol == 'anthropic')
                        assert not any(headers[key] for key in ('x-dcl-session-id', 'x-stainless-lang', 'x-opencode-session'))
                body = dict(request_body('responses', False), model='kimi-k2.7-code')
                routes = set()
                for _ in range(2):
                    call('/tools/codex/v1/responses', body)
                    routes.add(captured[-1][0])
                assert routes == {'/intl/v1/responses', '/gateway/v1/responses'}, routes
                body['model'] = 'kimi-ai/kimi-k2.7-code'
                call('/tools/codex/v1/responses', body)
                target, payload, headers = captured[-1]
                assert target == '/intl/v1/responses' and payload['model'] == 'kimi-for-coding'
                assert headers['Authorization'] == 'Bearer kimi-ai-token'
                for stream in (False, True):
                    result = call('/v1/messages', dict(request_body('anthropic', stream), model='gateway-only'))
                    if stream:
                        frames = [json.loads(line[6:]) for line in result.splitlines() if line.startswith('data: {')]
                        usage = next(frame['usage'] for frame in frames if frame.get('type') == 'message_delta')
                    else:
                        usage = json.loads(result)['usage']
                    assert usage['cost'] == 0 and usage['opencode'] == billing['opencode'], usage
                print('PASS: Kimi native HTTP JSON/SSE, headers, priority, round-robin, account prefix, OpenCode billing')
            finally:
                process.terminate()
                process.wait(timeout=20)
                upstream.shutdown()
                upstream.server_close()


if __name__ == '__main__':
    run()
