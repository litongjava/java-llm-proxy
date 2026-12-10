"""A finished streaming response leaves the client connection usable.

Two streamed Chat Completions requests are sent over one HTTP/1.1
connection to a real proxy process. The second must reuse the same socket
and succeed: closing the connection after the stream without a
"Connection: close" header made clients reuse a dead connection and fail.
Run after packaging: python scripts/stream_keep_alive_test.py
"""
import http.client
import json
import subprocess
import tempfile
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from oauth_integration_test import free_port

EVENTS = [{'choices': [{'delta': {'content': 'kept answer'}}]},
          {'choices': [{'delta': {}, 'finish_reason': 'stop'}], 'usage': {'prompt_tokens': 3, 'completion_tokens': 2}}]
STREAM = (''.join('data: ' + json.dumps(event) + '\n\n' for event in EVENTS) + 'data: [DONE]\n\n').encode()


class Upstream(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *args):
        pass

    def do_POST(self):
        self.rfile.read(int(self.headers['Content-Length']))
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Content-Length', str(len(STREAM)))
        self.end_headers()
        self.wfile.write(STREAM)


def run():
    root = Path(__file__).resolve().parents[1]
    mock = ThreadingHTTPServer(('127.0.0.1', 0), Upstream)
    threading.Thread(target=mock.serve_forever, daemon=True).start()
    data = Path(tempfile.mkdtemp(prefix='keepalive-', dir=root / 'target'))
    port = free_port()

    def admin(path, body):
        request = urllib.request.Request(f'http://127.0.0.1:{port}' + path, data=json.dumps(body).encode(),
                                         headers={'Authorization': 'Bearer keepalive-admin',
                                                  'Content-Type': 'application/json'})
        with urllib.request.urlopen(request, timeout=20) as response:
            return response.read()

    with (data / 'server.log').open('wb') as log:
        process = subprocess.Popen(['java', '-jar', str(root / 'target/java-llm-proxy-1.0.0.jar'),
                                    f'--server.port={port}', f'--proxy.data-dir={data}',
                                    f'--proxy.config={data}/config.yaml',
                                    '--proxy.management-token=keepalive-admin',
                                    '--proxy.api-key=keepalive-client'],
                                   stdout=log, stderr=log)
        try:
            for _ in range(200):
                try:
                    urllib.request.urlopen(f'http://127.0.0.1:{port}/api/status', timeout=2)
                    break
                except OSError as error:
                    if getattr(error, 'code', None):
                        break
                    time.sleep(.1)
            admin('/api/settings', {'providers': [{'id': 'kept', 'name': 'Kept', 'protocol': 'openai',
                                                   'baseUrl': f'http://127.0.0.1:{mock.server_port}/v1',
                                                   'apiKey': 'secret', 'models': ['kept-model']}]})
            connection = http.client.HTTPConnection('127.0.0.1', port, timeout=20)
            body = json.dumps({'model': 'kept-model', 'stream': True,
                               'messages': [{'role': 'user', 'content': 'hi'}]})
            headers = {'Authorization': 'Bearer keepalive-client', 'Content-Type': 'application/json'}
            sockets = []
            for attempt in range(2):
                connection.request('POST', '/v1/chat/completions', body, headers)
                response = connection.getresponse()
                text = response.read().decode()
                assert response.status == 200, (attempt, response.status, text)
                assert 'kept answer' in text and '[DONE]' in text, (attempt, text)
                assert (response.getheader('Connection') or '').lower() != 'close', response.getheaders()
                sockets.append(connection.sock)
            assert sockets[0] is not None and sockets[0] is sockets[1], 'the second request opened a new connection'
            connection.close()
            print('stream keep-alive: two streamed requests shared one connection')
        finally:
            process.terminate()
            process.wait(timeout=20)
            mock.shutdown()


if __name__ == '__main__':
    run()
