"""Cancel real TLS after receiving the first server record, then probe the cache."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time

from race_shared import HOST, abort, connect, echo, exchange, main
from throughput import receive


def first_flight(ctx, data=None):
    incoming, outgoing = ssl.MemoryBIO(), ssl.MemoryBIO()
    tls = ctx.wrap_bio(incoming, outgoing, server_side=data is not None,
                       server_hostname=HOST if data is None else None)
    if data is not None:
        incoming.write(data)
    try:
        tls.do_handshake()
    except ssl.SSLWantReadError:
        return outgoing.read()
    raise AssertionError("handshake completed before cancellation")


def scenario(exe, listener, server, ctx, packet, phase):
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        path = Path(tmp) / "driver.log"
        log = stack.enter_context(path.open("wb"))
        proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-packet-race"],
                                stdout=subprocess.PIPE, stderr=log, text=True)
        try:
            address = proc.stdout.readline().strip()
            assert address, path.read_bytes()
            port = int(address.split(":")[-1])
            client, peer = connect(listener, port)
            stack.callback(client.close)
            stack.callback(peer.close)
            hello = first_flight(ctx)
            client.sendall(hello)
            assert receive(peer, len(hello)) == hello
            if packet:
                abort(peer)
                peer = stack.enter_context(listener.accept()[0])
                peer.settimeout(8)
                assert receive(peer, len(hello)) == hello
            flight = first_flight(server, hello)
            assert flight[0] == 22 and flight[5] == 2
            end = 5 + int.from_bytes(flight[3:5], "big")
            assert 9 + int.from_bytes(flight[6:9], "big") == end <= len(flight)
            reply = flight[:6 if phase == "prefix" else end]
            peer.sendall(reply)
            assert receive(client, len(reply)) == reply
            if phase == "ccs":
                ccs = bytes([20, 3, 3, 0, 1, 1])
                client.sendall(ccs)
                assert receive(peer, len(ccs)) == ccs
            abort(client)
            time.sleep(0.35)
            peer.close()
            time.sleep(0.15)
            # A cold selector opens a second connection if direct stays silent.
            with ThreadPoolExecutor(1) as pool:
                client, direct = connect(listener, port)
                with client, direct:
                    request = pool.submit(exchange, client, ctx, 42)
                    assert direct.recv(1, socket.MSG_PEEK) == bytes([22])
                    listener.settimeout(3.5)
                    try:
                        backup = listener.accept()[0]
                    except socket.timeout:
                        backup = None
                    finally:
                        listener.settimeout(6)
                    with backup or direct as winner:
                        winner.settimeout(8)
                        assert echo(winner, server) == 42
                    request.result()
            time.sleep(0.2)
        finally:
            proc.terminate()
            proc.communicate(timeout=5)
        trace = path.read_bytes()
        sends = trace.count(b"packet: reordered ClientHello MidSni")
        assert b"packet hook:" not in trace and b"incomplete send" not in trace, trace
        print("reserve" if packet else "direct", phase, "received", len(reply),
              "cold", backup is not None, "sends", sends, flush=True)
        return backup is not None and sends == int(packet) + 1


def exercise(exe, listener, server, ctx):
    server.minimum_version = ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    results = [scenario(exe, listener, server, ctx, packet, phase)
               for packet in (False, True) for phase in ("prefix", "hello", "ccs")]
    assert all(results), results


if __name__ == "__main__":
    main(sys.argv[1], exercise)
