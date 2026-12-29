"""Bounded IPv4 loopback soak. Run from rust-core with psutil installed."""
import argparse
import contextlib
import os
import selectors
import socket
import struct
import subprocess
import time

import psutil

LOCAL = "127.0.0.1"


def read(sock, count):
    data = b""
    while len(data) < count:
        block = sock.recv(count - len(data))
        if not block:
            raise ConnectionError("short SOCKS reply")
        data += block
    return data


def udp(stack):
    sock = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
    sock.bind((LOCAL, 0))
    sock.setblocking(False)
    return sock


def associate(stack, server):
    tcp = stack.enter_context(socket.create_connection(server, timeout=5))
    tcp.sendall(b"\x05\x01\x00")
    if read(tcp, 2) != b"\x05\x00":
        raise ConnectionError("SOCKS auth")
    tcp.sendall(bytes([5, 3, 0, 1]) + bytes(6))
    reply = read(tcp, 10)
    if reply[:8] != bytes([5, 0, 0, 1, 127, 0, 0, 1]):
        raise ConnectionError("UDP ASSOCIATE")
    return LOCAL, int.from_bytes(reply[8:], "big")


def run(args, proc, server):
    with contextlib.ExitStack() as stack:
        sel = stack.enter_context(selectors.DefaultSelector())
        monitor = psutil.Process(proc.pid)
        # The listener announces its port before the runtime starts the workers.
        deadline = time.monotonic() + 2
        workers = 4 if os.name == "nt" else 2
        while monitor.num_threads() < workers + 1 and time.monotonic() < deadline:
            time.sleep(0.01)
        initial_threads = monitor.num_threads()
        clients = []
        for i in range(args.clients):
            echo = udp(stack)
            sock = udp(stack)
            sock.connect(associate(stack, server))
            header = bytes([0, 0, 0, 1, 127, 0, 0, 1]) + struct.pack("!H", echo.getsockname()[1])
            clients.append((sock, header))
            sel.register(echo, selectors.EVENT_READ, (i, True))
            sel.register(sock, selectors.EVENT_READ, (i, False))

        def exchange(seq, indices):
            pending = set(indices)
            arrived = set()
            for pos, i in enumerate(indices):
                sock, header = clients[i]
                if seq and pos and pos % args.batch == 0:
                    time.sleep(0.001)
                sock.send(header + struct.pack("!QQ", i, seq) + bytes(1184))
            deadline = time.monotonic() + 2
            while pending:
                left = deadline - time.monotonic()
                if left <= 0:
                    raise TimeoutError(f"round={seq} missing_at_echo={len(pending - arrived)} "
                                       f"missing_on_return={len(pending & arrived)}")
                for key, _ in sel.select(left):
                    i, upstream = key.data
                    data, addr = key.fileobj.recvfrom(65536)
                    payload = struct.pack("!QQ", i, seq) + bytes(1184)
                    expected = payload if upstream else clients[i][1] + payload
                    if data != expected or i not in pending:
                        raise ValueError(f"unexpected datagram round={seq} client={i}")
                    if upstream:
                        arrived.add(i)
                        key.fileobj.sendto(data, addr)
                    else:
                        pending.remove(i)

        if args.cold:
            # One burst, independent of pacing used in the subsequent rounds.
            exchange(0, range(len(clients)))
            print(f"cold_start={len(clients)}", flush=True)
        else:
            for i in range(len(clients)):
                exchange(0, [i])
            print("preflight complete", flush=True)
        start = time.monotonic()
        seq = 0
        peak = 0
        sample = start + 1
        report = start
        cpu = monitor.cpu_times()
        while True:
            tick = time.monotonic()
            seq += 1
            exchange(seq, range(len(clients)))
            now = time.monotonic()
            elapsed = now - start
            if now >= sample or elapsed >= args.seconds:
                rss = monitor.memory_info().rss / 2**20
                peak = max(peak, rss)
                sample = now + 1
                usage = monitor.cpu_times()
                avg = (usage.user + usage.system - cpu.user - cpu.system) * 100 / elapsed
                if now >= report or elapsed >= args.seconds:
                    print(f"elapsed={elapsed:.1f} echoes={seq*args.clients} cpu_pct={avg:.2f} "
                          f"threads={monitor.num_threads()} rss_MiB={rss:.2f} peak_MiB={peak:.2f}", flush=True)
                    report = now + 30
                if elapsed >= args.seconds:
                    break
            time.sleep(max(0, tick + args.period_ms / 1000 - now))
    deadline = time.monotonic() + 5
    while monitor.num_threads() > initial_threads and time.monotonic() < deadline:
        time.sleep(0.1)
    if monitor.num_threads() > initial_threads:
        raise RuntimeError("session threads not released")
    print(f"after_close_threads={monitor.num_threads()} rss_MiB={monitor.memory_info().rss/2**20:.2f}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("binary")
    parser.add_argument("--clients", type=int, default=128, choices=range(1, 129))
    parser.add_argument("--cycles", type=int, default=1)
    parser.add_argument("--cold", action="store_true")
    parser.add_argument("--batch", type=int, default=128, choices=range(1, 129))
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--period-ms", type=int, default=50)
    args = parser.parse_args()
    if args.cycles < 1 or args.seconds < 1 or not 1 <= args.period_ms <= 1000:
        parser.error("invalid duration or period")
    with subprocess.Popen([args.binary, "serve", "rules.txt", "0", "direct", "--max-sessions", "128"],
                          stdout=subprocess.PIPE) as proc:
        try:
            server = LOCAL, int(proc.stdout.readline().rsplit(b":", 1)[1])
            for cycle in range(args.cycles):
                print(f"cycle={cycle+1}", flush=True)
                run(args, proc, server)
                if cycle + 1 < args.cycles:
                    time.sleep(0.25)
        finally:
            proc.kill()
