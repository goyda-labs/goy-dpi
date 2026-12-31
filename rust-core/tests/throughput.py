"""Measure TCP goodput on loopback. Run from rust-core with a release CLI."""
import argparse
import concurrent.futures
import contextlib
import socket
import ssl
import statistics
import subprocess
import time

LOCAL = "127.0.0.1"
MODES = ("baseline", "direct", "split:3,7", "split:mid-sni")
BLOCK = bytes(range(256))*1024


def hello(host="test.example.org"):
    # Use a realistic first write, then raw bytes. This is not a TLS bandwidth test.
    ctx = ssl.create_default_context()
    out = ssl.MemoryBIO()
    tls = ctx.wrap_bio(ssl.MemoryBIO(), out, server_hostname=host)
    try:
        tls.do_handshake()
    except ssl.SSLWantReadError:
        pass
    return out.read()


def receive(sock, size):
    out = bytearray()
    while len(out)<size:
        buf=sock.recv(size-len(out))
        if not buf:
            raise EOFError("short read")
        out.extend(buf)
    return bytes(out)


def transmit(sock, size, prefix):
    sock.sendall(prefix)
    left=size-len(prefix)
    while left>0:
        n=min(len(BLOCK),left)
        sock.sendall(BLOCK[:n])
        left-=n
    sock.shutdown(socket.SHUT_WR)
    if int.from_bytes(receive(sock,8),"big")!=size:
        raise ValueError("byte count mismatch")


def drain(sock):
    buffer=bytearray(len(BLOCK))
    count=0
    while True:
        n=sock.recv_into(buffer)
        if not n:
            break
        count+=n
    sock.sendall(count.to_bytes(8,"big"))


@contextlib.contextmanager
def proxy(exe, mode):
    proc=subprocess.Popen([exe,"serve","rules.txt","0",mode],stdout=subprocess.PIPE,text=True)
    try:
        yield int(proc.stdout.readline().strip().split(":")[-1])
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def trial(pool, port, size, prefix, upload):
    with socket.socket() as listener:
        listener.bind((LOCAL,0))
        listener.listen()
        listener.settimeout(10)
        dest=listener.getsockname()[1]
        with socket.create_connection((LOCAL,port or dest),timeout=30) as client:
            if port:
                client.sendall(bytes([5,1,0,5,1,0,1,127,0,0,1])+dest.to_bytes(2,"big"))
                if receive(client,12)[:6]!=bytes([5,0,5,0,0,1]):
                    raise ValueError("SOCKS connection failed")
            with listener.accept()[0] as peer:
                peer.settimeout(30)
                tx,rx=(client,peer) if upload else (peer,client)
                future=pool.submit(drain,rx)
                start=time.perf_counter()
                transmit(tx,size,prefix)
                duration=time.perf_counter()-start
                future.result()
                return size*8/duration/1e9


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("binary")
    parser.add_argument("--mib",type=int,default=256)
    parser.add_argument("--runs",type=int,default=5)
    args=parser.parse_args()
    if args.mib<1 or args.runs<1:
        parser.error("positive size and run count required")
    prefix=hello()
    with contextlib.ExitStack() as stack:
        pool=stack.enter_context(concurrent.futures.ThreadPoolExecutor(1))
        ports={m:stack.enter_context(proxy(args.binary,m)) for m in MODES[1:]}
        print(f"{args.mib} MiB TCP, {args.runs} runs, decimal Gbit/s, median")
        for upload in [True,False]:
            rows={m:[] for m in MODES}
            for r in range(args.runs+1):
                for i in range(len(MODES)):
                    mode=MODES[(r+i)%len(MODES)]
                    rate=trial(pool,ports.get(mode),args.mib*1024**2 if r else 16*1024**2,
                               prefix if upload else b"",upload)
                    if r:
                        rows[mode].append(rate)
            for mode,rates in rows.items():
                print("upload" if upload else "download",mode,round(statistics.median(rates),2),
                      [round(v,2) for v in rates],flush=True)


if __name__=="__main__":
    main()
