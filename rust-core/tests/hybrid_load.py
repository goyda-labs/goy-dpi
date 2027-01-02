"""One SOCKS process, four TCP streams and four pipelined UDP associations."""
from concurrent.futures import ThreadPoolExecutor
import socket
import sys
import threading
import time

from throughput import proxy, receive


def run(exe, domain):
    start = threading.Barrier(8, timeout=15)

    def worker(index):
        udp = index >= 4
        family, host = socket.AF_INET, "127.0.0.1"
        if udp and domain:
            result = socket.getaddrinfo("localhost", 0, type=socket.SOCK_DGRAM)[0]
            family, host = result[0], result[4][0]
        with socket.socket(family, type=socket.SOCK_DGRAM if udp else socket.SOCK_STREAM) as server, \
                socket.create_connection(("127.0.0.1", port), timeout=5) as control:
            server.settimeout(5)
            server.bind((host, 0))
            if not udp:
                server.listen()
            dest = server.getsockname()[1].to_bytes(2, "big")
            kind = 1 if family == socket.AF_INET else 4
            addr = bytes([kind]) + socket.inet_pton(family, host) + dest
            control.sendall(bytes([5, 1, 0, 5, 3 if udp else 1, 0]) +
                            (bytes([1]) + bytes(6) if udp else addr))
            reply = receive(control, 12)
            assert reply[:6] == bytes([5, 0, 5, 0, 0, 1])
            if not udp:
                with server.accept()[0] as peer:
                    peer.settimeout(5)
                    block = bytes([65 + index]) * 16384
                    start.wait()
                    begin = time.perf_counter()
                    count = 0
                    while time.perf_counter() - begin < 4:
                        control.sendall(block)
                        assert receive(peer, len(block)) == block
                        count += len(block)
                    return count / (time.perf_counter() - begin) / 2**20
            with socket.socket(type=socket.SOCK_DGRAM) as client:
                client.settimeout(5)
                client.connect(("127.0.0.1", int.from_bytes(reply[-2:], "big")))
                header = bytes(3) + addr
                request = bytes([0, 0, 0, 3, 9]) + b"localhost" + dest if domain else header
                start.wait()
                begin = time.perf_counter()
                samples = []
                while time.perf_counter() - begin < 4:
                    pending = {}
                    for i in range(8):
                        data = (len(samples) + i).to_bytes(4, "big") + bytes([index]) * 508
                        pending[data] = time.perf_counter_ns()
                        client.send(request + data)
                    for _ in range(8):
                        data, sender = server.recvfrom(1024)
                        server.sendto(data, sender)
                    for _ in range(8):
                        packet = client.recv(1024)
                        assert packet.startswith(header)
                        samples.append((time.perf_counter_ns() - pending.pop(packet[len(header):])) / 1000)
                return samples

    with proxy(exe, "auto-hybrid") as port, ThreadPoolExecutor(8) as pool:
        results = list(pool.map(worker, range(8)))
    times = sorted(t for batch in results[4:] for t in batch)
    print(exe, "ATYP3" if domain else "ATYP1", "TCP MiB/s", round(sum(results[:4]), 1), "UDP echoes", len(times),
          "p50/p99 us", round(times[len(times)//2]), round(times[len(times)*99//100]), flush=True)


if __name__ == "__main__":
    for binary in sys.argv[1:]:
        run(binary, False)
        run(binary, True)
