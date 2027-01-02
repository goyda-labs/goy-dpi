"""Windows loopback. Cancel eight pending CONNECTs before the IPv4 fallback."""
from contextlib import ExitStack
import select
import socket
import sys
import time
from race_shared import abort
from throughput import proxy, receive


def exercise(exe):
    with ExitStack() as stack:
        def listener(family, port):
            s = stack.enter_context(socket.socket(family))
            if family == socket.AF_INET6:
                s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
            s.bind(("::1" if family == socket.AF_INET6 else "127.0.0.1", port))
            s.listen(32)
            return s

        v4 = listener(socket.AF_INET, 0)
        dest = v4.getsockname()[1]
        assert socket.getaddrinfo("localhost", dest, 0, socket.SOCK_STREAM)[0][0] == socket.AF_INET6
        port = stack.enter_context(proxy(exe, "auto-dual"))

        def begin():
            c = stack.enter_context(socket.create_connection(("127.0.0.1", port), timeout=5))
            c.sendall(bytes([5,1,0,5,1,0,3,9])+b"localhost"+dest.to_bytes(2,"big"))
            assert receive(c,2) == bytes([5,0])
            return c

        clients = [begin() for _ in range(8)]
        time.sleep(0.06)
        assert not select.select([v4,*clients],[],[],0)[0], "no pending window on this host"
        for i,c in enumerate(clients):
            if i % 2:
                abort(c)
            else:
                c.close()
        count = 0
        while select.select([v4],[],[],0.6)[0]:
            v4.accept()[0].close()
            count += 1
        print("fallback connections after cancellation", count, flush=True)
        assert count == 0
        v6 = listener(socket.AF_INET6, dest)
        client = begin()
        assert receive(client,4) == bytes([5,0,0,4])
        assert select.select([v4,v6],[],[],1)[0] == [v6]
        with v6.accept()[0] as peer:
            receive(client, 18)
            client.shutdown(socket.SHUT_WR)
            peer.settimeout(3)
            assert not peer.recv(1)
        print("PASS cancelled attempts did not cache IPv4")
        client.close()
        v6.close()
        # Eight requests select the same key before the IPv4 fallback starts.
        active = [begin() for _ in range(8)]
        v4.settimeout(4)
        for c in active:
            assert receive(c, 4) == bytes([5,0,0,1])
            receive(c, 6)
        for _ in active:
            v4.accept()[0].close()
        for c in active:
            c.close()
        restored = listener(socket.AF_INET6, dest)
        for _ in range(8):
            c = begin()
            assert receive(c, 4) == bytes([5,0,0,1])
            assert select.select([v4,restored],[],[],1)[0] == [v4]
            v4.accept()[0].close()
            c.close()
        print("PASS eight concurrent fallbacks and eight cache hits")


if __name__ == "__main__":
    exercise(sys.argv[1])
