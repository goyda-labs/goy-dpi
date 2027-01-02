"""Check resolver calls independently of opaque delayed UDP replies (udp-profile)."""
import socket
import sys
import threading
import time
from udp_relay import session


def run(exe, plan, case):
    family = socket.getaddrinfo("localhost", 0, type=socket.SOCK_DGRAM)[0][0]
    host = "::1" if family == socket.AF_INET6 else "127.0.0.1"
    with session(exe, plan) as (relay, proc, control), \
            socket.socket(type=socket.SOCK_DGRAM) as client, \
            socket.socket(family, socket.SOCK_DGRAM) as server, \
            socket.socket(family, socket.SOCK_DGRAM) as other, \
            socket.socket(socket.AF_INET if family == socket.AF_INET6 else socket.AF_INET6,
                          socket.SOCK_DGRAM) as alternate:
        client.connect(relay)
        client.settimeout(4)
        for peer in (server, other):
            peer.bind((host, 0))
            peer.settimeout(4)
        alt_host = "127.0.0.1" if host == "::1" else "::1"
        alternate.bind((alt_host, server.getsockname()[1]))
        alternate.settimeout(4)
        seq = 0

        def send(name, peer=server):
            nonlocal seq
            seq += 1
            port = peer.getsockname()[1].to_bytes(2, "big")
            payload = bytes([seq])
            client.send(bytes([0, 0, 0, 3, len(name)]) + name + port + payload)
            data, source = peer.recvfrom(1024)
            assert data == payload

            def answer():
                peer.sendto(data, source)
                kind = 1 if peer.family == socket.AF_INET else 4
                addr = socket.inet_pton(peer.family, peer.getsockname()[0])
                assert client.recv(1024) == bytes([0, 0, 0, kind]) + addr + port + data
            return answer

        a, b = b"localhost", b"LOCALHOST."
        old = send(a)
        if case == "alternating":
            old()
            for name in (b, a, b, a, b):
                send(name)()
        else:
            time.sleep(1.12 if case == "expired" else 0.85)
            name = b if case == "alias" else a
            peer = other if case == "port" else server
            if case == "address":
                name, peer = alt_host.encode(), alternate
            pending = send(name, peer)
            old()
            send(name, peer)()
            pending()
        control.close()
        timer = threading.Timer(5, proc.terminate)
        timer.start()
        try:
            row = dict(item.split("=") for item in proc.stderr.readline().split()[1:])
        finally:
            timer.cancel()
        counts = int(row["dns_queries"]), int(row["dns_hits"])
        print(plan, case, counts, flush=True)
        return counts == ((4, 2) if case == "alternating" else (3, 0))


if __name__ == "__main__":
    assert all([run(sys.argv[1], plan, case) for plan in sys.argv[2:] or ["auto-dns"]
                for case in ("alias", "expired", "port", "address", "alternating")])
