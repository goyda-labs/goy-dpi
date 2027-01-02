"""Loopback HTTP/1.1. Verify header bytes, reset handling and absence of replay."""
import select
import socket
import struct
import sys
import time

from throughput import proxy, receive

REQUEST = b"GET / HTTP/1.1\r\nHost: local.example\r\nX-Test: Host: keep\r\n\r\n"
ORDER = b"GET / HTTP/1.1\r\nX-Test: Host: keep\r\nHost: local.example\r\n\r\n"
SPACE = REQUEST.replace(b"Host: local.example", b"Host:local.example ")
ONLY_HOST = b"GET / HTTP/1.1\r\nHost: local.example\r\n\r\n"
PATH = REQUEST.replace(b"GET / ", b"GET /p%2f%aB?q=%3a%gg ")
ESCAPED = PATH.replace(b"%2f%aB?q=%3a", b"%2F%AB?q=%3A")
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

        def exchange(request, expected, reset=False, before_reply=None):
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
                    if before_reply:
                        before_reply()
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
            with proxy(exe, "auto-hybrid") as port:
                for expected in (REQUEST, LOWER, REQUEST, REQUEST, ORDER):
                    exchange(REQUEST, expected, True)
                exchange(REQUEST, SPACE)
                exchange(REQUEST, SPACE)
            with proxy(exe, "auto") as port:
                for expected in (REQUEST, LOWER, REQUEST, REQUEST):
                    exchange(REQUEST, expected, True)
                exchange(REQUEST, ORDER)
                exchange(REQUEST, ORDER)
            for plan, normal, noop, next_request, next_expected in (
                ("host-order", ORDER, ONLY_HOST, REQUEST, SPACE),
                ("host-space", SPACE, SPACE, PATH, ESCAPED),
            ):
                with proxy(exe, "auto-hybrid") as port:
                    for expected in (REQUEST, LOWER, REQUEST, REQUEST):
                        exchange(REQUEST, expected, True)
                    if plan == "host-space":
                        exchange(REQUEST, ORDER, True)
                    exchange(REQUEST, normal)
                    exchange(noop, noop, before_reply=lambda: exchange(REQUEST, normal, True))
                    exchange(next_request, next_expected)
                    exchange(next_request, next_expected)
                print("PASS cached", plan, "with concurrent no-op success")
            print("PASS HTTP auto, reset, cached order/space and no replay")
        else:
            print("SKIP HTTP auto requires permission to bind port 80")
        for plan in ("http:lower-host", "http:split-host", "http:split-method",
                     "http:host-order", "http:host-space", "http:target-escape-case"):
            with proxy(exe, plan) as port:
                expected = {"http:lower-host": LOWER, "http:host-order": ORDER,
                            "http:host-space": SPACE}.get(plan, REQUEST)
                exchange(REQUEST, expected)
                if plan == "http:host-order":
                    exchange(ORDER + REQUEST, REQUEST + REQUEST)
                if plan == "http:host-space":
                    exchange(SPACE, SPACE)
                if plan == "http:target-escape-case":
                    exchange(PATH + REQUEST, ESCAPED + REQUEST)
                    exchange(ESCAPED, ESCAPED)
                duplicate = REQUEST.replace(b"X-Test:", b"Host:")
                exchange(duplicate, duplicate)
        print("PASS six fixed HTTP modes and ambiguous Host")


if __name__ == "__main__":
    exercise(sys.argv[1])
