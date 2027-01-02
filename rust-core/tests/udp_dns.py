"""Loopback UDP ASSOCIATE with repeated SOCKS domain headers and a port change."""
from contextlib import ExitStack
import select
import socket
import statistics
import sys
import time
from throughput import proxy, receive


def exercise(exe, mode):
    with ExitStack() as stack:
        def listeners():
            v4 = stack.enter_context(socket.socket(type=socket.SOCK_DGRAM))
            v4.bind(("127.0.0.1", 0))
            v6 = stack.enter_context(socket.socket(socket.AF_INET6, socket.SOCK_DGRAM))
            v6.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
            v6.bind(("::1", v4.getsockname()[1]))
            return v4, v6

        first, second = listeners(), listeners()
        port = stack.enter_context(proxy(exe, mode))
        tcp = stack.enter_context(socket.create_connection(("127.0.0.1", port), timeout=5))
        tcp.sendall(bytes([5,1,0,5,3,0,1])+bytes(6))
        reply = receive(tcp, 12)
        assert reply[:10] == bytes([5,0,5,0,0,1,127,0,0,1])
        client = stack.enter_context(socket.socket(type=socket.SOCK_DGRAM))
        client.connect(("127.0.0.1", int.from_bytes(reply[-2:], "big")))
        client.settimeout(4)

        def exchange(pair, i):
            dest = pair[0].getsockname()[1].to_bytes(2, "big")
            header = bytes([0,0,0,3,9])+b"localhost"+dest
            raw = i.to_bytes(4, "big")+bytes(1196)
            start = time.perf_counter_ns()
            client.send(header+raw)
            ready = select.select(first+second, [], [], 4)[0]
            assert len(ready) == 1 and ready[0] in pair
            peer = ready[0]
            data, addr = peer.recvfrom(2048)
            assert data == raw
            peer.sendto(data, addr)
            ip = socket.inet_pton(peer.family, peer.getsockname()[0])
            assert client.recv(2048) == bytes([0,0,0,1 if len(ip)==4 else 4])+ip+dest+raw
            return (time.perf_counter_ns()-start)/1000

        exchange(first, 0)
        times = [exchange(first, i) for i in range(1, 257)]
        exchange(second, 257)
        exchange(first, 258)
        time.sleep(1.1)
        exchange(first, 259)
        print(mode, "PASS port changes and post-expiry echo, median_us", round(statistics.median(times), 2))


if __name__ == "__main__":
    for plan in ("auto-quic", "auto-dns", "auto-hybrid", "auto-dns", "auto-quic"):
        exercise(sys.argv[1], plan)
