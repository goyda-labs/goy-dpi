"""Short, fixed-rate TCP loopback test. Run from rust-core with psutil."""
from contextlib import ExitStack
import argparse
import socket
import subprocess
import time

import psutil
from throughput import LOCAL, receive

COUNT = 128
ROUNDS = 200
PERIOD = 0.05


def trial(binary, mode, size=1024):
    with ExitStack() as stack:
        proxy = stack.enter_context(subprocess.Popen(
            [binary, "serve", "rules.txt", "0", mode, "--max-sessions", str(COUNT)],
            stdout=subprocess.PIPE))
        stack.callback(proxy.kill)
        port = int(proxy.stdout.readline().rsplit(b":", 1)[1])
        process = psutil.Process(proxy.pid)
        pairs = []
        with socket.socket() as listener:
            listener.bind((LOCAL, 0))
            listener.listen()
            listener.settimeout(5)
            target = listener.getsockname()[1].to_bytes(2, "big")
            for i in range(COUNT):
                client = stack.enter_context(socket.create_connection((LOCAL, port), timeout=5))
                client.sendall(bytes([5,1,0,5,1,0,1,127,0,0,1])+target)
                if receive(client, 12)[:6] != bytes([5,0,5,0,0,1]):
                    raise ConnectionError("CONNECT failed")
                peer = stack.enter_context(listener.accept()[0])
                peer.settimeout(5)
                for sock in (client, peer):
                    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                pairs.append((client, peer, bytes([i])*(size-4)))
        start = time.monotonic()
        before = process.cpu_times()
        rss = threads = 0
        for seq in range(ROUNDS):
            marker = seq.to_bytes(4, "big")
            for client, _, payload in pairs:
                client.sendall(marker + payload)
            for _, peer, payload in pairs:
                data = receive(peer, size)
                if data != marker + payload:
                    raise ValueError("upload mismatch")
                peer.sendall(data)
            for client, _, payload in pairs:
                if receive(client, size) != marker + payload:
                    raise ValueError("download mismatch")
            rss = max(rss, process.memory_info().rss)
            threads = max(threads, process.num_threads())
            time.sleep(max(0, start + (seq+1)*PERIOD - time.monotonic()))
        elapsed = time.monotonic() - start
        after = process.cpu_times()
        cpu = after.user + after.system - before.user - before.system
        print(f"TCP fixed {mode} n={COUNT} bytes={size} echoes={COUNT*ROUNDS} seconds={elapsed:.2f} "
              f"cpu_pct={100*cpu/elapsed:.2f} rss_MiB={rss/2**20:.2f} threads={threads}", flush=True)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("binary")
    cli.add_argument("--size", type=int, choices=(64, 1024), default=1024)
    args = cli.parse_args()
    for plan in ("direct", "split:mid-sni"):
        trial(args.binary, plan, args.size)
