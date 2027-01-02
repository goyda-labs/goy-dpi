"""Loopback dual-stack DNS ordering and fallback selection, no external DNS."""
import select
import socket
import sys
from contextlib import ExitStack
from throughput import proxy, receive


def exercise(exe, mode):
    with ExitStack() as stack:
        def bind(family, port):
            s = stack.enter_context(socket.socket(family))
            if family == socket.AF_INET6:
                s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
            s.bind(("::1" if family == socket.AF_INET6 else "127.0.0.1", port))
            s.listen()
            return s

        v4 = bind(socket.AF_INET, 0)
        dest = v4.getsockname()[1]
        v6 = bind(socket.AF_INET6, dest)
        listeners = [v4, v6]

        def exchange(port):
            with socket.create_connection(("127.0.0.1", port), timeout=10) as client:
                client.sendall(bytes([5,1,0,5,1,0,3,9])+b"localhost"+dest.to_bytes(2,"big"))
                reply = receive(client, 6)
                assert reply[:5] == bytes([5, 0, 5, 0, 0])
                receive(client, {1: 6, 4: 18}[reply[5]])
                ready = select.select(listeners, [], [], 2)[0]
                assert len(ready) == 1
                with ready[0].accept()[0] as peer:
                    peer.settimeout(3)
                    client.sendall(b"hello")
                    assert receive(peer, 5) == b"hello"
                    peer.sendall(b"ok")
                    assert receive(client, 2) == b"ok"
                    client.shutdown(socket.SHUT_WR)
                    assert not peer.recv(1)
                return ready[0]

        with proxy(exe, mode) as port:
            primary = exchange(port)
            listeners.remove(primary)
            secondary = listeners[0]
            family = primary.family
            primary.close()
            assert exchange(port) == secondary
            restored = bind(family, dest)
            listeners.append(restored)
            with proxy(exe, "direct") as control:
                assert exchange(control) == restored
            assert exchange(port) == secondary
            listeners.remove(secondary)
            secondary.close()
            assert exchange(port) == restored
            print(mode, "PASS dual-stack fallback, cached preference and recovery", family.name)


if __name__ == "__main__":
    for mode in ("auto-connect", "auto-dual", "auto-hybrid"):
        exercise(sys.argv[1], mode)
