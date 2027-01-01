"""WinDivert loopback. Force two resets then verify the exact cached TLS cut."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import time

from race_after_reply import first_flight
from race_shared import abort, connect, echo, exchange, main
from throughput import receive
from torst_tls import peek_exact


def check_cut(peer, offset):
    head = peek_exact(peer, 5)
    cut = 5 + int.from_bytes(head[3:], "big")
    data = peek_exact(peer, cut + 5)
    assert data[cut:cut+3] == head[:3] and data[cut-offset:cut] == b"localhost"[:offset], offset


def check_records(peer, cuts):
    size = 0
    body = bytearray()
    boundaries = []
    for _ in range(len(cuts) + 1):
        header = peek_exact(peer, size + 5)[size:]
        assert header[:2] == bytes([22, 3])
        end = size + 5 + int.from_bytes(header[3:], "big")
        body.extend(peek_exact(peer, end)[size+5:])
        boundaries.append(len(body))
        size = end
    start = body.index(b"localhost")
    assert boundaries[:-1] == [start + cut for cut in cuts], boundaries


def exercise(exe, listener, server, ctx):
    for plan, first, winner in [
        ("reset=3+s,reset=8+s", [3], [8]),
        ("reset=1+s/8+s,reset=1+s/3+s/8+s", [1, 8], [1, 3, 8]),
        ("reset=1+s/8+s,reset=end-3/end-1", [1, 8], [6, 8]),
    ]:
        scenario(exe, listener, server, ctx, plan, first, winner)


def scenario(exe, listener, server, ctx, plan, first, winner):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        path = Path(tmp) / "trace"
        logs = stack.enter_context(path.open("wb"))
        proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-chain:" + plan],
                                stdout=subprocess.PIPE, stderr=logs, text=True)
        stack.callback(proc.wait, 5)
        stack.callback(proc.terminate)
        port = int(proc.stdout.readline().strip().split(":")[-1])
        pool = stack.enter_context(ThreadPoolExecutor(1))
        client, peer = connect(listener, port)
        with client, peer:
            hello = first_flight(ctx)
            client.sendall(hello)
            assert receive(peer, len(hello)) == hello
            alert = bytes([21, 3, 3, 0, 2, 2, 40])
            peer.sendall(alert)
            assert receive(client, len(alert)) == alert
        time.sleep(0.35)
        assert b"reordered" not in path.read_bytes()
        for cold in (True, False):
            client, peer = connect(listener, port)
            stack.callback(client.close)
            stack.callback(peer.close)
            job = pool.submit(exchange, client, ctx, 42)
            if cold:
                head = peek_exact(peer, 5)
                original = peek_exact(peer, 5 + int.from_bytes(head[3:], "big"))
                assert b"localhost" in original
                abort(peer)
                with listener.accept()[0] as reserve:
                    reserve.settimeout(5)
                    check_records(reserve, first)
                    abort(reserve)
                peer = stack.enter_context(listener.accept()[0])
                peer.settimeout(5)
            check_records(peer, winner)
            assert echo(peer, server) == 42
            job.result(timeout=6)
            time.sleep(0.4)
            assert path.read_bytes().count(b"packet: reordered ClientHello FirstByte") == 1
            print("PASS", plan, "cold" if cold else "cached", flush=True)


if __name__ == "__main__":
    main(sys.argv[1], exercise)
