"""Hold a successful TLS tunnel across a retry, then time the next selection."""
import ssl
import sys
import time

from chain_multi import check_cut
from chain_slow import run
from race_shared import echo, exchange, main
from throughput import receive
from torst_tls import peek_exact


def overlap(pair, pool, ctx, server, cached, path, replaced):
    def begin():
        client, peer = pair()
        start = time.monotonic()
        job = pool.submit(exchange, client, ctx, 42)
        if cached:
            check_cut(peer, 8)
        else:
            head = peek_exact(peer, 5)
            assert b"localhost" in peek_exact(peer, 5 + int.from_bytes(head[3:], "big"))
        return peer, job, start

    def silent(request):
        peer, job, start = request
        try:
            job.result(timeout=13)
        except (ConnectionError, ssl.SSLError):
            pass
        else:
            raise AssertionError("silent endpoint completed TLS")
        peer.close()
        time.sleep(0.2)
        return time.monotonic() - start - 0.2

    peer, held, _ = begin()
    with server.wrap_socket(peer, server_side=True) as tls:
        body = receive(tls, 8192)
        assert 3.8 < silent(begin()) < 6
        retry = begin()
        if replaced:
            assert echo(retry[0], server) == 42
            retry[1].result(timeout=6)
            time.sleep(0.3)
            assert 3.8 < silent(begin()) < 6
        assert not held.done()
        tls.sendall(body)
        held.result(timeout=5)
    time.sleep(0.3)
    if not replaced:
        assert 8.7 < silent(retry) < 11
    elapsed = silent(begin())
    print("cached" if cached else "direct", "replaced", replaced, "probe", round(elapsed, 3), flush=True)
    assert path.read_bytes().count(b"packet: reordered ClientHello FirstByte") == int(cached)
    return 8.7 < elapsed < 11 if replaced else 3.8 < elapsed < 6


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    results = []
    for cached in (False, True):
        for replaced in (True, False):
            def check(*args):
                return overlap(*args, replaced)
            results.append(run(exe, listener, server, ctx, cached, check, numeric=True))
    assert all(results), results


if __name__ == "__main__":
    main(sys.argv[1], exercise)
