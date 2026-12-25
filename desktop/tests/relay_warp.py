"""Run inside an isolated Linux container with Mono and no external network."""
import os, socketserver, subprocess, sys, threading
seen = []
class Gateway(socketserver.StreamRequestHandler):
    def handle(self):
        self.request.settimeout(4)
        assert self.rfile.read(3)==bytes([5,1,0])
        self.wfile.write(bytes([5,0]))
        assert self.rfile.read(4)==bytes([5,1,0,3])
        host=self.rfile.read(self.rfile.read(1)[0]).decode()
        port=int.from_bytes(self.rfile.read(2),'big')
        seen.append((host,port))
        self.wfile.write(bytes([5,5,0,1])+bytes(6))
with socketserver.ThreadingTCPServer(('127.0.0.1',0),Gateway) as gw:
    threading.Thread(target=gw.serve_forever,daemon=True).start()
    env=dict(os.environ,GOYDPI_TG_SOCKS=str(gw.server_address[1]))
    cmd=['mono',sys.argv[1]]
    def run(op,data=''):
        return subprocess.check_output(cmd+[op],input=data,env=env,text=True,timeout=18).strip()
    choices=run('relays').splitlines()
    assert not run('fastest')
    assert set(seen)=={('kws2.'+host,443) for host in choices} and seen,seen
    print('Rejected relay probes through gateway:',len(seen))
    seen.clear()
    relay=subprocess.Popen(cmd+['start'],env=env,stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True)
    try:
        relay.stdin.write(choices[0]+'\n')
        relay.stdin.flush()
        link=relay.stdout.readline()
        assert link.startswith('tg://')
        assert int(run('check',link))<0
        assert seen and all(port in (80,443) for _,port in seen), seen
        print('Rejected MTProto connections through gateway:',len(seen))
    finally:
        relay.stdin.close()
        relay.wait(timeout=8)
