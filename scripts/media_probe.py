"""Serial, opt-in M0 probes. Only sends to loopback. Counts even failed attempts before sending."""
import base64
import fcntl
import hashlib
import http.client
import io
import json
import os
import socket
import struct
import sys
import uuid
import wave
from pathlib import Path

from media_fixtures import DIR, pdf
from websocket_integration_test import BETA, PATH, frame, send_frame

LOG = DIR.parents[2] / 'permanent/m0'
MODEL = 'gpt-6.3-astra'
MIME = dict(pdf='application/pdf', wav='audio/wav', mp3='audio/mpeg', mp4='video/mp4', webm='video/webm')
QUESTIONS = dict(pdf='Ticket number and position of tallest bar on last page counting from left at 1? Only two numbers.',
                 audio='What secret word was spoken? One word only.',
                 video='List all digits shown in time order, then the spoken secret word if present. No explanation.')


def media(case):
    fmt, shape, *extra = case.split('-')
    mime = MIME[fmt]
    data = (DIR / (('mixed' if 'mixed' in extra else 'sample') + '.' + fmt)).read_bytes()
    if shape == 'pages':
        facts = json.loads((DIR / 'answers.json').read_text())
        data = pdf(facts['code'], facts['winner'], int(extra[0]))
    if shape == 'size':
        # Valid RIFF padding varies file size independently of duration and audio token cost.
        total = int(extra[0])*1024*1024
        size = total - len(data) - 8
        data = b'RIFF' + struct.pack('<I',total-8) + data[8:] + b'JUNK' + struct.pack('<I',size) + bytes(size)
    if shape == 'duration':
        buf = io.BytesIO()
        with wave.open(io.BytesIO(data)) as src, wave.open(buf, 'wb') as dst:
            dst.setparams(src.getparams())
            dst.writeframes(src.readframes(src.getnframes()) * int(extra[0]))
        data = buf.getvalue()
    b64 = base64.b64encode(data).decode()
    url = f'data:{mime};base64,{b64}'
    question = QUESTIONS['pdf' if fmt == 'pdf' else mime.split('/')[0]]
    part = dict(type='input_file', filename='sample.'+fmt, file_data=url)
    if shape == 'high':
        part['detail'] = 'high'
    elif shape == 'url':
        part = dict(type='input_file', file_url=url if not extra else 'https://example.invalid/sample.pdf')
    elif shape == 'nested':
        part = dict(type='input_audio', input_audio=dict(data=b64, format=fmt))
    elif shape == 'flat':
        part = dict(type='input_audio', data=b64, format=fmt)
    elif shape in ('audio', 'duration', 'size'):
        part = dict(type='input_audio', audio_url=url)
    elif shape == 'video':
        part = dict(type='input_video', video_url=url)
    elif shape == 'chat':
        part = dict(type='video_url', video_url=dict(url=url))
    elif shape in ('reference', 'ref', 'tool'):
        part = dict(type='input_video_reference', execution='client', video_id='sample')
    elif shape == 'baseline':
        part = None
    elif shape not in ('file', 'pages'):
        raise ValueError(shape)
    return part, question


def message(text, part=None):
    return dict(role='user', content=([part] if part else []) + [dict(type='input_text', text=text)])


def request(case, pos):
    part, question = media(case)
    inputs = [message(question, part)]
    if pos.startswith('tool'):
        inputs = [message(question if pos == 'tool' else 'Read the attachment. Reply OK only.'),
                  dict(type='function_call', call_id='call_1', name='Read', arguments='{}'),
                  dict(type='function_call_output', call_id='call_1', output=[part])]
    if pos == 'history':
        inputs = [message('Remember this. Reply OK only.', part)]
    if pos in ('history', 'toolhistory'):
        inputs.extend([dict(role='assistant', content=[dict(type='output_text', text='OK')]), message(question)])
    body = dict(model=MODEL, stream=True, store=False, reasoning=dict(effort='low'), input=inputs)
    if '-reference' in case:
        body.update(tools=[dict(type='video_read', execution='client')], include=['reasoning.encrypted_content'])
    if case == 'mp4-tool':
        body.update(tools=[dict(type='video', execution='client')])
    return body, question


def compact(x):
    if isinstance(x, dict):
        return {k:compact(v) for k,v in x.items()}
    if isinstance(x, list):
        return list(map(compact, x))
    if isinstance(x, str) and len(x) > 300:
        prefix, sep, data = x.partition(';base64,')
        return (prefix + sep if sep else '') + '<sha256:' + hashlib.sha256((data if sep else x).encode()).hexdigest() + '>'
    return x


