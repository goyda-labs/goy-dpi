"""Loopback HTTP/1.1. Verify header bytes, reset handling and absence of replay."""
import select
import socket
import struct
import sys
import time

from throughput import proxy, receive

REQUEST = b"GET / HTTP/1.1\r\nHost: local.example\r\nX-Test: Host: keep\r\n\r\n"
LOWER = REQUEST.replace(b"Host:", b"host:", 1)


def exercise(exe):
    with socket.socket() as listener:
        try:
            listener.bind(("127.0.0.1", 80))
        except PermissionError:
            listener.bind(("127.0.0.1", 0))
        dest = listener.getsockname()[1]
        listener.listen()
        listener.settimeout(4)

        def exchange(request, expected, reset=False):
            with socket.create_connection(("127.0.0.1", port), timeout=4) as client:
                client.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1]) + dest.to_bytes(2, "big"))
                assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
                with listener.accept()[0] as peer:
                    peer.settimeout(4)
                    client.sendall(request[:18])
                    time.sleep(0.005)
                    client.sendall(request[18:])
                    data = receive(peer, len(request))
                    assert data == expected, data
                    if reset:
                        fmt = "HH" if sys.platform == "win32" else "ii"
                        peer.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack(fmt, 1, 0))
                    else:
                        reply = b"HTTP/1.1 204 No Content\r\n\r\n"
                        peer.sendall(reply)
                        assert receive(client, len(reply)) == reply
                try:
                    assert not client.recv(1)
                except ConnectionResetError:
                    assert reset
            assert not select.select([listener], [], [], 0.1)[0], "unexpected replay"

        if dest == 80:
            with proxy(exe, "auto") as port:
                post = REQUEST.replace(b"GET", b"POST")
                exchange(post, post, True)
                exchange(REQUEST, REQUEST, True)
                exchange(REQUEST, LOWER)
                exchange(REQUEST, LOWER, True)
                exchange(REQUEST, REQUEST)
            print("PASS HTTP auto, reset and no replay")
        else:
            print("SKIP HTTP auto requires permission to bind port 80")
        for plan in ("http:lower-host", "http:split-host", "http:split-method"):
            with proxy(exe, plan) as port:
                exchange(REQUEST, LOWER if plan == "http:lower-host" else REQUEST)
                duplicate = REQUEST.replace(b"X-Test:", b"Host:")
                exchange(duplicate, duplicate)
        print("PASS three fixed HTTP modes and ambiguous Host")


if __name__ == "__main__":
    exercise(sys.argv[1])
