"""Loopback Windows, WinDivert. Observe the next request after cancellation."""
from contextlib import ExitStack
from pathlib import Path
import socket
import ssl
import subprocess
import sys
import tempfile
import time

from race_after_reply import first_flight
from race_shared import abort, connect, main
from throughput import receive


def exercise(exe, listener, server, ctx):
    ctx.minimum_version = server.minimum_version = ssl.TLSVersion.TLSv1_3
    for phase in ("before", "reserve", "serverhello"):
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            path = Path(tmp) / "trace"
            logs = stack.enter_context(path.open("wb"))
            proc = subprocess.Popen([exe, "serve", "rules.txt", "0", "disorder:1/reset/tlsrec:3+s"],
                                    stdout=subprocess.PIPE, stderr=logs, text=True)
            stack.callback(proc.wait, 5)
            stack.callback(proc.terminate)
            port = int(proc.stdout.readline().strip().split(":")[-1])
            client, peer = connect(listener, port)
            stack.callback(client.close)
            stack.callback(peer.close)
            hello = first_flight(ctx)
            client.sendall(hello)
            assert receive(peer, len(hello)) == hello
            if phase == "before":
                abort(client)
                time.sleep(0.1)
                abort(peer)
            else:
                abort(peer)
                reserve = stack.enter_context(listener.accept()[0])
                reserve.settimeout(5)
                wire = receive(reserve, len(hello) + 5)
                cut = 5 + int.from_bytes(wire[3:5], "big")
                assert cut == hello.index(b"localhost") + 3
                assert wire[5:cut] + wire[cut+5:] == hello[5:]
                if phase == "serverhello":
                    flight = first_flight(server, hello)
                    end = 5 + int.from_bytes(flight[3:5], "big")
                    assert flight[5] == 2
                    reserve.sendall(flight[:end])
                    assert receive(client, end) == flight[:end]
                abort(client)
                reserve.close()
            time.sleep(0.4)
            probe, target = connect(listener, port)
            with probe, target:
                probe.sendall(hello)
                assert receive(target, len(hello)) == hello, phase
            time.sleep(0.2)
            trace = path.read_bytes()
            assert trace.count(b"packet: reordered ClientHello FirstByte") == 2, trace
            print("PASS cancellation", phase, flush=True)


if __name__ == "__main__":
    main(sys.argv[1], exercise)
