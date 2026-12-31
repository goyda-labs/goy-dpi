"""Optional local auto-cache test. Requires free IPv4 loopback port 443."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time

from throughput import LOCAL, hello, proxy, receive
from tls_records import echo

HOST = "a.example.org"


def connect(port, listener):
    client = socket.create_connection((LOCAL, port), timeout=8)
    client.sendall(bytes([5, 1, 0, 5, 1, 0, 1]) + socket.inet_aton(listener.getsockname()[0]) + (443).to_bytes(2, "big"))
    assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
    peer = listener.accept()[0]
    peer.settimeout(8)
    return client, peer


def verify_record(server, peer):
    # Inspect the actual first record without consuming bytes before OpenSSL.
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        data = peer.recv(16389, socket.MSG_PEEK)
        if not data:
            raise EOFError("missing ClientHello")
        if len(data) >= 5:
            end = 5 + int.from_bytes(data[3:5], "big")
            if len(data) >= end + 4 + len(HOST):
                assert data[end-1:end] == HOST.encode()[:1]
                assert data[end:end+3] == data[:3]
                assert data[end+5:].startswith(HOST.encode()[1:])
                return echo(server, peer)
        time.sleep(0.001)
    raise TimeoutError("expected two TLS records")


def main(exe):
    with socket.socket() as listener, tempfile.TemporaryDirectory() as tmp, ThreadPoolExecutor(1) as pool:
        listener.bind((LOCAL, 443))
        listener.listen()
        listener.settimeout(8)
        cert, key = Path(tmp)/"cert.pem", Path(tmp)/"key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", key, "-out", cert, "-days", "1", "-subj", f"/CN={HOST}",
                        "-addext", f"subjectAltName=DNS:{HOST}"], check=True, timeout=20,
                       stderr=subprocess.PIPE)
        server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server.load_cert_chain(cert, key)
        with proxy(exe, "auto") as port:
            # Close four unmodified handshakes, then accept the first record plan.
            for _ in range(4):
                client, peer = connect(port, listener)
                with client, peer:
                    data = hello(HOST)
                    client.sendall(data)
                    client.shutdown(socket.SHUT_WR)
                    assert receive(peer, len(data)) == data
                    assert peer.recv(1) == b""
                    peer.shutdown(socket.SHUT_WR)
                    assert client.recv(1) == b""
                time.sleep(0.03)
            for i in range(12):
                if i == 6:
                    # Only a confirmed plan may survive a silent disconnect.
                    client, peer = connect(port, listener)
                    with client, peer:
                        data = hello(HOST)
                        client.sendall(data)
                        client.shutdown(socket.SHUT_WR)
                        wire = receive(peer, len(data) + 5)
                        assert int.from_bytes(wire[3:5], "big") + 5 == data.index(HOST.encode()) + 1
                        assert peer.recv(1) == b""
                        peer.shutdown(socket.SHUT_WR)
                        assert client.recv(1) == b""
                    time.sleep(0.03)
                version = (ssl.TLSVersion.TLSv1_2, ssl.TLSVersion.TLSv1_3)[i % 2]
                ctx = ssl.create_default_context(cafile=str(cert))
                ctx.minimum_version = ctx.maximum_version = version
                client, peer = connect(port, listener)
                with client, peer:
                    future = pool.submit(verify_record, server, peer)
                    with ctx.wrap_socket(client, server_hostname=HOST) as tls:
                        payload = bytes([i]) * 8192
                        tls.sendall(payload)
                        assert receive(tls, len(payload)) == payload
                    future.result(timeout=10)
                time.sleep(0.03)
                print("PASS", i+1, version.name, "tlsrec:1+s")


if __name__ == "__main__":
    main(sys.argv[1])
