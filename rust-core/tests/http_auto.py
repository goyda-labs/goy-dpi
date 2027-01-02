"""Loopback HTTP/1.1. Verify header bytes, reset handling and absence of replay."""
from contextlib import contextmanager, ExitStack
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
ABSOLUTE = REQUEST.replace(b"GET / ", b"GET http://local.example/ ")
ACCEPT = REQUEST.replace(b"\r\n\r\n", b"\r\nAccept: */*\r\n\r\n")
ENCODED_PATH = PATH.replace(b"GET /p", b"GET /%70")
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

        @contextmanager
        def pending(request, expected, paced=False):
            with socket.create_connection(("127.0.0.1", port), timeout=4) as client:
                client.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1]) + dest.to_bytes(2, "big"))
                assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
                with listener.accept()[0] as peer:
                    peer.settimeout(4)
                    client.sendall(request[:18])
                    time.sleep(0.005)
                    start = time.monotonic()
                    client.sendall(request[18:])
                    data = receive(peer, len(expected))
                    if paced:
                        assert time.monotonic() - start >= 0.004
                    assert data == expected, data
                    yield client, peer

        def reset_peer(peer):
            fmt = "HH" if sys.platform == "win32" else "ii"
            peer.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack(fmt, 1, 0))
            peer.close()

        def reply_ok(client, peer):
            reply = b"HTTP/1.1 204 No Content\r\n\r\n"
            peer.sendall(reply)
            assert receive(client, len(reply)) == reply

        def wait_close(client, reset=False):
            try:
                assert not client.recv(1)
            except ConnectionResetError:
                assert reset

        def exchange(request, expected, reset=False, before_reply=None, paced=False):
            with pending(request, expected, paced) as (client, peer):
                if before_reply:
                    before_reply()
                if reset:
                    reset_peer(peer)
                else:
                    reply_ok(client, peer)
                    peer.close()
                wait_close(client, reset)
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
            for applied in (False, True):
                with proxy(exe, "auto-hybrid") as port:
                    for expected in (REQUEST, LOWER, REQUEST, REQUEST, ORDER, SPACE):
                        exchange(REQUEST, expected, True)
                    for request, expected in ((PATH, ESCAPED), (REQUEST, REQUEST), (PATH, ESCAPED)):
                        exchange(request, expected)
                    with ExitStack() as stack:
                        success = stack.enter_context(pending(PATH, ESCAPED) if applied
                                                      else pending(REQUEST, REQUEST))
                        resets = [stack.enter_context(pending(req, expected))
                                  for req, expected in ((PATH, ESCAPED), (REQUEST, REQUEST)) * 2]
                        for _, peer in resets:
                            reset_peer(peer)
                        for client, _ in resets:
                            wait_close(client, True)
                        reply_ok(*success)
                        success[1].close()
                        wait_close(success[0])
                    if applied:
                        exchange(PATH, ESCAPED)
                    else:
                        exchange(REQUEST, REQUEST, paced=True)
                        exchange(REQUEST, REQUEST, True, paced=True)
                        exchange(REQUEST, ACCEPT)
                        exchange(REQUEST, ACCEPT)
                print("PASS target-escape-case concurrent resets, effective success", applied)
            for success in (False, True):
                with proxy(exe, "auto-hybrid") as port:
                    for expected in (REQUEST, LOWER, REQUEST, REQUEST, ORDER, SPACE, REQUEST):
                        exchange(REQUEST, expected, True)
                    exchange(REQUEST, REQUEST, paced=True)
                    with ExitStack() as stack:
                        resets = [stack.enter_context(pending(REQUEST, REQUEST, paced=True))
                                  for _ in range(4)]
                        late_client, late_peer = resets.pop()
                        for _, peer in resets:
                            reset_peer(peer)
                        for client, _ in resets:
                            wait_close(client, True)
                        if success:
                            reply_ok(late_client, late_peer)
                            late_peer.close()
                            wait_close(late_client)
                        else:
                            exchange(REQUEST, ACCEPT)
                            reset_peer(late_peer)
                            wait_close(late_client, True)
                            exchange(REQUEST, ACCEPT)
                    if success:
                        exchange(REQUEST, REQUEST, paced=True)
                print("PASS pace-head concurrent resets, late success", success)
            existing = ACCEPT.replace(b"Accept: */*", b"aCCePt: text/plain")
            for applied in (False, True):
                with proxy(exe, "auto-hybrid") as port:
                    for expected in (REQUEST, LOWER, REQUEST, REQUEST, ORDER, SPACE, REQUEST, REQUEST):
                        exchange(REQUEST, expected, True)
                    for request, expected in ((REQUEST, ACCEPT), (existing, existing), (REQUEST, ACCEPT)):
                        exchange(request, expected)
                    with ExitStack() as stack:
                        success = stack.enter_context(pending(REQUEST, ACCEPT) if applied
                                                      else pending(existing, existing))
                        resets = [stack.enter_context(pending(req, expected))
                                  for req, expected in ((REQUEST, ACCEPT), (existing, existing)) * 2]
                        for _, peer in resets:
                            reset_peer(peer)
                        for client, _ in resets:
                            wait_close(client, True)
                        reply_ok(*success)
                        success[1].close()
                        wait_close(success[0])
                    if applied:
                        exchange(REQUEST, ACCEPT)
                        exchange(REQUEST, ACCEPT)
                    else:
                        exchange(PATH, ENCODED_PATH)
                        exchange(PATH, ENCODED_PATH)
                        exchange(PATH, ENCODED_PATH, True)
                        exchange(REQUEST, ABSOLUTE)
                print("PASS explicit-accept concurrent resets, effective success", applied)
            with proxy(exe, "auto-hybrid") as port:
                for expected in (REQUEST, LOWER, REQUEST, REQUEST, ORDER, SPACE, REQUEST, REQUEST, ACCEPT, REQUEST):
                    exchange(REQUEST, expected, True)
                exchange(REQUEST, ABSOLUTE)
                with ExitStack() as stack:
                    resets = [stack.enter_context(pending(REQUEST, ABSOLUTE)) for _ in range(4)]
                    late_client, late_peer = resets.pop()
                    for _, peer in resets:
                        reset_peer(peer)
                    for client, _ in resets:
                        wait_close(client, True)
                    exchange(REQUEST, REQUEST)
                    reset_peer(late_peer)
                    wait_close(late_client, True)
                    exchange(REQUEST, REQUEST)
                exchange(REQUEST, REQUEST, True)
                exchange(REQUEST, LOWER)
            print("PASS absolute-target concurrent and late resets, direct, then lower-host")
            print("PASS HTTP auto, reset, cache and no replay")
        else:
            print("SKIP HTTP auto requires permission to bind port 80")
        for plan in ("http:lower-host", "http:split-host", "http:split-method",
                     "http:host-order", "http:host-space", "http:target-escape-case", "http:pace-head", "http:explicit-accept",
                     "http:escape-path", "http:absolute-target"):
            with proxy(exe, plan) as port:
                expected = {"http:lower-host": LOWER, "http:host-order": ORDER,
                            "http:host-space": SPACE, "http:absolute-target": ABSOLUTE,
                            "http:explicit-accept": ACCEPT}.get(plan, REQUEST)
                exchange(REQUEST, expected, paced=plan == "http:pace-head")
                if plan == "http:host-order":
                    exchange(ORDER + REQUEST, REQUEST + REQUEST)
                if plan == "http:host-space":
                    exchange(SPACE, SPACE)
                if plan == "http:target-escape-case":
                    exchange(PATH + REQUEST, ESCAPED + REQUEST)
                    exchange(ESCAPED, ESCAPED)
                if plan == "http:escape-path":
                    exchange(PATH + REQUEST, ENCODED_PATH + REQUEST)
                    for path in (b"/?q=a", b"/%61", b"//a", b"/-a"):
                        request = REQUEST.replace(b"GET / ", b"GET " + path + b" ")
                        exchange(request, request)
                if plan == "http:absolute-target":
                    exchange(REQUEST + REQUEST, ABSOLUTE + REQUEST)
                    for authority in (b"[::1]:8080", b"example.org:8080", b"[bad]", b"a.test:0"):
                        request = REQUEST.replace(b"local.example", authority)
                        expected = request.replace(b"GET / ", b"GET http://" + authority + b"/ ")
                        exchange(request, request if authority in (b"[bad]", b"a.test:0") else expected)
                    for path in (b"//other.example/", b"/path#frag", b"http://local.example/"):
                        request = REQUEST.replace(b"GET / ", b"GET " + path + b" ")
                        exchange(request, request)
                if plan == "http:explicit-accept":
                    exchange(REQUEST + REQUEST, ACCEPT + REQUEST)
                    existing = ACCEPT.replace(b"Accept: */*", b"aCCePt: text/plain")
                    exchange(existing, existing)
                    under_limit = REQUEST.replace(b"X-Test: Host: keep", b"X-Test: " + b"a" * (8186 - len(REQUEST.replace(b"X-Test: Host: keep", b"X-Test: "))))
                    assert len(under_limit) <= 8192 < len(under_limit) + len(b"Accept: */*\r\n")
                    exchange(under_limit, under_limit)
                duplicate = REQUEST.replace(b"X-Test:", b"Host:")
                exchange(duplicate, duplicate)
        print("PASS ten fixed HTTP modes and ambiguous Host")


if __name__ == "__main__":
    exercise(sys.argv[1])
