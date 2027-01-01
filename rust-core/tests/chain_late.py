"""Late cached TLS successes must not overwrite a newer record choice."""
import ssl
import sys
import threading
import time

from chain_multi import check_cut
from chain_slow import run
from race_after_reply import first_flight
from race_shared import abort, echo, exchange, main
from throughput import receive


def overlap(pair, pool, ctx, server, cached, path, reset):
    old = [pair() for _ in range(4)]
    jobs = [pool.submit(exchange, c, ctx, 42) for c, _ in old]
    for _, peer in old:
        check_cut(peer, 8)

    # A fatal alert moves cached 8+s to mid-sni, then to 1+s.
    hello = first_flight(ctx)
    alert = bytes([21, 3, 3, 0, 2, 2, 40])
    for extra in (5, 0):
        client, peer = pair()
        client.sendall(hello)
        if extra:
            check_cut(peer, 8)
        receive(peer, len(hello) + extra)
        peer.sendall(alert)
        assert receive(client, len(alert)) == alert
        if reset:
            abort(peer)
            time.sleep(0.1)
        else:
            peer.close()
            assert not client.recv(1)
        client.close()
        time.sleep(0.25)

    def verify():
        client, peer = pair()
        job = pool.submit(exchange, client, ctx, 42)
        check_cut(peer, 1)
        assert echo(peer, server) == 42
        job.result(timeout=5)
        time.sleep(0.25)

    verify()
    gate = threading.Barrier(len(old), timeout=3)

    def late(peer):
        gate.wait()
        assert echo(peer, server) == 42

    jobs.extend(pool.submit(late, peer) for _, peer in old)
    for job in jobs:
        job.result(timeout=5)
    time.sleep(0.3)
    verify()
    assert path.read_bytes().count(b"packet: reordered ClientHello FirstByte") == 1
    print("PASS cached 8 -> 1 retained after four delayed 8 replies", "RST" if reset else "FIN")


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    for reset in (False, True):
        def check(*args):
            overlap(*args, reset)
        run(exe, listener, server, ctx, True, check, numeric=True)


if __name__ == "__main__":
    main(sys.argv[1], exercise)
