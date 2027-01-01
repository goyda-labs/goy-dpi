"""Windows x64 loopback. A warm batch must not renew an expired decision."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import argparse
import socket
import ssl
import subprocess
import time
from threading import Barrier, Event
import tempfile
from pathlib import Path

from throughput import receive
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
        with ThreadPoolExecutor(3 * N) as pool, ExitStack() as old:
            def verify(seed=False, delay=0, expect_cold=False):
                client, peer = connect(listener, port)
                with client, peer:
                    request = pool.submit(exchange, client, ctx, 42)
                    if seed or expect_cold:
                        assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
                        if seed:
                            abort(peer)
                        # A silent, still-open direct socket only gets a second
                        # connection if the selector is back in a cold race.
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
                if args.mixed:
                    # SOCKS accepts and upstream accepts may be in different orders.
                    for i, client in enumerate(streams[:N]):
                        client.sendall(bytes([i]))
                    linked = {peer.recv(1)[0]: peer for peer in streams[N:]}
                    assert sorted(linked) == list(range(N))
                    streams[N:] = [linked[i] for i in range(N)]
                if args.late_close:
                    old.enter_context(stack.pop_all())
            time.sleep(0.5)
            check_sends(N + 1 if args.reverse else 0)
            with ExitStack() as stack:
                pairs = list(pool.map(lambda _: connect(listener, port), range(N)))
                for c, p in pairs:
                    stack.callback(c.close)
                    stack.callback(p.close)
                # Keep the raw sockets for requests that will be reset after both
                # paths have received the same ClientHello, before either replies.
                cancelled = {}
                for client, _ in pairs[:args.cancel]:
                    out = ssl.MemoryBIO()
                    tls = ctx.wrap_bio(ssl.MemoryBIO(), out, server_hostname=HOST)
                    try:
                        tls.do_handshake()
                    except ssl.SSLWantReadError:
                        pass
                    hello = out.read()
                    assert len(hello) >= 43 and hello[0] == 22
                    cancelled[hello[11:43]] = client
                    client.sendall(hello)
                assert len(cancelled) == args.cancel
                requests = [pool.submit(exchange, c, ctx, i)
                            for i, (c, _) in enumerate(pairs) if i >= args.cancel]
                release = Event()

                def delayed(peer, index):
                    if args.mixed and index >= N // 2:
                        assert release.wait(7)
                    if args.dual == "together":
                        return echo(peer, server)
                    delay = (0, 0.05, 0.12, 0.20, 0.02, 0.09, 0.18, 0.32)[index] if args.mixed else 0
                    return echo(peer, server, delay)

                paired = args.dual == "paired"
                batch = N if paired else N // 2
                if paired:
                    # Match each reserve to its original ClientHello, independent of accept order.
                    def hello_id(peer):
                        deadline = time.monotonic() + 3
                        head = peer.recv(43, socket.MSG_PEEK)
                        while head and len(head) < 43 and time.monotonic() < deadline:
                            time.sleep(0.001)
                            head = peer.recv(43, socket.MSG_PEEK)
                        assert len(head) == 43 and head[0] == 22
                        return head[11:43]

                    by_id = {hello_id(peer): peer for _, peer in pairs}
                    assert len(by_id) == N
                    gates = [Barrier(N), Barrier(N)]
                    aborted = set()

                    def compete(peer, group):
                        if group:
                            assert release.wait(7)
                        gates[group].wait(timeout=5)
                        try:
                            tls = server.wrap_socket(peer, server_side=True)
                        except (ConnectionError, ssl.SSLEOFError):
                            return None
                        with tls:
                            body = receive(tls, 8192)
                            tls.sendall(body)
                            return body[0]

                    replies = []
                    for i in range(N):
                        peer = stack.enter_context(listener.accept()[0])
                        peer.settimeout(8)
                        key = hello_id(peer)
                        original = by_id.pop(key)
                        if key in cancelled:
                            abort(cancelled.pop(key))
                            aborted.add(i)
                        for stream in (original, peer):
                            replies.append(pool.submit(compete, stream, i // (N // 2)))
                    assert not by_id and not cancelled
                elif args.dual:
                    # All eight cold requests must start before any server replies.
                    for _, peer in pairs:
                        assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
                    direct = [peer for _, peer in pairs[:N // 2]]
                    for _, peer in pairs[N // 2:]:
                        abort(peer)
                    reserve = []
                    for _ in direct:
                        peer = stack.enter_context(listener.accept()[0])
                        peer.settimeout(8)
                        assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
                        reserve.append(peer)
                    if args.dual == "together":
                        ordered = [p for pair in zip(direct, reserve) for p in pair]
                    elif args.dual == "direct":
                        ordered = direct + reserve
                    else:
                        ordered = reserve + direct
                    print("dual", args.dual, "4 direct + 4 reserve", flush=True)
                    replies = [pool.submit(delayed, p, i) for i, p in enumerate(ordered)]
                elif args.reverse:
                    replies = [pool.submit(delayed, p, i) for i, (_, p) in enumerate(pairs)]
                else:
                    for _, p in pairs:
                        assert p.recv(1, socket.MSG_PEEK) == b"\x16"
                        abort(p)
                    replies = []
                    for i in range(N):
                        peer = stack.enter_context(listener.accept()[0])
                        peer.settimeout(8)
                        replies.append(pool.submit(delayed, peer, i))
                if args.mixed:
                    try:
                        for f in replies[:batch]:
                            f.result(timeout=5)
                        assert all(not f.done() for f in replies[batch:])
                        for i in range(N // 2):
                            streams[i].close()
                            streams[N + i].close()
                        print("closed 4 old with 4 replies pending", flush=True)
                        time.sleep(0.1)
                    finally:
                        release.set()
                for f in requests:
                    f.result()
                results = [f.result() for f in replies]
                if paired:
                    for i, (a, b) in enumerate(zip(results[::2], results[1::2])):
                        assert int(a is not None) + int(b is not None) == int(i not in aborted), (i, a, b)
                    direct_wins = sum(x is not None for x in results[::2])
                    print("paired direct", direct_wins, "reserve", N - args.cancel - direct_wins, "cancelled", args.cancel, flush=True)
                assert sorted(x for x in results if x is not None) == list(range(args.cancel, N))
                print("expired verified", N - args.cancel, flush=True)
            time.sleep(0.35)
            expected = (N + 1 if args.reverse else 0) + (
                N if paired else N // 2 if args.dual else (0 if args.reverse else N)
            )
            use_packet = (direct_wins == 0 and args.cancel < N) if paired else not args.reverse and not args.dual
            check_sends(expected)
            if args.late_close:
                verify(expect_cold=args.cancel == N)
                if args.cancel == N:
                    print("cold reserve verified after full cancellation", flush=True)
                    use_packet = True
                expected += int(use_packet)
                check_sends(expected)
                remaining = N // 2 if args.mixed else 0
                for stream in streams[remaining:N]:
                    stream.sendall(b"y")
                for stream in streams[N + remaining:]:
                    assert stream.recv(1) == b"y"
                if args.abort_old:
                    victims = streams[remaining:N]
                    gate = Barrier(len(victims), timeout=4)

                    def reset_client(client):
                        gate.wait()
                        abort(client)

                    list(pool.map(reset_client, victims))
                    print("old client resets", len(victims), flush=True)
                old.close()
                print("old streams closed after first repeat", flush=True)
                time.sleep(0.5)
            # A cold direct would launch a reserve on this delayed response.
            verify(delay=0 if use_packet else 1.8)
            expected += int(use_packet)
    finally:
        proc.terminate()
        proc.communicate(timeout=5)
    log = path.read_text(errors="replace")
    assert log.count("packet: reordered ClientHello MidSni") == expected, log
    assert "packet hook:" not in log and "incomplete send" not in log, log
    print("repeat verified, packet sends", expected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("exe")
    parser.add_argument("--ttl", type=int, default=900)
    parser.add_argument("--late-close", action="store_true")
    parser.add_argument("--reverse", action="store_true")
    parser.add_argument("--mixed", action="store_true", help="stagger replies and close old streams in halves")
    parser.add_argument("--dual", choices=["direct", "reserve", "together", "paired"])
    parser.add_argument("--cancel", type=int, choices=range(N + 1), default=0)
    parser.add_argument("--abort-old", action="store_true", help="reset old clients together after verifying new choice")
    args = parser.parse_args()
    if args.abort_old:
        args.late_close = True
    if args.cancel and args.dual != "paired":
        parser.error("--cancel requires --dual paired")
    if args.dual:
        args.mixed = True
    if args.mixed:
        args.late_close = True
    main(args.exe, exercise)
