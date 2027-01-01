"""One loopback destination and SNI. Detect a spurious retry by timing a silent probe."""
import ssl
import sys
import time
from threading import Event

from chain_multi import check_cut
from chain_slow import run
from race_shared import N, exchange, main
from throughput import receive
from torst_tls import peek_exact


def batch(pair, pool, ctx, server, cached, late):
    def check(peer):
        if cached:
            check_cut(peer, 8)
        else:
            head = peek_exact(peer, 5)
            assert b"localhost" in peek_exact(peer, 5 + int.from_bytes(head[3:], "big"))

    def silent(job):
        try:
            job.result(timeout=13)
        except (ConnectionError, ssl.SSLError):
            return
        raise AssertionError("silent endpoint completed TLS")

    def reply(peer, index):
        with server.wrap_socket(peer, server_side=True) as tls:
            body = receive(tls, 8192)
            assert body == bytes([index]) * 8192
            if late:
                assert release.wait(8)
            tls.sendall(body)

    release = Event()
    pairs = [pair() for _ in range(N)]
    start = time.monotonic()
    jobs = [pool.submit(exchange, c, ctx, i) for i, (c, _) in enumerate(pairs)]
    for _, peer in pairs:
        check(peer)
    replies = [pool.submit(reply, peer, i) for i, (_, peer) in enumerate(pairs) if i % 2]
    try:
        if not late:
            for job in jobs[1::2]:
                job.result(timeout=3)
            assert not any(job.done() for job in jobs[::2])
        for job in jobs[::2]:
            silent(job)
        assert 3.8 < time.monotonic() - start < 6
        if late:
            assert not any(job.done() for job in jobs[1::2])
    finally:
        release.set()
    for job in replies + jobs[1::2]:
        job.result(timeout=5)
    time.sleep(0.35)
    client, peer = pair()
    start = time.monotonic()
    job = pool.submit(exchange, client, ctx, 42)
    check(peer)
    silent(job)
    elapsed = time.monotonic() - start
    print("cached" if cached else "direct", "late" if late else "early",
          "success", len(replies), "silent", N // 2, "probe", round(elapsed, 3), flush=True)
    return 3.8 < elapsed < 6


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    results = []
    for cached in (False, True):
        for late in (False, True):
            def mixed(pair, pool, ctx, server, cached, path):
                ok = batch(pair, pool, ctx, server, cached, late)
                assert path.read_bytes().count(b"packet: reordered ClientHello FirstByte") == int(cached)
                return ok
            results.append(run(exe, listener, server, ctx, cached, mixed))
    assert all(results), results


if __name__ == "__main__":
    main(sys.argv[1], exercise)
