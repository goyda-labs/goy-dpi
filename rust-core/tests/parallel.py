"""Parallel loopback TCP benchmark. Requires psutil for proxy-only RSS."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from statistics import median
import socket
import subprocess
import sys
import threading
import time
import psutil
from throughput import LOCAL, hello, receive, drain, transmit

SIZE=64*1024**2
PING=bytes(range(64))


def echo(sock, count):
    for _ in range(count):
        data=receive(sock,len(PING))
        sock.sendall(data)


def ping(sock, count):
    times=[]
    for _ in range(count):
        start=time.perf_counter_ns()
        sock.sendall(PING)
        assert receive(sock,len(PING))==PING
        times.append((time.perf_counter_ns()-start)/1e6)
    return times


def trial(port,count,pool,prefix,upload,process,rss):
    with ExitStack() as stack:
        pairs=[]
        with socket.socket() as listener:
            listener.bind((LOCAL,0))
            listener.listen()
            listener.settimeout(10)
            target=listener.getsockname()[1]
            for _ in range(count):
                c=stack.enter_context(socket.create_connection((LOCAL,port or target),timeout=30))
                c.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1)
                if port:
                    c.sendall(bytes([5,1,0,5,1,0,1,127,0,0,1])+target.to_bytes(2,"big"))
                    assert receive(c,12)[:6]==bytes([5,0,5,0,0,1])
                p=stack.enter_context(listener.accept()[0])
                p.settimeout(30)
                p.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1)
                c.sendall(prefix)
                assert receive(p,len(prefix))==prefix
                pairs.append((c,p))
        servers=[pool.submit(echo,p,100) for c,p in pairs]
        clients=[pool.submit(ping,c,100) for c,p in pairs]
        rtts=sum((f.result() for f in clients),[])
        for f in servers:
            f.result()
        barrier=threading.Barrier(count+1,timeout=15)
        def send(s):
            barrier.wait()
            transmit(s,SIZE,b"")
            return time.perf_counter()
        tasks=[pool.submit(drain,p if upload else c) for c,p in pairs]
        sending=[pool.submit(send,c if upload else p) for c,p in pairs]
        start=time.perf_counter()
        barrier.wait()
        while any(not f.done() for f in sending):
            if process:
                rss.append(process.memory_info().rss)
            time.sleep(.002)
        for f in sending+tasks:
            f.result()
        return count*SIZE*8/(max(f.result() for f in sending)-start)/1e9,rtts


def run(exe,mode,count,prefix):
    with ExitStack() as stack:
        port=process=None
        if mode!="baseline":
            proxy=subprocess.Popen([exe,"serve","rules.txt","0",mode],stdout=subprocess.PIPE,text=True)
            stack.callback(proxy.wait,5)
            stack.callback(proxy.terminate)
            port=int(proxy.stdout.readline().strip().split(":")[-1])
            process=psutil.Process(proxy.pid)
        pool=stack.enter_context(ThreadPoolExecutor(2*count))
        rates=[[],[]]
        rtts=[]
        rss=[0]
        if process:
            before = process.cpu_times()
            started = time.perf_counter()
        for _ in range(3):
            for i in [0,1]:
                rate,samples=trial(port,count,pool,prefix,i==0,process,rss)
                rates[i].append(rate)
                rtts.extend(samples)
        extra = ""
        if process:
            elapsed = time.perf_counter() - started
            after = process.cpu_times()
            cpu = after.user + after.system - before.user - before.system
            gib = 6 * count * SIZE / 2**30
            extra = f" cpu_pct={100*cpu/elapsed:.2f} cpu_ms_GiB={1000*cpu/gib:.2f}"
        rtts.sort()
        print(f"TCP {mode} n={count} up_Gbps={median(rates[0]):.2f} down_Gbps={median(rates[1]):.2f} "
              f"rtt50_ms={median(rtts):.3f} rtt95_ms={rtts[int(len(rtts)*.95)-1]:.3f} "
              f"rss_MiB={max(rss)/2**20:.2f}{extra}",flush=True)


if __name__=="__main__":
    prefix=hello()
    for count in (1,4,8):
        for mode in ("baseline","direct","split:mid-sni"):
            run(sys.argv[1],mode,count,prefix)
