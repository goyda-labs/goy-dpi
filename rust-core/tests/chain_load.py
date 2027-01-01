"""Windows x64 loopback: shared deadline and concurrent intermediate cancellations."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time

from chain_multi import check_cut
from race_after_reply import first_flight
from race_shared import N, abort, connect, echo, exchange, main
from throughput import receive
from torst_tls import peek_exact


def run(exe, listener, server, ctx, case):
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        path = Path(tmp) / "trace"
        logs = stack.enter_context(path.open("wb"))
        proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-chain:torst=3+s,torst=8+s"],
                                stdout=subprocess.PIPE, stderr=logs, text=True)
        stack.callback(proc.wait, 5)
        stack.callback(proc.terminate)
        port = int(proc.stdout.readline().strip().split(":")[-1])
        pool = stack.enter_context(ThreadPoolExecutor(3 * N))

        def accept():
            peer = stack.enter_context(listener.accept()[0])
            peer.settimeout(6)
            return peer

        def sends():
            trace = path.read_bytes()
            assert b"packet hook:" not in trace and b"incomplete send" not in trace, trace
            return trace.count(b"packet: reordered ClientHello FirstByte")

        client, peer = connect(listener, port)
        with client, peer:
            hello = first_flight(ctx)
            client.sendall(hello)
            assert receive(peer, len(hello)) == hello
            alert = bytes([21, 3, 3, 0, 2, 2, 40])
            peer.sendall(alert)
            assert receive(client, len(alert)) == alert
        time.sleep(0.35)
        assert sends() == 0
        if case == "silent":
            client, peer = connect(listener, port)
            with client, peer:
                client.settimeout(13)
                start = time.monotonic()
                client.sendall(hello)
                assert receive(peer, len(hello)) == hello
                times = []
                for offset in (3, 8):
                    check_cut(accept(), offset)
                    times.append(time.monotonic() - start)
                try:
                    assert client.recv(1) == b""
                except ConnectionResetError:
                    pass
                times.append(time.monotonic() - start)
                assert 9.7 < times[-1] < 11.5 and times[0] < times[1] < 9, times
                print("PASS silent, seconds", [round(t, 3) for t in times], flush=True)
            # The next selection must leave the failed packet stage.
            probe, target = connect(listener, port)
            with probe, target:
                job = pool.submit(exchange, probe, ctx, 42)
                assert echo(target, server) == 42
                job.result(timeout=6)
            assert sends() == 1
            print("PASS post-timeout selector advanced", flush=True)
            return

        pairs = list(pool.map(lambda _: connect(listener, port), range(N)))
        for client, peer in pairs:
            stack.callback(client.close)
            stack.callback(peer.close)
        # Match the unordered accepts by ClientHello.random, unchanged across records.
        cancel = {}
        jobs = []
        for i, (client, _) in enumerate(pairs):
            if i % 2:
                hello = first_flight(ctx)
                cancel[hello[11:43]] = client
                client.sendall(hello)
            else:
                jobs.append(pool.submit(exchange, client, ctx, i))
        for _, peer in pairs:
            assert peek_exact(peer, 43)[0] == 22
            abort(peer)
        pending, active = [], []
        for _ in pairs:
            peer = accept()
            check_cut(peer, 3)
            key = peek_exact(peer, 43)[11:43]
            if key in cancel:
                pending.append((cancel.pop(key), peer))
            else:
                active.append(peer)
        assert not cancel and len(pending) == len(active) == N // 2

        def reset(pair):
            client, peer = pair
            abort(client)
            # Require the proxy to close the intermediate upstream itself.
            try:
                assert peer.recv(1) == b""
            except ConnectionResetError:
                pass

        # Consume the complete intermediate request before checking for EOF.
        for _, peer in pending:
            for _ in range(2):
                size = int.from_bytes(receive(peer, 5)[3:], "big")
                receive(peer, size)
        if case == "early":
            list(pool.map(reset, pending))
        for peer in active:
            abort(peer)
        replies = []
        for _ in active:
            peer = accept()
            check_cut(peer, 8)
            replies.append(pool.submit(echo, peer, server))
        for job in jobs:
            job.result(timeout=6)
        assert sorted(job.result() for job in replies) == list(range(0, N, 2))
        if case == "late":
            time.sleep(0.35)
            list(pool.map(reset, pending))
        time.sleep(0.4)
        assert sends() == N
        client, peer = connect(listener, port)
        with client, peer:
            job = pool.submit(exchange, client, ctx, 42)
            check_cut(peer, 8)
            assert echo(peer, server) == 42
            job.result(timeout=6)
        assert sends() == N
        print("PASS", case, "cancelled", len(pending), "verified", len(jobs), "cached 8", flush=True)


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    for case in ("early", "late", "silent"):
        run(exe, listener, server, ctx, case)


if __name__ == "__main__":
    main(sys.argv[1], exercise)
