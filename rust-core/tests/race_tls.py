"""Windows x64 loopback. Real WinDivert and verified TLS, no external traffic."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time

from auto_tls import HOST, connect
from throughput import LOCAL, receive


def serve(peer, server, delay):
    with peer:
        peer.settimeout(10)
        assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
        time.sleep(delay)
        try:
            with server.wrap_socket(peer, server_side=True) as tls:
                assert receive(tls, 8) == b"verified"
                tls.sendall(b"verified")
                return True
        except (ConnectionError, ssl.SSLEOFError):
            return False


def main(exe):
    with tempfile.TemporaryDirectory() as tmp, ThreadPoolExecutor(3) as pool:
        cert, key = Path(tmp)/"cert.pem", Path(tmp)/"key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", key, "-out", cert, "-days", "1", "-subj", f"/CN={HOST}",
                        "-addext", f"subjectAltName=DNS:{HOST}"], check=True, timeout=20,
                       stderr=subprocess.PIPE)
        server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server.load_cert_chain(cert, key)
        for delay, alternate in [(0.1, None), (2.25, 2.25), (4.8, 4.8), (6.8, 6.8), (3.0, 0)]:
            proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-packet-race"],
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                port = int(proc.stdout.readline().strip().split(":")[-1])
                for i in range(2):
                    with socket.socket() as listener:
                        listener.bind((LOCAL, 443))
                        listener.listen()
                        listener.settimeout(5)
                        client, peer = connect(port, listener)
                        ctx = ssl.create_default_context(cafile=str(cert))
                        first = pool.submit(serve, peer, server, delay if not i else 0)
                        other = None
                        if i == 0 and alternate is not None:
                            other = pool.submit(lambda: serve(listener.accept()[0], server, alternate))
                        start = time.monotonic()
                        with ctx.wrap_socket(client, server_hostname=HOST) as tls:
                            tls.sendall(b"verified")
                            assert receive(tls, 8) == b"verified"
                        elapsed = time.monotonic() - start
                        direct = first.result(timeout=11)
                        if other:
                            assert other.result(timeout=11) != direct
                        assert direct == (i == 1 or alternate != 0)
                        print("PASS", delay, alternate, i, round(elapsed, 3), flush=True)
                        time.sleep(0.1)
            finally:
                proc.terminate()
                _, log = proc.communicate(timeout=5)
            expected = 0 if alternate is None else 2 if alternate == 0 else 1
            assert log.count("packet: reordered ClientHello MidSni") == expected, log


if __name__ == "__main__":
    main(sys.argv[1])
