"""Windows x64 loopback: post-ServerHello cancellation vs success on one key."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import socket
import ssl
import subprocess
import tempfile
import time

from race_after_reply import first_flight
from race_shared import abort, connect, echo, exchange, main
from throughput import receive


def run(exe, listener, server, ctx, packet, cancel_first, ttl):
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        path = Path(tmp) / "trace"
        log = stack.enter_context(path.open("wb"))
        proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-packet-race"],
                                stdout=subprocess.PIPE, stderr=log, text=True)
        stack.callback(proc.wait, 5)
        stack.callback(proc.terminate)
        pool = stack.enter_context(ThreadPoolExecutor(4))
        address = proc.stdout.readline().strip()
        assert address, path.read_bytes()
        port = int(address.split(":")[-1])

        def pair():
            client, peer = connect(listener, port)
            stack.callback(client.close)
            stack.callback(peer.close)
            return client, peer

        def reserve(peer):
            abort(peer)
            other = stack.enter_context(listener.accept()[0])
            other.settimeout(8)
            return other

        def pending(client, peer, force=False):
            hello = first_flight(ctx)
            client.sendall(hello)
            assert receive(peer, len(hello)) == hello
            if force:
                peer = reserve(peer)
                assert receive(peer, len(hello)) == hello
            flight = first_flight(server, hello)
            end = 5 + int.from_bytes(flight[3:5], "big")
            assert flight[5] == 2 and end == 9 + int.from_bytes(flight[6:9], "big")
            peer.sendall(flight[:end])
            assert receive(client, end) == flight[:end]

            def cancel():
                abort(client)
                time.sleep(0.25)
                peer.close()
            return cancel

        def finish(peer, request, delay=0):
            assert echo(peer, server, delay) == 42
            request.result(timeout=8)
            time.sleep(0.3)

        def sends():
            trace = path.read_bytes()
            assert b"packet hook:" not in trace and b"incomplete send" not in trace, trace
            return trace.count(b"packet: reordered ClientHello MidSni")

        # Both sessions have selected the same cold key before either can finish.
        bad = pair()
        client, peer = pair()
        cancel = pending(*bad, force=not packet)
        request = pool.submit(exchange, client, ctx, 42)
        assert peer.recv(1, socket.MSG_PEEK) == bytes([22])
        if packet:
            peer = reserve(peer)
        if cancel_first:
            cancel()
        finish(peer, request)
        learned = time.monotonic()
        if not cancel_first:
            cancel()
        assert sends() == 1
        if ttl:
            # Close late enough to distinguish renewal from the original deadline.
            time.sleep(max(0, learned + ttl / 2 - time.monotonic()))
            wc, wp = pair()
            if args.renew:
                warm_request = pool.submit(exchange, wc, ctx, 42)
                assert wp.recv(1, socket.MSG_PEEK) == bytes([22])
                finish(wp, warm_request)
            else:
                pending(wc, wp)()
            assert sends() == 1 + packet
            time.sleep(max(0, learned + ttl + 0.5 - time.monotonic()))
        client, peer = pair()
        request = pool.submit(exchange, client, ctx, 42)
        if ttl and not args.renew:
            assert peer.recv(1, socket.MSG_PEEK) == bytes([22])
            try:
                backup = stack.enter_context(listener.accept()[0])
            except socket.timeout:
                print("unexpected warm cache", packet, sends(), flush=True)
                return False
            backup.settimeout(8)
            finish(backup, request)
        else:
            finish(peer, request, 0 if packet else 1.8)
        count = sends()
        print("success", "packet" if packet else "direct", "cancel_first", cancel_first,
              "expiry", ttl, "sends", count, flush=True)
        expected = 1 + int(packet)
        if ttl:
            expected += int(packet) if args.renew else 1
        return count == expected


def exercise(exe, listener, server, ctx):
    server.minimum_version = ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    results = [run(exe, listener, server, ctx, packet, first, args.ttl)
               for packet in (False, True) for first in ((True,) if args.ttl else (True, False))]
    assert all(results), results


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("exe")
    parser.add_argument("--ttl", type=int, default=0, help="also check expiry, match build TTL")
    parser.add_argument("--renew", action="store_true", help="complete warm TLS as positive control")
    args = parser.parse_args()
    if args.renew and not args.ttl:
        parser.error("--renew requires --ttl")
    main(args.exe, exercise)
