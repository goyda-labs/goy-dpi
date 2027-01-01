"""Windows x64, existing WinDivert. Exercise the strict catalog on IPv4 loopback."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path
import socket
import ssl
import struct
import subprocess
import tempfile
import time

from throughput import LOCAL, receive

HOST = "torst.example.test"
KEY = "disorder:1/torst/tlsrec:1+s"
COMMAND = "ciadpi --disorder 1 --auto=torst --tlsrec 1+s"


def check(ok, reason):
    if not ok:
        raise AssertionError(reason)


@contextmanager
def proxy(exe, folder, offset, trigger):
    source = folder / "command.txt"
    source.write_text(COMMAND.replace("1+s", f"{offset}+s") + "\n", encoding="utf-8")
    db = folder / "catalog"
    subprocess.run([exe, "catalog-build-strict", db, source], check=True, timeout=10)
    rules = folder / "rules.txt"
    rules.write_text("", encoding="utf-8")
    with tempfile.TemporaryFile() as logs:
        key = KEY.replace("1+s", f"{offset}+s")
        options = ["--catalog", db, key] if trigger == "torst" else [key.replace("torst", trigger)]
        proc = subprocess.Popen([exe, "serve", rules, "0", *options],
                                stdout=subprocess.PIPE, stderr=logs, text=True)
        try:
            line = proc.stdout.readline()
            if not line.startswith("SOCKS5 127.0.0.1:"):
                logs.seek(0)
                raise RuntimeError(logs.read().decode(errors="replace"))
            yield int(line.split(":")[-1])
        finally:
            proc.terminate()
            proc.wait(timeout=5)
            proc.stdout.close()
        logs.seek(0)
        count = logs.read().count(b"packet: reordered ClientHello FirstByte")
        check(count == 2, f"expected two confirmed WinDivert pairs, got {count}")
        print(f"PASS WinDivert FirstByte confirmations={count}", flush=True)


def client(port, target, cert, version):
    ctx = ssl.create_default_context(cafile=str(cert))
    ctx.minimum_version = ctx.maximum_version = version
    with socket.create_connection((LOCAL, port), timeout=22) as raw:
        raw.sendall(bytes([5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1]) + target.to_bytes(2, "big"))
        check(receive(raw, 12)[:4] == bytes([5, 0, 5, 0]), "SOCKS5 negotiation failed")
        with ctx.wrap_socket(raw, server_hostname=HOST) as tls:
            check(tls.getpeercert(), "no verified certificate")
            payload = bytes(range(256)) * 32
            tls.sendall(payload)
            check(receive(tls, len(payload)) == payload, "echo mismatch")
            return tls.version()


def peek_exact(sock, size):
    # Leave all TLS records queued so the server's real TLS stack consumes them.
    end = time.monotonic() + 4
    while time.monotonic() < end:
        data = sock.recv(size, socket.MSG_PEEK)
        if len(data) == size:
            return data
        if not data:
            raise EOFError("short TLS prefix")
        time.sleep(0.005)
    raise TimeoutError("incomplete TLS records")


def trial(port, cert, server, version, event, offset, mismatch):
    with ThreadPoolExecutor(1) as pool, socket.socket() as listener:
        listener.bind((LOCAL, 0))
        listener.listen()
        listener.settimeout(15)
        result = pool.submit(client, port, listener.getsockname()[1], cert, version)
        with listener.accept()[0] as first:
            first.settimeout(5)
            header = peek_exact(first, 5)
            check(header[0] == 22, "expected handshake")
            original = peek_exact(first, 5 + int.from_bytes(header[3:], "big"))
            boundary = original.index(HOST.encode()) + offset
            start = time.perf_counter()
            if event == "reset":
                first.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("HH", 1, 0))
                first.close()
            # For timeout, leave the first socket open and completely silent.
            if mismatch:
                try:
                    result.result(timeout=14)
                except (ssl.SSLError, ConnectionError):
                    pass
                else:
                    raise AssertionError("unexpected handshake success")
                listener.settimeout(0.5)
                try:
                    extra, _ = listener.accept()
                except socket.timeout:
                    print(f"PASS {event} {version.name} unmatched condition, no retry", flush=True)
                    return
                extra.close()
                raise AssertionError("unexpected retry")
            peer, _ = listener.accept()
            elapsed = time.perf_counter() - start
            with peer:
                peer.settimeout(5)
                if event == "timeout":
                    check(9.8 <= elapsed <= 12, f"timer outside tolerance: {elapsed:.3f}s")
                else:
                    check(elapsed < 4, f"reset did not trigger promptly: {elapsed:.3f}s")
                wire = peek_exact(peer, len(original) + 5)
                expected = (header[:3] + (boundary - 5).to_bytes(2, "big") + original[5:boundary]
                            + header[:3] + (len(original) - boundary).to_bytes(2, "big")
                            + original[boundary:])
                check(wire == expected, "fallback changed handshake or used wrong boundary")
                with server.wrap_socket(peer, server_side=True) as tls:
                    tls.sendall(receive(tls, 8192))
                    negotiated = result.result(timeout=6)
                    check(negotiated == tls.version(), "TLS version mismatch")
            # The proxy records ServerHello when both halves of the tunnel close.
            time.sleep(0.1)
            warm = pool.submit(client, port, listener.getsockname()[1], cert, version)
            with listener.accept()[0] as cached:
                cached.settimeout(5)
                header = peek_exact(cached, 5)
                cut = 5 + int.from_bytes(header[3:], "big")
                data = peek_exact(cached, cut + 5)
                check(data[:3] == data[cut:cut+3], "missing cached second TLS record")
                check(data[cut-offset:cut] == HOST[:offset].encode(), "unexpected cached record cut")
                with server.wrap_socket(cached, server_side=True) as tls:
                    tls.sendall(receive(tls, 8192))
                    check(warm.result(timeout=6) == tls.version(), "cached TLS version mismatch")
            print(f"PASS {event} {negotiated} retry_ms={elapsed * 1000:.3f} "
                  f"records=2 certificate=verified echo=8192 cached_tlsrec=verified", flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("exe", type=Path)
    parser.add_argument("--event", choices=["reset", "timeout"], required=True)
    parser.add_argument("--offset", type=int, choices=range(1, len(HOST)), default=1)
    conditions = parser.add_mutually_exclusive_group()
    conditions.add_argument("--mismatch", action="store_true", help="use the opposite trigger and require no retry")
    conditions.add_argument("--specific", action="store_true", help="use only the requested trigger")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        key, cert = folder / "key.pem", folder / "cert.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", key, "-out", cert, "-days", "1", "-subj", f"/CN={HOST}",
                        "-addext", f"subjectAltName=DNS:{HOST}"], check=True, timeout=20,
                       stderr=subprocess.PIPE)
        server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server.load_cert_chain(cert, key)
        trigger = args.event if args.specific else "torst"
        if args.mismatch:
            trigger = "timeout" if args.event == "reset" else "reset"
        with proxy(args.exe.resolve(), folder, args.offset, trigger) as port:
            for version in (ssl.TLSVersion.TLSv1_2, ssl.TLSVersion.TLSv1_3):
                trial(port, cert, server, version, args.event, args.offset, args.mismatch)


if __name__ == "__main__":
    main()
