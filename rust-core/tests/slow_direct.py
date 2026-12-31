"""Windows x64 loopback only. Requires WinDivert, OpenSSL and free 127.0.0.1:443."""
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


def delayed_echo(server, peer, delay):
    assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
    time.sleep(delay)
    try:
        with server.wrap_socket(peer, server_side=True) as tls:
            tls.sendall(receive(tls, 8))
    except (ConnectionError, ssl.SSLEOFError):
        return False
    return True


def trial(listener, pool, port, server, cert, delay):
    client, peer = connect(port, listener)
    ctx = ssl.create_default_context(cafile=str(cert))
    start = time.monotonic()
    with client, peer:
        future = pool.submit(delayed_echo, server, peer, delay)
        try:
            with ctx.wrap_socket(client, server_hostname=HOST) as tls:
                tls.sendall(b"verified")
                assert receive(tls, 8) == b"verified"
            ok = True
        except (ConnectionError, ssl.SSLEOFError):
            ok = False
        elapsed = time.monotonic() - start
        assert future.result(timeout=8) == ok
    time.sleep(0.05)
    return ok, elapsed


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
        for mode, delay, switch in [
            ("auto", 3.0, False),
            ("auto-packet-fast", 0.1, False),
            ("auto-packet-fast", 1.5, False),
            ("auto-packet-fast", 2.25, False),
            ("auto-packet-fast", 3.0, True),
        ]:
            proc = subprocess.Popen([exe, "serve", "rules.txt", "0", mode],
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                port = int(proc.stdout.readline().strip().split(":")[-1])
                ok, elapsed = trial(listener, pool, port, server, cert, delay)
                assert ok != switch, (mode, delay, elapsed)
                if switch:
                    assert 2.4 < elapsed < 2.95, elapsed
                # A confirmed direct connection must tolerate a later slow response.
                repeat = 3.0 if delay == 0.1 else 0
                assert trial(listener, pool, port, server, cert, repeat)[0]
            finally:
                proc.terminate()
                _, log = proc.communicate(timeout=5)
            assert log.count("packet: reordered ClientHello MidSni") == int(switch), log
            print(mode, delay, round(elapsed, 3), "switched", switch, "repeat", repeat, flush=True)


if __name__ == "__main__":
    main(sys.argv[1])
