"""Packaged core smoke test. Uses a temporary profile, no system network changes."""
import json, os, pathlib, subprocess, sys, tempfile, urllib.parse, urllib.request, socket, time
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import threading
class TestHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"local-probe")
    def log_message(self,*args): pass
server=ThreadingHTTPServer(('127.0.0.1',0),TestHandler)
threading.Thread(target=server.serve_forever,daemon=True).start()
with tempfile.TemporaryDirectory() as home:
    with socket.socket() as sock:
        sock.bind(('127.0.0.1',0))
        port=sock.getsockname()[1]
    core=subprocess.Popen([sys.argv[1],'-watch','-socks-port',str(port)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,env={**os.environ,'HOME':home,'XDG_CONFIG_HOME':home})
    try:
        base=core.stdout.readline().strip()
        token=base.split('/')[-2]
        def api(op,**kwargs):
            req=urllib.request.Request(base+'api',json.dumps(dict(op=op,**kwargs)).encode(),{'X-GoyDPI':token})
            return json.load(urllib.request.urlopen(req,timeout=130))
        def post(op,**kwargs):
            return urllib.request.urlopen(base+'action',urllib.parse.urlencode(dict(token=token,action=op,**kwargs)).encode()).read().decode()
        assert api('install')
        assert (pathlib.Path(home)/('Applications/GoyDPI.app' if sys.platform=='darwin' else '.local/opt/GoyDPI')).exists()
        assert 'ai_all' in api('state')['groups']
        api('rules',hosts='example.com example.com',block='bad.example.com')
        assert api('state')['rules']['Include']=='example.com'
        api('profile',name='Мобильный интернет')
        assert not api('state')['rules']['Include']
        import re
        presets=re.findall(r'<option value="((?:tpws-[a-z0-9-]+|split|oob))"',urllib.request.urlopen(base).read().decode())
        assert len(set(presets))==8,presets
        for preset in presets:
            result=post('start',preset=preset)
            assert 'Остановить' in result, preset
            if preset.startswith('tpws'):
                # tpws intentionally rejects loopback destinations.
                if '--network' in sys.argv:
                    rows=api('health',via='proxy')
                    print([(row['Name'],row['Status']) for row in rows])
                    assert any(row['Status'].startswith('HTTP 2') for row in rows)
                post('stop')
                print(preset,'ok')
                continue
            out=subprocess.run(['curl','-fsS','--max-time','5','--noproxy','','--socks5-hostname',f'127.0.0.1:{port}',f'http://127.0.0.1:{server.server_port}/'],stdout=subprocess.PIPE)
            assert out.stdout==b'local-probe',preset
            assert 'Запустить' in post('stop')
            print(preset,'ok')
        if '--network' in sys.argv:
            result=api('pick',start='false')
            assert 'Выбрано' in result, result
            print('Strategy report:',result)
            report=pathlib.Path(api('report'))
            assert report.read_text().strip()==result.strip()
        assert api('tgRelays')
        try:
            api('tgStart')
            raise AssertionError('missing profile must not start a direct relay')
        except urllib.error.HTTPError as ex:
            assert 'WARP' in ex.read().decode()
        assert not api('state')['tg']
        api('tgStart',tgWarp='false')
        assert api('state')['tg']
        if '--network' in sys.argv:
            try: print('Relay check:',api('tgCheck'))
            except urllib.error.HTTPError as ex: print('Relay check:',ex.read().decode().strip())
        api('tgStop')
        assert not api('state')['tg']
        print('Telegram relay started and stopped')
    finally:
        core.stdin.close()
        core.wait(timeout=12)
        server.shutdown()
