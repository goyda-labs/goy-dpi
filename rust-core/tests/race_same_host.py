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
from queue import Queue
from threading import Barrier, Event

from race_after_reply import first_flight
from race_shared import abort, connect, echo, exchange, main
from throughput import receive


def sni_middle(data):
    name = b"localhost"
    assert data.count(name) == 1
    return data.index(name) + len(name) // 2


def fragment(hello, count):
    assert hello[0] == 22 and len(hello) == 5 + int.from_bytes(hello[3:5], "big")
    payload = hello[5:]
    # Include a split inside the four-byte handshake header in the 4-record case.
    cuts = {2: [48], 3: [8, 48], 4: [2, 8, 48]}[count]
    if args.sni_break == "tls":
        cuts = [sni_middle(payload)]
    return b"".join(hello[:3] + (b - a).to_bytes(2, "big") + payload[a:b]
                    for a, b in zip([0] + cuts, cuts + [len(payload)]))


def fragmented_exchange(client, ctx, index, barrier=None):
    incoming, outgoing = ssl.MemoryBIO(), ssl.MemoryBIO()
    tls = ctx.wrap_bio(incoming, outgoing, server_hostname="localhost")
    first = True

    def drive(operation):
        nonlocal first
        while True:
            try:
                value = operation()
            except ssl.SSLWantReadError:
                data = outgoing.read()
                if first and barrier:
                    prefix, resume = barrier
                    cut = sni_middle(data)
                    client.sendall(data[:cut])
                    prefix.put(data[:cut])
                    assert resume.wait(6)
                    client.sendall(data[cut:])
                else:
                    client.sendall(fragment(data, args.records) if first else data)
                first = False
                reply = client.recv(16384)
                assert reply
                incoming.write(reply)
            else:
                client.sendall(outgoing.read())
                return value

    drive(tls.do_handshake)
    body = bytes([index]) * 8192
    assert drive(lambda: tls.write(body)) == len(body)
    echoed = bytearray()
    while len(echoed) < len(body):
        block = drive(lambda: tls.read(8192))
        assert block
        echoed.extend(block)
    assert echoed == body
    client.close()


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

        def pending(client, peer, force=False, records=1, split_tcp=False):
            hello = first_flight(ctx)
            if records > 1:
                hello = fragment(hello, records)
            if split_tcp:
                # The receiver must see the prefix before the suffix even exists on TCP.
                cut = sni_middle(hello)
                client.sendall(hello[:cut])
                assert receive(peer, cut) == hello[:cut]
                client.sendall(hello[cut:])
                assert receive(peer, len(hello) - cut) == hello[cut:]
            else:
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
        seed_start = time.monotonic()
        finish(peer, request)
        learned = time.monotonic()
        if not cancel_first:
            cancel()
        assert sends() == 1
        if ttl:
            # Close late enough to distinguish renewal from the original deadline.
            overlap_at = learned + ttl / (3 if args.cancel == "both" else 2)
            time.sleep(max(0, overlap_at - time.monotonic()))
            if args.mixed:
                # Keep the full-SNI session open until the split session starts.
                connect_start = time.monotonic()
                full, fp = pair()
                connect_cost = time.monotonic() - connect_start
                if args.cancel in ("full", "both"):
                    stop_full = pending(full, fp)
                else:
                    normal = pool.submit(exchange, full, ctx, 42)
                    assert fp.recv(1, socket.MSG_PEEK) == bytes([22])
                until = time.monotonic() + 1
                while sends() == 1 and time.monotonic() < until:
                    time.sleep(0.005)
                assert sends() == 2
            wc, wp = pair()
            if args.renew:
                if args.cancel in ("split", "both"):
                    stop_split = pending(wc, wp, split_tcp=True)
                elif args.sni_break == "tcp":
                    prefix, resume = Queue(), Event()
                    warm_request = pool.submit(fragmented_exchange, wc, ctx, 42, (prefix, resume))
                    try:
                        expected_prefix = prefix.get(timeout=5)
                        deadline = time.monotonic() + 4
                        while True:
                            seen = wp.recv(len(expected_prefix) + 1, socket.MSG_PEEK)
                            if len(seen) >= len(expected_prefix):
                                break
                            assert seen and time.monotonic() < deadline
                            time.sleep(0.001)
                        assert seen == expected_prefix
                    finally:
                        resume.set()
                else:
                    warm_request = pool.submit(fragmented_exchange if args.records > 1 else exchange, wc, ctx, 42)
                    assert wp.recv(1, socket.MSG_PEEK) == bytes([22])
                if args.mixed:
                    # Independent processes keep the early probe from renewing the late one.
                    early = args.cancel == "both" and cancel_first
                    if args.cancel == "both":
                        gate = Barrier(2, timeout=3)

                        def simultaneous(stop):
                            gate.wait()
                            stop()

                        jobs = [pool.submit(simultaneous, stop) for stop in (stop_full, stop_split)]
                        for job in jobs:
                            job.result(timeout=5)
                    else:
                        if args.cancel != "split":
                            assert wp.recv(1, socket.MSG_PEEK) == bytes([22])
                        for is_full in (cancel_first, not cancel_first):
                            if is_full:
                                if args.cancel == "full":
                                    stop_full()
                                else:
                                    finish(fp, normal)
                            elif args.cancel == "split":
                                stop_split()
                            else:
                                finish(wp, warm_request)
                    assert sends() == 2
                    # Selection follows upstream connect. Budget for localhost IPv6 fallback.
                    deadline = seed_start + ttl - 0.8 - connect_cost if early else learned + ttl + 0.5
                    time.sleep(max(0, deadline - time.monotonic()))
                    probe, target = pair()
                    ready = time.monotonic()
                    if early:
                        assert ready < seed_start + ttl, "probe missed original TTL"
                    if args.cancel == "both":
                        print("probe ready after seed", round(ready - learned, 3), flush=True)
                    request = pool.submit(exchange, probe, ctx, 42)
                    if args.cancel in ("full", "both") and not early:
                        # No successful reorder. Require a new cold race.
                        assert target.recv(1, socket.MSG_PEEK) == bytes([22])
                        target = stack.enter_context(listener.accept()[0])
                        target.settimeout(8)
                    finish(target, request)
                    label = ("before" if early else "after") if args.cancel == "both" else f"full_first={cancel_first}"
                    print("mixed cancel", args.cancel, label, "sends", sends(), flush=True)
                    return sends() == 3
                finish(wp, warm_request)
            else:
                pending(wc, wp, records=args.records, split_tcp=args.sni_break == "tcp")()
            # A partial SNI in the first TCP segment must be passed through.
            assert sends() == 1 + int(packet and args.sni_break != "tcp")
            print("warm", "packet" if packet else "direct", "verified, sends", sends(), flush=True)
            if not args.before_expiry:
                time.sleep(max(0, learned + ttl + 0.5 - time.monotonic()))
        client, peer = pair()
        request = pool.submit(exchange, client, ctx, 42)
        no_receipt = packet and args.sni_break == "tcp"
        if ttl and not args.before_expiry and (not args.renew or no_receipt):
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
              "expiry", ttl, "sni_break", args.sni_break, "renew", args.renew, "sends", count, flush=True)
        expected = 1 + int(packet and args.sni_break != "tcp")
        if ttl:
            expected += int(packet) if args.renew or args.before_expiry else 1
        return count == expected


