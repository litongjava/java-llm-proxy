"""Start the packaged proxy away from the checkout, with logs/ blocked by a regular file."""
import subprocess
import tempfile
import time
import urllib.request
from pathlib import Path
from oauth_integration_test import free_port

ROOT = Path(__file__).resolve().parents[1]


def check(override):
    with tempfile.TemporaryDirectory(dir=ROOT / 'target') as directory:
        work = Path(directory)
        (work / 'logs').write_text('not a directory')
        data = work / 'state'
        logs = work / 'custom' if override else data / 'logs'
        if override:
            (work / 'app.properties').write_text('proxy.logs-dir=custom\n')
        port = free_port()
        args = ['java', f'-Duser.home={work}', '-jar', str(ROOT / 'target/java-llm-proxy-1.0.0.jar'),
                f'--server.port={port}', f'--proxy.data-dir={data}', '--proxy.management-token=local-check']
        with (work / 'console.txt').open('wb') as console:
            process = subprocess.Popen(args, cwd=work, stdout=console, stderr=console)
            try:
                for _ in range(150):
                    if process.poll() is not None:
                        raise AssertionError('proxy stopped during startup')
                    try:
                        request = urllib.request.Request(f'http://127.0.0.1:{port}/api/status',
                                                         headers={'Authorization': 'Bearer local-check'})
                        with urllib.request.urlopen(request, timeout=3) as response:
                            assert response.status == 200
                        break
                    except ConnectionError:
                        time.sleep(.1)
                    except urllib.error.URLError:
                        time.sleep(.1)
                else:
                    raise AssertionError('proxy did not become ready')
                assert any(p.stat().st_size for p in logs.glob('log.*.log')), logs
                assert not override or not (data / 'logs').exists()
            finally:
                process.terminate()
                process.wait(timeout=15)
        assert 'Failed to create parent directories' not in (work / 'console.txt').read_text()


if __name__ == '__main__':
    check(False)
    check(True)
    print('PASS: Logback uses data-dir/logs and explicit logs-dir with unusable working-directory logs/')
