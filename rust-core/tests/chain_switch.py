"""Late direct TLS replies and concurrent cancellations after a chain switch."""
import ssl
import sys
import threading
import time

from chain_multi import check_cut
from chain_slow import run
from race_after_reply import first_flight
from race_shared import abort, echo, exchange, main
from throughput import receive
from torst_tls import peek_exact


def overlap(pair, pool, ctx, server, select_record, path):
    old = [pair() for _ in range(8)]
    hello = first_flight(ctx)
    start = time.monotonic()
    jobs = [pool.submit(exchange, c, ctx, 42) for c, _ in old[:4]]
    for _, peer in old[:4]:
        head = peek_exact(peer, 5)
        assert b"localhost" in peek_exact(peer, 5 + int.from_bytes(head[3:], "big"))
    for client, peer in old[4:]:
        client.sendall(hello)
        assert receive(peer, len(hello)) == hello

    select_record()

    def probe():
        client, peer = pair()
        job = pool.submit(exchange, client, ctx, 42)
        check_cut(peer, 8)
        return peer, job

    peer, check = probe()
    assert echo(peer, server) == 42
    check.result(timeout=5)
    gate = threading.Barrier(8, timeout=4)

    def release(i, client, peer):
        gate.wait()
        if i < 4:
            assert echo(peer, server) == 42
        else:
            abort(client)

    time.sleep(max(0, start + 2.8 - time.monotonic()))
    assert time.monotonic() - start < 3.8
    jobs.extend(pool.submit(release, i, *s) for i, s in enumerate(old))
    for job in jobs:
        job.result(timeout=5)
    time.sleep(0.35)
    start = time.monotonic()
    peer, check = probe()
    try:
        check.result(timeout=12)
    except (ConnectionError, ssl.SSLError):
        elapsed = time.monotonic() - start
    else:
        raise AssertionError("silent endpoint completed TLS")
    print("cached 8 after 4 late replies and 4 cancellations", elapsed, flush=True)
    assert path.read_bytes().count(b"packet: reordered ClientHello FirstByte") == 1
    assert 3.8 < elapsed < 4.9


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    run(exe, listener, server, ctx, False, overlap, numeric=True, switch=True)


if __name__ == "__main__":
    main(sys.argv[1], exercise)