def exercise(exe, listener, server, ctx):
    server.minimum_version = ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    if args.mixed:
        for first in (True, False):
            assert run(exe, listener, server, ctx, True, first, args.ttl)
        return
    results = [run(exe, listener, server, ctx, packet, first, args.ttl)
               for packet in (False, True) for first in ((True,) if args.ttl else (True, False))]
    assert all(results), results


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("exe")
    parser.add_argument("--ttl", type=int, default=0, help="also check expiry, match build TTL")
    parser.add_argument("--renew", action="store_true", help="complete warm TLS as positive control")
    parser.add_argument("--records", type=int, choices=range(1, 5), default=1)
    parser.add_argument("--sni-break", choices=("tls", "tcp"))
    parser.add_argument("--before-expiry", action="store_true")
    parser.add_argument("--mixed", action="store_true", help="overlap full and split SNI on a warm key")
    parser.add_argument("--cancel", choices=("full", "split", "both"), help="cancel after ServerHello in --mixed")
    args = parser.parse_args()
    if args.cancel and not args.mixed:
        parser.error("--cancel requires --mixed")
    if args.mixed:
        if args.ttl < 10 or args.before_expiry or args.sni_break or args.records != 1:
            parser.error("--mixed requires --ttl >= 10 and no fragmentation options")
        args.sni_break, args.renew = "tcp", True
    if args.before_expiry and not args.ttl:
        parser.error("--before-expiry requires --ttl")
    if args.sni_break:
        if not args.ttl or args.records != 1:
            parser.error("--sni-break requires --ttl and replaces --records")
        if args.sni_break == "tls":
            args.records = 2

    if args.records > 1 and not args.ttl:
        parser.error("--records requires --ttl")
    if args.renew and not args.ttl:
        parser.error("--renew requires --ttl")
    main(args.exe, exercise)
