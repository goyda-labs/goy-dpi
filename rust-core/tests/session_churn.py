"""Bounded local SOCKS5 churn. Measure the proxy only, after warmup and drain."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import socket
import socketserver
import subprocess
import threading
import time

import psutil

LOCAL = "127.0.0.1"


class Server(socketserver.ThreadingTCPServer):
    request_queue_size = 64
    allow_reuse_address = True


class Echo(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(10)
        with self.request.makefile("rb") as stream:
            self.request.sendall(stream.read(65537))


def expect(sock, data):
    while data:
        chunk = sock.recv(len(data))
        if not chunk or not data.startswith(chunk):
            raise RuntimeError("unexpected SOCKS response or echo")
        data = data[len(chunk):]


def exchange(port, target, i):
    with socket.create_connection((LOCAL, port), timeout=10) as client:
        if i % 4 == 0:
            client.sendall(bytes([5, 1]))  # EOF in the middle of negotiation
            return
        if i % 4 == 1:
            client.sendall(bytes([5, 1, 2]))
            expect(client, bytes([5, 255]))
            return
        client.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1]) + target.to_bytes(2, "big"))
        expect(client, bytes([5, 0, 5, 0, 0, 1]))
        remaining = 6
        while remaining:
            part = client.recv(remaining)
            if not part:
                raise RuntimeError("truncated CONNECT response")
            remaining -= len(part)
        payload = i.to_bytes(4, "big") * (16 if i % 4 == 2 else 16384)
        client.sendall(payload)
        client.shutdown(socket.SHUT_WR)
        expect(client, payload)
        if client.recv(1):
            raise RuntimeError("extra payload")


def sample(process):
    resources = process.num_handles() if hasattr(process, "num_handles") else process.num_fds()
    return dict(resources=resources, rss=process.memory_info().rss, threads=process.num_threads())


def drain(process, ceiling):
    deadline = time.monotonic() + 5
    while True:
        time.sleep(0.15)
        point = sample(process)
        if point["resources"] <= ceiling or time.monotonic() >= deadline:
            return point


def trial(binary, target, plan, rounds):
    with subprocess.Popen([binary, "serve", "rules.txt", "0", plan],
                          stdout=subprocess.PIPE, text=True) as proxy:
        try:
            process = psutil.Process(proxy.pid)
            with ThreadPoolExecutor(12) as pool:
                try:
                    line = pool.submit(proxy.stdout.readline).result(timeout=15)
                except BaseException:
                    proxy.kill()
                    raise
                port = int(line.rsplit(":", 1)[1])

                def batch(n):
                    list(pool.map(lambda i: exchange(port, target, i), range(n)))

                batch(96)
                time.sleep(0.5)
                baseline = sample(process)
                samples = []
                for _ in range(rounds):
                    batch(128)
                    samples.append(drain(process, baseline["resources"] + 4))
                exchange(port, target, 3)
                final = drain(process, baseline["resources"] + 4)
                delta = {key: final[key] - baseline[key] for key in baseline}
                return dict(plan=plan, measured_sessions=128 * rounds, baseline=baseline,
                            samples=samples, final=final, delta=delta,
                            passed=delta["resources"] <= 4 and delta["threads"] <= 4)
        finally:
            proxy.kill()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary")
    parser.add_argument("--rounds", type=int, default=8)
    parser.add_argument("--output", type=Path, default=Path("target/session-churn.json"))
    args = parser.parse_args()
    if not 1 <= args.rounds <= 64:
        parser.error("expected 1..64 rounds")
    args.output.parent.mkdir(exist_ok=True, parents=True)
    results = []
    with Server((LOCAL, 0), Echo) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            for plan in ("direct", "split:1"):
                row = trial(args.binary, server.server_address[1], plan, args.rounds)
                results.append(row)
                print(plan, row["measured_sessions"], row["delta"], flush=True)
                args.output.write_text(json.dumps(results, indent=2), encoding="utf-8")
        finally:
            server.shutdown()
    if not all(row["passed"] for row in results):
        raise SystemExit("resource growth exceeded tolerance")


if __name__ == "__main__":
    main()
