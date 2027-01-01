"""Loopback only. Check both record framing and real certificate-verified TLS."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile

from throughput import LOCAL, hello, proxy, receive


@contextmanager
def pair(port):
    with socket.socket() as listener:
        listener.bind((LOCAL, 0))
        listener.listen()
        listener.settimeout(8)
        with socket.create_connection((LOCAL, port), timeout=8) as client:
            target = listener.getsockname()[1]
            client.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1]) + target.to_bytes(2, "big"))
            assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
            with listener.accept()[0] as peer:
                peer.settimeout(8)
                yield client, peer


def check_wire(port, delta, three):
    host, offset = delta if isinstance(delta, tuple) else ("a.example.org", delta)
    data = hello(host)
    fixed = {"hello-body": 9, "random": 11, "session-id": 43}
    if isinstance(offset, list):
        stops = [data.index(host.encode()) + n for n in offset] + [len(data)]
    elif offset in fixed:
        boundary = fixed[offset]
    elif offset in ("suites", "compression", "extensions"):
        boundary = 44 + data[43]
        if offset != "suites":
            boundary += 2 + int.from_bytes(data[boundary:boundary+2], "big")
        if offset == "extensions":
            boundary += 1 + data[boundary]
    else:
        boundary = data.index(host.encode()) + offset
    with pair(port) as (client, peer):
        client.sendall(data)
        client.shutdown(socket.SHUT_WR)
        start = 5
        if not isinstance(offset, list):
            stops = [9, boundary, len(data)] if three else [boundary, len(data)]
        for end in stops:
            header = receive(peer, 5)
            assert header[:3] == data[:3]
            assert int.from_bytes(header[3:], "big") == end - start > 0
            assert receive(peer, end - start) == data[start:end]
            start = end
        assert peer.recv(1) == b""


def echo(ctx, peer):
    with ctx.wrap_socket(peer, server_side=True) as tls:
        tls.sendall(receive(tls, 8192))


def main(exe):
    with tempfile.TemporaryDirectory() as tmp, ThreadPoolExecutor(1) as pool:
        cert, key = Path(tmp)/"cert.pem", Path(tmp)/"key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=test.example.org",
                        "-addext", "subjectAltName=DNS:test.example.org"],
                       check=True, timeout=20, stderr=subprocess.PIPE)
        server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server.load_cert_chain(cert, key)
        modes = [("tlsrec:end-3,end-1", [10, 12]), ("tlsrec:end-8,end-3,end-1", [5, 10, 12]),
                 ("tlsrec:1+s,3+s", [1, 3]), ("tlsrec:1+s,3+s,8+s", [1, 3, 8]),
                 ("tlsrec:1+s", 1), ("tlsrec:2+s", 2), ("tlsrec:8+s", 8), ("tlsrec:3+s", 3), ("tlsrec:mid-sni", 6),
                 ("tlsrec:sni-start", 0), ("tlsrec:sni-length", -2), ("tlsrec:sni-type", -3), ("tlsrec:sni-list", -5),
                 ("tlsrec:body-sni", 0), ("tlsrec:body-mid-sni", 6),
                 ("tlsrec:body-sni-length", -2), ("tlsrec:body-extension-start", -9),
                 ("tlsrec:body-sni-list", -5), ("tlsrec:body-extension-length", -7),
                 ("tlsrec:body-sni-type", -3), ("tlsrec:body-extensions", "extensions"),
                 ("tlsrec:body-suites", "suites"), ("tlsrec:body-compression", "compression"),
                 ("tlsrec:hello-body", "hello-body"), ("tlsrec:random", "random"),
                 ("tlsrec:session-id", "session-id"), ("tlsrec:compression", "compression"),
                 ("tlsrec:suites", "suites"), ("tlsrec:extensions", "extensions"),
                 ("tlsrec:extension-length", -7), ("tlsrec:extension-start", -9),
                 ("tlsrec:first-tail", ("alpha.example.test", 4)), ("tlsrec:last-head", ("alpha.example.test", 15)),
                 ("tlsrec:sld-head", 3), ("tlsrec:sld-tail", 8), ("tlsrec:mid-first-label", ("test.example.org", 2)), ("tlsrec:mid-last-label", 11), ("tlsrec:first-dot", 1), ("tlsrec:first-label", 2), ("tlsrec:end-2", 11), ("tlsrec:last-dot", 9), ("tlsrec:last-label", 10),
                 ("tlsrec:mid-sld", 5), ("split:1,sni", None), ("split:1,mid-sni", None),
                 ("split:2,7,11,24,sni", None), ("split:2,7,11,24,mid-sni", None),
                 ("split:2,7,11,24,mid-sld", None), ("split:1,5,sni", None), ("split:5,sni", None), ("split:1,5,mid-sni", None), ("split:5,mid-sni", None), ("split:1,5,mid-sld", None), ("split:5,mid-sld", None)]
        for mode, delta in modes:
            with proxy(exe, mode) as port:
                if delta is not None:
                    check_wire(port, delta, mode.startswith("tlsrec:body-"))
                for version in (ssl.TLSVersion.TLSv1_2, ssl.TLSVersion.TLSv1_3):
                    ctx = ssl.create_default_context(cafile=str(cert))
                    ctx.minimum_version = ctx.maximum_version = version
                    with pair(port) as (client, peer):
                        future = pool.submit(echo, server, peer)
                        with ctx.wrap_socket(client, server_hostname="test.example.org") as tls:
                            payload = bytes(range(256)) * 32
                            tls.sendall(payload)
                            assert receive(tls, len(payload)) == payload
                        future.result(timeout=10)
                        print("PASS", mode, version.name, "verified TLS echo")


if __name__ == "__main__":
    main(sys.argv[1])
