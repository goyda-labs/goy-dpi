"""WinDivert loopback. A slow TLS server must not lose a plan on one timeout."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time

from chain_multi import check_cut, check_records
from race_after_reply import first_flight
from race_shared import N, abort, connect, echo, exchange, main
from throughput import receive
from torst_tls import peek_exact


def run(exe, listener, server, ctx, cached, mixed=None, numeric=False, switch=False, composite=False):
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        path = Path(tmp) / "trace"
        logs = stack.enter_context(path.open("wb"))
        final = "1+s/3+s/8+s" if composite else "8+s"
        proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-chain:reset=3+s,reset=" + final],
                                stdout=subprocess.PIPE, stderr=logs, text=True)
        stack.callback(proc.wait, 5)
        stack.callback(proc.terminate)
        port = int(proc.stdout.readline().strip().split(":")[-1])
        pool = stack.enter_context(ThreadPoolExecutor(2 * N))

        def accept():
            peer = stack.enter_context(listener.accept()[0])
            peer.settimeout(14)
            return peer

        def pair():
            if mixed and not numeric:
                client, peer = connect(listener, port)
                stack.callback(client.close)
                stack.callback(peer.close)
                client.settimeout(15)
                peer.settimeout(14)
                return client, peer
            # Numeric IPv4 avoids a localhost IPv6 fallback affecting the RTT sample.
            client = stack.enter_context(socket.create_connection(("127.0.0.1", port), timeout=15))
            client.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1, 1, 187]))
            assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
            return client, accept()

        def select_record():
            client, peer = pair()
            hello = first_flight(ctx)
            client.sendall(hello)
            assert receive(peer, len(hello)) == hello
            alert = bytes([21, 3, 3, 0, 2, 2, 40])
            peer.sendall(alert)
            assert receive(client, len(alert)) == alert
            client.close()
            peer.close()
            time.sleep(0.35)
            client, peer = pair()
            job = pool.submit(exchange, client, ctx, 42)
            header = peek_exact(peer, 5)
            peek_exact(peer, 5 + int.from_bytes(header[3:], "big"))
            abort(peer)
            peer = accept()
            check_cut(peer, 3)
            abort(peer)
            peer = accept()
            check_records(peer, [1, 3, 8] if composite else [8])
            assert echo(peer, server) == 42
            job.result(timeout=5)
            time.sleep(0.35)

        if cached:
            select_record()
        if switch:
            return mixed(pair, pool, ctx, server, select_record, path)
        if mixed:
            return mixed(pair, pool, ctx, server, cached, path)
        for delay in (None, 5.2, 6.2):
            # All CONNECTs must select the same generation before any timer starts.
            pairs = [pair() for _ in range(N if delay is None else 1)]
            start = time.monotonic()
            jobs = [pool.submit(exchange, c, ctx, 42) for c, _ in pairs]
            for (_, peer), job in zip(pairs, jobs):
                if cached:
                    check_cut(peer, 8)
                else:
                    head = peek_exact(peer, 5)
                    assert b"localhost" in peek_exact(peer, 5 + int.from_bytes(head[3:], "big"))
                if delay is None:
                    try:
                        job.result(timeout=7)
                    except (ConnectionError, ssl.SSLError):
                        pass
                    else:
                        raise AssertionError("silent endpoint succeeded")
                    assert 3.8 <= time.monotonic() - start < 6
                    peer.close()
                else:
                    assert echo(peer, server, delay) == 42
                    job.result(timeout=5)
            elapsed = time.monotonic() - start
            time.sleep(0.35)
            trace = path.read_bytes()
            assert trace.count(b"packet: reordered ClientHello FirstByte") == int(cached), trace
            print("PASS", "cached 8" if cached else "direct", delay, round(elapsed, 3), flush=True)


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    for cached in (False, True):
        run(exe, listener, server, ctx, cached)


if __name__ == "__main__":
    main(sys.argv[1], exercise)