def event(result, obj):
    kind = obj.get('type')
    response = obj.get('response', {})
    if response.get('id'):
        result['response_id'] = response['id']
    if kind == 'response.output_text.delta':
        result['answer'] += obj['delta']
    if kind in ('error', 'response.failed', 'response.incomplete'):
        result['error'] = obj.get('error') or response.get('error') or obj.get('message') or kind
        result['event_status'] = obj.get('status')
        return True
    if kind == 'response.completed':
        result['usage'] = response.get('usage')
        result['calls'] = [item for item in response.get('output', []) if item.get('type','').startswith('video_')]
        return True
    return False


def probe(name, body, ws=None):
    index = len(list(LOG.glob('*.json'))) + 1
    if index > 60:
        raise SystemExit('Budget exhausted')
    path = LOG / f'{index:02}.json'
    result = dict(case=name, client_id=str(uuid.uuid4()), body=compact(body), answer='')
    with path.open('x') as out:
        json.dump(result, out)
    cfg = json.loads((Path.home()/'.deepseek-code/config/config.json').read_text())
    key = next(p['api_key'] for p in cfg['providers'] if 'java-llm-proxy' in (p['name'],p['id']))
    try:
        if ws is None:
            conn = http.client.HTTPConnection('127.0.0.1', 8318, timeout=120)
            conn.request('POST', PATH, json.dumps(body).encode(), {'Authorization':'Bearer '+key,
                         'Content-Type':'application/json','Accept':'text/event-stream','X-Client-Request-Id':result['client_id']})
            res = conn.getresponse()
            result.update(status=res.status, request_id=res.getheader('x-request-id'))
            raw = res.read().decode(errors='replace')
            conn.close()
            if res.status != 200 or 'data:' not in raw:
                result['error'] = raw
            else:
                for line in raw.splitlines():
                    if line.startswith('data:') and line[5:].strip() != '[DONE]':
                        if event(result, json.loads(line[5:])):
                            break
        else:
            if 'previous_response_id' not in body:
                nonce = base64.b64encode(os.urandom(16)).decode()
                ws.write((f'GET {PATH} HTTP/1.1\r\nHost: 127.0.0.1:8318\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n'
                          f'Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: {nonce}\r\nOpenAI-Beta: {BETA}\r\n'
                          f'X-Client-Request-Id: {result["client_id"]}\r\nAuthorization: Bearer {key}\r\n\r\n').encode())
                ws.flush()
                result['status'] = int(ws.readline().split()[1])
                while ws.readline() not in (b'\r\n', b''):
                    pass
                if result['status'] != 101:
                    raise ConnectionError()
            send_frame(ws, body, True)
            while True:
                op, data = frame(ws)
                if op == 9:
                    send_frame(ws, data, True, 10)
                elif op == 8:
                    result['error'] = data[2:].decode(errors='replace')
                    break
                elif op == 1 and event(result, json.loads(data)):
                    break
    except Exception as exc:
        result['transport_error'] = type(exc).__name__
    safe = json.dumps(result, indent=2).replace(key, '[redacted]')
    path.write_text(safe+'\n')
    row = json.loads(safe)
    print(index, name, row.get('status'), row.get('usage',{}).get('input_tokens'), row['answer'],
          row.get('error',row.get('transport_error','')), flush=True)
    if result.get('status') in (401,403,429) or 'transport_error' in result:
        raise SystemExit('Stopped')
    return result


def run(name):
    case, _, pos = name.partition(':')
    # Reserve the full exchange up front, counting upgrades even if the first turn fails.
    ledger = [json.loads(path.read_text()) for path in LOG.glob('*.json')]
    spent = len(ledger) + sum(item['case'].endswith((':ws', ':toolws')) for item in ledger)
    if spent + (3 if pos in ('ws', 'toolws') else 1) > 60:
        raise SystemExit('Budget exhausted')
    body, question = request(case, pos)
    if pos not in ('ws', 'toolws'):
        probe(name, body)
        return
    body.update(type='response.create')
    body['input'][0]['content'][-1]['text'] = 'Remember the attachment. Reply OK only.'
    with socket.create_connection(('127.0.0.1',8318),timeout=90) as sock, sock.makefile('rwb') as stream:
        first = probe(name,body,stream)
        if first.get('usage') and first.get('response_id'):
            body.update(previous_response_id=first['response_id'],input=[message(question)])
            probe(name+':next',body,stream)
        send_frame(stream,b'',True,8)


if __name__ == '__main__':
    LOG.mkdir(exist_ok=True,parents=True)
    with (LOG / '.probe.lock').open('a') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX | fcntl.LOCK_NB)
        for name in sys.argv[1:]:
            run(name)
