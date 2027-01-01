"""Windows x64 loopback. A warm batch must not renew an expired decision."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import argparse
import socket
import subprocess
import time
import tempfile
from pathlib import Path

from race_shared import HOST, N, abort, connect, echo, exchange, main


def exercise(exe, listener, server, ctx):
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "driver.log"
        with path.open("wb") as stream:
            run(exe, listener, server, ctx, path, stream)


def run(exe, listener, server, ctx, path, stream):
    def check_sends(expected):
        trace = path.read_bytes()
        count = trace.count(b"packet: reordered ClientHello MidSni")
        assert count == expected, (count, expected, trace)
        print("cumulative packet sends", count, flush=True)

    proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-packet-race"],
                            stdout=subprocess.PIPE, stderr=stream, text=True)
    try:
        address = proc.stdout.readline().strip()
        assert address, path.read_bytes()
        port = int(address.split(":")[-1])
        with ThreadPoolExecutor(2 * N) as pool, ExitStack() as old:
            def verify(seed=False, delay=0):
                client, peer = connect(listener, port)
                with client, peer:
                    request = pool.submit(exchange, client, ctx, 42)
                    if seed:
                        assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
                        abort(peer)
                        with listener.accept()[0] as reserve:
                            reserve.settimeout(8)
                            assert echo(reserve, server) == 42
                    else:
                        assert echo(peer, server, delay) == 42
                    request.result()
                time.sleep(0.35)

            verify(seed=args.reverse)
            check_sends(int(args.reverse))
            with ExitStack() as stack:
                pairs = list(pool.map(lambda _: connect(listener, port), range(N)))
                peers = [pool.submit(server.wrap_socket, p, server_side=True) for _, p in pairs]
                clients = [pool.submit(ctx.wrap_socket, c, server_hostname=HOST) for c, _ in pairs]
                streams = [stack.enter_context(f.result()) for f in clients + peers]
                print("warm verified", len(streams) // 2, flush=True)
                for _ in range(args.ttl):
                    time.sleep(1)
                    for stream in streams[:N]:
                        stream.sendall(b"x")
                    for stream in streams[N:]:
                        assert stream.recv(1) == b"x"
                if args.late_close:
                    old.enter_context(stack.pop_all())
            time.sleep(0.5)
            check_sends(N + 1 if args.reverse else 0)
            with ExitStack() as stack:
                pairs = list(pool.map(lambda _: connect(listener, port), range(N)))
                for c, p in pairs:
                    stack.callback(c.close)
                    stack.callback(p.close)
                requests = [pool.submit(exchange, c, ctx, i) for i, (c, _) in enumerate(pairs)]
                if args.reverse:
                    replies = [pool.submit(echo, p, server) for _, p in pairs]
                else:
                    for _, p in pairs:
                        assert p.recv(1, socket.MSG_PEEK) == b"\x16"
                        abort(p)
                    replies = []
                    for _ in pairs:
                        peer = stack.enter_context(listener.accept()[0])
                        peer.settimeout(8)
                        replies.append(pool.submit(echo, peer, server))
                for f in requests:
                    f.result()
                assert sorted(f.result() for f in replies) == list(range(N))
                print("expired verified", N, flush=True)
            time.sleep(0.35)
            check_sends(N + int(args.reverse))
            if args.late_close:
                verify()
                check_sends(N + 1)
                for stream in streams[:N]:
                    stream.sendall(b"y")
                for stream in streams[N:]:
                    assert stream.recv(1) == b"y"
                old.close()
                print("old streams closed after first repeat", flush=True)
                time.sleep(0.5)
            # A cold direct would launch a reserve on this delayed response.
            verify(delay=1.8 if args.reverse else 0)
    finally:
        proc.terminate()
        proc.communicate(timeout=5)
    log = path.read_text(errors="replace")
    expected = N + 1 + int(args.late_close and not args.reverse)
    assert log.count("packet: reordered ClientHello MidSni") == expected, log
    assert "packet hook:" not in log and "incomplete send" not in log, log
    print("repeat verified, packet sends", expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("exe")
    parser.add_argument("--ttl", type=int, default=900)
    parser.add_argument("--late-close", action="store_true")
    parser.add_argument("--reverse", action="store_true")
    args = parser.parse_args()
    main(args.exe, exercise)
