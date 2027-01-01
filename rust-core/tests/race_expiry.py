"""Windows x64 loopback. Default wait matches the release cache lifetime."""
from concurrent.futures import ThreadPoolExecutor
import argparse
import socket
import subprocess
import time
import tempfile
from pathlib import Path

from race_shared import connect, echo, exchange, main


def expiry(exe, listener, server, ctx):
    with tempfile.TemporaryDirectory() as tmp:
        log = Path(tmp) / "driver.log"
        with log.open("wb") as stream:
            run(exe, listener, server, ctx, log, stream)


def run(exe, listener, server, ctx, log, stream):
    proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "auto-packet-race"],
                            stdout=subprocess.PIPE, stderr=stream, text=True)
    try:
        address = proc.stdout.readline().strip()
        assert address, log.read_bytes()
        port = int(address.split(":")[-1])
        with ThreadPoolExecutor(2) as pool:
            for index, reserve in enumerate([False, False, True, False, False]):
                if index in (2, 4):
                    time.sleep(args.ttl + 0.5)
                client, peer = connect(listener, port)
                with client, peer:
                    future = pool.submit(exchange, client, ctx, index)
                    assert peer.recv(1, socket.MSG_PEEK) == b"\x16"
                    start = time.monotonic()
                    if reserve:
                        with listener.accept()[0] as backup:
                            backup.settimeout(8)
                            assert echo(backup, server) == index
                    else:
                        assert echo(peer, server, {1: 1.8, 3: 0.25}.get(index, 0)) == index
                    future.result(timeout=8)
                    print(index, "TLS verified", round(time.monotonic() - start, 3), flush=True)
                time.sleep(0.3)
                trace = log.read_bytes()
                sends = trace.count(b"packet: reordered ClientHello MidSni")
                assert sends == [0, 0, 1, 2, 2][index], (index, trace)
                print("cumulative packet sends", sends, flush=True)
    finally:
        proc.terminate()
        proc.communicate(timeout=5)
    log = log.read_text(errors="replace")
    assert "packet hook:" not in log and "incomplete send" not in log, log
    assert log.count("packet: reordered ClientHello MidSni") == 2, log
    print("expiry passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("exe")
    parser.add_argument("--ttl", type=int, default=900)
    args = parser.parse_args()
    main(args.exe, expiry)
