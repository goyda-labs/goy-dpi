"""Loopback Windows x64 only. Concurrent SOCKS domain requests share one cache key."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import time

from throughput import receive, hello

HOST = "localhost"
N = 8


def connect(listener, port):
    client = socket.create_connection(("127.0.0.1", port), timeout=10)
    client.sendall(bytes([5, 1, 0, 5, 1, 0, 3, len(HOST)]) + HOST.encode() + (443).to_bytes(2, "big"))
    assert receive(client, 12)[:4] == bytes([5, 0, 5, 0])
    peer = listener.accept()[0]
    peer.settimeout(8)
    return client, peer


def abort(sock):
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("HH", 1, 0))
    sock.close()


def exchange(client, ctx, index):
    with ctx.wrap_socket(client, server_hostname=HOST) as tls:
        body = bytes([index]) * 8192
        tls.sendall(body)
        assert receive(tls, len(body)) == body


def echo(peer, ctx, delay=0):
    time.sleep(delay)
    with ctx.wrap_socket(peer, server_side=True) as tls:
        data = receive(tls, 8192)
        tls.sendall(data)
        return data[0]


def run(exe, listener, server, client_ctx, case):
    proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-packet-race"],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        port = int(proc.stdout.readline().strip().split(":")[-1])
        with ThreadPoolExecutor(24) as pool, ExitStack() as stack:
            pairs = list(pool.map(lambda _: connect(listener, port), range(N)))
            for client, peer in pairs:
                stack.callback(client.close)
                stack.callback(peer.close)
            if case.startswith("cancel") or case == "half-close":
                data = hello(HOST)
                # Concurrent accept order need not match client submission order.
                for client, _ in pairs:
                    client.sendall(data)
                for _, peer in pairs:
                    assert receive(peer, len(data)) == data
                extra = []
                if case == "cancel-active":
                    for _ in pairs:
                        s = stack.enter_context(listener.accept()[0])
                        s.settimeout(5)
                        assert receive(s, len(data)) == data
                        extra.append(s)
                for client, _ in pairs:
                    if case in ("cancel-fin", "half-close"):
                        client.shutdown(socket.SHUT_WR)
                    else:
                        abort(client)
                for peer in [p for _, p in pairs] + extra:
                    try:
                        assert peer.recv(1) == b""
                    except ConnectionError:
                        pass
                    if case == "half-close":
                        # A FIN closes only the upload. A pending TLS alert must arrive.
                        peer.sendall(bytes([21, 3, 3, 0, 2, 1, 0]))
                    peer.close()
                if case == "half-close":
                    for client, _ in pairs:
                        assert receive(client, 7) == bytes([21, 3, 3, 0, 2, 1, 0])
                expected = len(extra)
            else:
                count = N if case == "backup" else N // 2
                clients = [pool.submit(exchange, c, client_ctx, i) for i, (c, _) in enumerate(pairs)]
                responses = []
                for i, (_, peer) in enumerate(pairs):
                    assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
                    if i < count:
                        abort(peer)
                    else:
                        responses.append(pool.submit(echo, peer, server, 0.8))
                for _ in range(count):
                    peer = stack.enter_context(listener.accept()[0])
                    peer.settimeout(5)
                    responses.append(pool.submit(echo, peer, server))
                for future in clients:
                    future.result(timeout=12)
                assert sorted(f.result() for f in responses) == list(range(N))
                expected = count + int(count == N)
            time.sleep(0.25)
            client, peer = connect(listener, port)
            with client, peer:
                future = pool.submit(echo, peer, server)
                exchange(client, client_ctx, 42)
                assert future.result() == 42
            time.sleep(0.15)
    finally:
        proc.terminate()
        _, log = proc.communicate(timeout=5)
    sends = log.count("packet: reordered ClientHello MidSni")
    print(case, "sessions", N, "repeat verified, packet sends", sends, "expected", expected, flush=True)
    assert "packet hook:" not in log and "incomplete send" not in log, log
    return sends == expected


def main(exe, scenario=None):
    with socket.socket() as listener, tempfile.TemporaryDirectory() as tmp:
        listener.bind(("127.0.0.1", 443))
        listener.listen(32)
        listener.settimeout(6)
        cert, key = Path(tmp)/"cert.pem", Path(tmp)/"key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", key, "-out", cert, "-days", "1", "-subj", f"/CN={HOST}",
                        "-addext", f"subjectAltName=DNS:{HOST}"], check=True, timeout=20,
                       stderr=subprocess.PIPE)
        server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server.load_cert_chain(cert, key)
        ctx = ssl.create_default_context(cafile=str(cert))
        if scenario:
            return scenario(exe, listener, server, ctx)
        results = [run(exe, listener, server, ctx, case) for case in
                   ("cancel-rst", "cancel-fin", "cancel-active", "half-close", "mixed", "backup")]
        assert all(results), results


if __name__ == "__main__":
    main(sys.argv[1])
