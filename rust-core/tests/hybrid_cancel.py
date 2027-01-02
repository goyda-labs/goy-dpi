"""Asymmetric loopback traffic, sparse reverse probes and SOCKS control teardown."""
import socket
import struct
import sys
import threading
import time
from udp_relay import session


def run(exe, down, reset):
    with session(exe, "auto-hybrid") as (relay, proc, control), \
            socket.socket(type=socket.SOCK_DGRAM) as client, \
            socket.socket(type=socket.SOCK_DGRAM) as peer:
        peer.bind(("127.0.0.1", 0))
        peer.settimeout(3)
        client.settimeout(3)
        client.connect(relay)
        header = bytes([0, 0, 0, 1, 127, 0, 0, 1]) + peer.getsockname()[1].to_bytes(2, "big")
        client.send(header + b"start")
        data, source = peer.recvfrom(1024)
        assert data == b"start"
        send_up = lambda data: client.send(header + data)
        send_down = lambda data: peer.sendto(data, source)
        bulk, probe = (send_down, send_up) if down else (send_up, send_down)
        sink, reverse = (client, peer) if down else (peer, client)
        stop = threading.Event()
        errors = []

        def flood():
            try:
                while not stop.is_set():
                    bulk(b"x" * 512)
            except OSError as exc:
                if not stop.is_set() and not closing.is_set():
                    errors.append(exc)

        closing = threading.Event()
        thread = threading.Thread(target=flood)
        thread.start()
        delays = []
        try:
            for i in range(64):
                for _ in range(32):
                    assert sink.recv(1024) == (header if down else b"") + b"x" * 512
                token = i.to_bytes(2, "big")
                begin = time.perf_counter_ns()
                probe(token)
                assert reverse.recv(1024) == (b"" if down else header) + token
                delays.append((time.perf_counter_ns() - begin) / 1000)
            if reset:
                fmt = "HH" if sys.platform == "win32" else "ii"
                control.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack(fmt, 1, 0))
            closing.set()
            start = time.perf_counter()
            control.close()
            with socket.socket(type=socket.SOCK_DGRAM) as check:
                while True:
                    try:
                        check.bind(relay)
                        break
                    except OSError:
                        if time.perf_counter() - start > 2:
                            raise
                        time.sleep(.001)
                elapsed = time.perf_counter() - start
        finally:
            stop.set()
            thread.join(4)
        assert not errors and not thread.is_alive() and proc.poll() is None
        print("down" if down else "up", "RST" if reset else "FIN",
              "64 probes p50/max us", round(sorted(delays)[32]), round(max(delays)),
              "rebind ms", round(elapsed * 1000, 3), flush=True)


if __name__ == "__main__":
    for direction in (False, True):
        for abort in (False, True):
            run(sys.argv[1], direction, abort)
