"""Windows x64, loopback only. Needs WinDivert, OpenSSL and free loopback TCP/443."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time

from auto_tls import HOST, connect
from throughput import receive


def server(peer, ctx, delay, reset, payload):
    with peer:
        peer.settimeout(10)
        try:
            if peer.recv(1, socket.MSG_PEEK) != b"\x16":
                return False
            time.sleep(delay)
            if reset:
                peer.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("HH", 1, 0))
                return False
            with ctx.wrap_socket(peer, server_side=True) as tls:
                assert receive(tls, len(payload)) == payload
                tls.sendall(payload)
                return True
        except (ConnectionError, ssl.SSLEOFError, EOFError):
            return False


def session(index, listener, port, barrier, workers, ctx, client_ctx, case, repeat):
    data = bytes([index, int(repeat)]) * 4096
    client, peer = connect(port, listener)
    jitter = (index * 37 % 151) / 1000
    delay = {"jitter": 1.95, "mixed": 1.95, "early-reset": 0.1, "direct-reset": 1.7, "backup-reset": 2.45,
             "saturation": 3.8, "both-reset": 1.75}[case]
    first = workers.submit(server, peer, ctx, 0 if repeat else delay + jitter,
                           not repeat and case in ("direct-reset", "both-reset", "early-reset"), data)

    def alternate():
        try:
            sock, _ = listener.accept()
        except TimeoutError:
            return False
        delay = (0.05 if index % 2 else 1.0) if case == "mixed" else 0.45
        return server(sock, ctx, delay + jitter, case in ("backup-reset", "both-reset"), data)

    second = None if repeat else workers.submit(alternate)
    barrier.wait(timeout=10)
    start = time.monotonic()
    with client:
        try:
            with client_ctx.wrap_socket(client, server_hostname=HOST) as tls:
                tls.sendall(data)
                assert receive(tls, len(data)) == data
            ok = True
        except (ConnectionError, ssl.SSLEOFError, EOFError):
            ok = False
    elapsed = time.monotonic() - start
    a = first.result(timeout=12)
    b = second is not None and second.result(timeout=12)
    assert int(a) + int(b) == int(ok), (case, index, a, b, ok)
    return ok, b, elapsed


def run(exe, ctx, client_ctx, case, n):
    with ExitStack() as stack:
        listeners = []
        for i in range(n):
            listener = stack.enter_context(socket.socket())
            listener.bind((f"127.0.0.{i+1}", 443))
            listener.listen()
            listener.settimeout(3.5)
            listeners.append(listener)
        proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-packet-race"],
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            port = int(proc.stdout.readline().strip().split(":")[-1])
            with ThreadPoolExecutor(n) as clients, ThreadPoolExecutor(n*2) as workers:
                for repeat in (False, True):
                    barrier = threading.Barrier(n)
                    futures = [clients.submit(session, i, listener, port, barrier, workers,
                                               ctx, client_ctx, case, repeat)
                               for i, listener in enumerate(listeners)]
                    results = [f.result(timeout=20) for f in futures]
                    good = sum(r[0] for r in results)
                    backups = sum(r[1] for r in results)
                    print(case, "repeat" if repeat else "cold", good, "/", n,
                          "second_wins", backups, "max_s", round(max(r[2] for r in results), 3),
                          flush=True)
                    if repeat:
                        assert good == n
                    else:
                        cold = good
                        wins = backups
                    time.sleep(0.15)
        finally:
            proc.terminate()
            _, log = proc.communicate(timeout=5)
        sends = log.count("packet: reordered ClientHello MidSni")
        print(case, "confirmed", sends, flush=True)
        assert not any(x in log for x in ("packet hook:", "incomplete send")), log
        expected = {"jitter": 0, "mixed": n//2, "early-reset": n, "direct-reset": n,
                    "backup-reset": 0, "both-reset": 0, "saturation": n}[case]
        assert wins == expected, (case, wins, expected)
        assert sends == n + (n if case == "both-reset" else wins), (case, sends, wins)
        return cold == (0 if case == "both-reset" else n)


def main(exe):
    with tempfile.TemporaryDirectory() as tmp:
        cert, key = Path(tmp)/"cert.pem", Path(tmp)/"key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", key, "-out", cert, "-days", "1", "-subj", f"/CN={HOST}",
                        "-addext", f"subjectAltName=DNS:{HOST}"], check=True, timeout=20,
                       stderr=subprocess.PIPE)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(cert, key)
        client_ctx = ssl.create_default_context(cafile=str(cert))
        results = [run(exe, ctx, client_ctx, case, 16 if case == "saturation" else 8)
                   for case in ("jitter", "mixed", "early-reset", "direct-reset", "backup-reset", "both-reset", "saturation")]
        assert all(results), results


if __name__ == "__main__":
    main(sys.argv[1])
