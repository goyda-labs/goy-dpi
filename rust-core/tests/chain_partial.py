"""Partial TLS alerts and client cancellation must preserve a composite stage."""
import ssl
import sys
import threading
import time

from chain_multi import check_records
from chain_slow import run
from race_after_reply import first_flight
from race_shared import abort, echo, exchange, main
from throughput import receive


def check(pair, pool, ctx, server, cached, path):
    hello = first_flight(ctx)
    alert = bytes([21, 3, 3, 0, 2, 2, 40])
    for reset in ("FIN", "RST", "peer-first"):
        gate = threading.Barrier(6, timeout=5)

        def cancel(client):
            gate.wait()
            if reset != "FIN":
                abort(client)
            else:
                client.close()

        clients = []
        for n in range(1, 7):
            client, peer = pair()
            client.sendall(hello)
            check_records(peer, [1, 3, 8])
            receive(peer, len(hello) + 15)
            peer.sendall(alert[:n])
            assert receive(client, n) == alert[:n]
            clients.append((client, peer))
        if reset == "peer-first":
            for _, peer in clients:
                abort(peer)
            time.sleep(0.1)
        jobs = [pool.submit(cancel, c) for c, _ in clients]
        for job in jobs:
            job.result(timeout=6)
        for _, peer in clients:
            peer.close()
        time.sleep(0.35)
        client, peer = pair()
        job = pool.submit(exchange, client, ctx, 42)
        check_records(peer, [1, 3, 8])
        assert echo(peer, server) == 42
        job.result(timeout=5)
        time.sleep(0.25)
        assert path.read_bytes().count(b"packet: reordered ClientHello FirstByte") == 1
        print("PASS partial alerts 1..6", reset, flush=True)


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    run(exe, listener, server, ctx, True, check, numeric=True, composite=True)


if __name__ == "__main__":
    main(sys.argv[1], exercise)
