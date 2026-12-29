"""Run from rust-core with Python 3.9+ and a built CLI path."""
import concurrent.futures
import socket
import socketserver
import subprocess
import sys
import threading

# Leave headroom for scheduling delays on shared CI runners.
SOCKET_TIMEOUT = 15

class EchoServer(socketserver.ThreadingTCPServer):
    request_queue_size = 32

class Echo(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(SOCKET_TIMEOUT)
        with self.request.makefile('rb') as f:
            data = f.read()
        self.request.sendall(data)

def receive(s, size):
    buf = b''
    while len(buf) < size:
        chunk = s.recv(size - len(buf))
        assert chunk, "unexpected EOF"
        buf += chunk
    return buf

def connect():
    return socket.create_connection(('127.0.0.1', port), timeout=SOCKET_TIMEOUT)

def request(cmd, addr, dst, expected):
    with connect() as s:
        s.sendall(bytes([5,1,0]))
        assert receive(s, 2) == bytes([5,0])
        s.sendall(bytes([5,cmd,0])+addr+dst.to_bytes(2,'big'))
        header = receive(s,4)
        assert header[:3] == bytes([5,expected,0]), header
        receive(s, 6 if header[3] == 1 else 18)
        if expected == 0:
            data = bytes(range(256))*1024
            s.sendall(data)
            s.shutdown(socket.SHUT_WR)
            assert receive(s,len(data)) == data
            assert not s.recv(1)

def domain(name):
    return bytes([3,len(name)])+name.encode()

def udp_check():
    with connect() as control, socket.socket(type=socket.SOCK_DGRAM) as client, socket.socket(type=socket.SOCK_DGRAM) as peer:
        client.bind(("127.0.0.1",0))
        peer.bind(("127.0.0.1",0))
        for sock in (client,peer):
            sock.settimeout(3)
        control.sendall(bytes([5,1,0,5,3,0,1])+bytes(6))
        assert receive(control,2)==bytes([5,0])
        reply=receive(control,10)
        assert reply[:8]==bytes([5,0,0,1,127,0,0,1])
        endpoint=("127.0.0.1",int.from_bytes(reply[-2:],"big"))
        header=bytes(3)+local+peer.getsockname()[1].to_bytes(2,"big")
        client.sendto(bytes([0,0,1])+header[3:]+b"fragment",endpoint)
        for data in (b"",bytes(range(256))*5,b"end"):
            client.sendto(header+data,endpoint)
            received,remote=peer.recvfrom(4096)
            assert received==data
            if not data:
                with socket.socket(type=socket.SOCK_DGRAM) as stranger:
                    stranger.sendto(b"not allowed",remote)
                    stranger.sendto(header+b"wrong client",endpoint)
            peer.sendto(data,remote)
            assert client.recvfrom(4096)==(header+data,endpoint)
        # Activate a second address family on the same association, then reuse IPv4.
        if socket.has_ipv6:
            with socket.socket(socket.AF_INET6, socket.SOCK_DGRAM) as peer6:
                try:
                    peer6.bind(("::1", 0))
                except OSError:
                    return
                peer6.settimeout(3)
                header6 = bytes([0, 0, 0, 4]) + socket.inet_pton(socket.AF_INET6, "::1")
                header6 += peer6.getsockname()[1].to_bytes(2, "big")
                for dest, prefix in ((peer6, header6), (peer, header)):
                    client.sendto(prefix + b"echo", endpoint)
                    payload, remote = dest.recvfrom(4096)
                    assert payload == b"echo"
                    dest.sendto(payload, remote)
                    assert client.recvfrom(4096) == (prefix + payload, endpoint)

local = bytes([1,127,0,0,1])
exe = sys.argv[1]
with EchoServer(('127.0.0.1',0), Echo) as server:
    threading.Thread(target=server.serve_forever,daemon=True).start()
    target = server.server_address[1]
    proc = subprocess.Popen([exe,'serve','rules.txt','0',sys.argv[2] if len(sys.argv)>2 else 'split:3,7'],stdout=subprocess.PIPE,text=True)
    try:
        port = int(proc.stdout.readline().strip().split(':')[-1])
        with connect() as s:
            s.sendall(bytes([5,1,2]))
            assert receive(s,2) == bytes([5,255])
        request(1,domain('X.Blocked.Example.'),80,2)
        request(1,bytes([1,192,0,2,1]),80,2)
        request(1,local,port,2)
        request(2,local,target,7)
        udp_check()
        request(1,domain('bad..name'),80,8)
        request(1,domain('localhost'),target,0)
        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            list(pool.map(lambda _: request(1,local,target,0),range(16)))
        print('PASS: auth, domain/IP rules, recursion, UDP relay and BIND rejection, malformed host, localhost, 16 transfers')
    finally:
        proc.terminate()
        proc.wait(timeout=5)
        server.shutdown()
