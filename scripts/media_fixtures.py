"""Generate the small M0 fixtures with Python and ffmpeg (flite). No source files needed."""
import json
import secrets
import subprocess
from pathlib import Path

DIR = Path(__file__).resolve().parent / 'fixtures/media'


def pdf(code, winner, pages=2):
    # Page two has no text layer. Its four unlabeled bars differ only in height.
    objects = ['<< /Type /Catalog /Pages 2 0 R >>', '',
               '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>']
    kids = []
    for index in range(pages):
        number = len(objects) + 1
        kids.append(f'{number} 0 R')
        objects.append(f'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 320 240] '
                       f'/Resources << /Font << /F1 3 0 R >> >> /Contents {number + 1} 0 R >>')
        content = ' '
        if index == 0:
            content = f'BT /F1 22 Tf 40 120 Td (Ticket {code}) Tj ET'
        if index == pages - 1:
            content = '0.1 0.3 0.8 rg ' + ' '.join(
                f'{30 + n * 70} 20 42 {199 if n + 1 == winner else 50 + 20 * n} re f' for n in range(4))
        objects.append(f'<< /Length {len(content)} >>\nstream\n{content}\nendstream')
    objects[1] = f'<< /Type /Pages /Kids [{" ".join(kids)}] /Count {pages} >>'
    buf = bytearray(b'%PDF-1.4\n')
    offsets = []
    for i, obj in enumerate(objects, 1):
        offsets.append(len(buf))
        buf.extend(f'{i} 0 obj\n{obj}\nendobj\n'.encode())
    start = len(buf)
    buf.extend(f'xref\n0 {len(objects)+1}\n0000000000 65535 f \n'.encode())
    for offset in offsets:
        buf.extend(f'{offset:010} 00000 n \n'.encode())
    buf.extend(f'trailer\n<< /Size {len(objects)+1} /Root 1 0 R >>\nstartxref\n{start}\n%%EOF\n'.encode())
    return bytes(buf)


def ff(*args):
    subprocess.run(['ffmpeg', '-nostdin', '-v', 'error', *args], cwd=DIR, check=True)


if __name__ == '__main__':
    DIR.mkdir(parents=True, exist_ok=False)
    code = secrets.randbelow(900000) + 100000
    winner = secrets.randbelow(4) + 1
    word = secrets.choice('lemon castle panda sunset river apple monkey tiger purple window'.split())
    digits = secrets.SystemRandom().sample(range(10), 4)
    (DIR / 'sample.pdf').write_bytes(pdf(code, winner))
    phrase = f'The secret word is {word}. I repeat. The secret word is {word}. Thank you.'
    ff('-f', 'lavfi', '-i', f'flite=text={phrase}:voice=slt', '-af', 'apad', '-t', '6', '-ar', '16000', 'sample.wav')
    ff('-i', 'sample.wav', '-b:a', '48k', 'sample.mp3')
    draw = ','.join(f"drawtext=text={n}:fontsize=108:x=(w-tw)/2:y=(h-th)/2:fontcolor=white:enable='gte(t,{i*1.5})*lt(t,{(i+1)*1.5})'"
                    for i, n in enumerate(digits))
    for ext, codec, audio in [('mp4', 'libx264', 'aac'), ('webm', 'libvpx-vp9', 'libopus')]:
        ff('-f', 'lavfi', '-i', 'color=black:s=320x180:d=6:r=10', '-vf', draw, '-c:v', codec, '-threads', '2', f'sample.{ext}')
        ff('-i', f'sample.{ext}', '-i', 'sample.wav', '-c:v', 'copy', '-c:a', audio, f'mixed.{ext}')
    (DIR / 'answers.json').write_text(json.dumps(dict(code=code, winner=winner, word=word, digits=digits)) + '\n')
