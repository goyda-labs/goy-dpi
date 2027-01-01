"""Loopback HTTP race. Set --ttl to the TTL of the binary under test."""
import argparse
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

from http_auto import REQUEST, LOWER
from race_shared import abort
from throughput import receive, proxy


def exercise(exe, ttl):
    with socket.socket() as listener, proxy(exe, "auto") as port:
        listener.bind(("127.0.0.1", 80))
        listener.listen()
        listener.settimeout(4)

        def open_pair(expected):
            client = socket.create_connection(("127.0.0.1", port), timeout=ttl+8)
            client.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1, 0, 80]))
            assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
            peer = listener.accept()[0]
            peer.settimeout(4)
            client.sendall(REQUEST)
            actual = receive(peer, len(REQUEST))
            assert actual == expected, actual
            return client, peer

        def finish(pair, ok, gate=None):
            client, peer = pair
            with client, peer:
                if gate:
                    gate.wait()
                if ok:
                    reply = b"HTTP/1.1 204 No Content\r\n\r\n"
                    peer.sendall(reply)
                    assert receive(client, len(reply)) == reply
                else:
                    abort(peer)
                    try:
                        assert not client.recv(1)
                    except ConnectionResetError:
                        pass

        def mixed(pairs):
            gate = Barrier(len(pairs), timeout=4)
            with ThreadPoolExecutor(len(pairs)) as pool:
                jobs = [pool.submit(finish, p, i % 2, gate) for i, p in enumerate(pairs)]
                for job in jobs:
                    job.result()
            time.sleep(0.2)

        finish(open_pair(REQUEST), False)
        start = time.monotonic()
        time.sleep(0.15)
        stale = [open_pair(LOWER) for _ in range(8)]
        mixed([open_pair(LOWER) for _ in range(8)])
        finish(open_pair(LOWER), True)
        print("PASS mixed current generation", flush=True)
        time.sleep(max(0, start + ttl + 0.3 - time.monotonic()))
        finish(open_pair(REQUEST), False)
        time.sleep(0.2)
        finish(open_pair(LOWER), True)
        mixed(stale)
        finish(open_pair(LOWER), True)
        print("PASS expired mixed generation, replacement retained", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("exe")
    parser.add_argument("--ttl", type=float, default=900)
    args = parser.parse_args()
    exercise(args.exe, args.ttl)
