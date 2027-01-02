"""Measure UDP relay internals with --features udp-profile and verify the CID limit."""
from contextlib import contextmanager
import socket
import subprocess
import sys
import threading

from throughput import receive


@contextmanager
def session(exe, plan):
    proc = subprocess.Popen([exe, "serve", "rules.txt", "0", *plan.split()],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        port = int(proc.stdout.readline().strip().split(":")[-1])
        with socket.create_connection(("127.0.0.1", port), timeout=5) as control:
            control.sendall(bytes([5,1,0,5,3,0,1])+bytes(6))
            reply = receive(control, 12)
            assert reply[:4] == bytes([5,0,5,0])
            yield ("127.0.0.1", int.from_bytes(reply[-2:], "big")), proc, control
    finally:
        proc.terminate()
        proc.wait(timeout=5)


def report(proc, count):
    # The control socket has been closed. The relay flushes on association exit.
    rows = {}
    for _ in range(2):
        line = proc.stderr.readline().strip()
        assert line.startswith("udp-profile "), line
        data = dict(item.split("=") for item in line.split()[1:])
        assert int(data["n"]) == count, data
        rows[data["dir"]] = data
    assert set(rows) == {"up", "down"}
    return rows


def initial(cid, index):
    version = b"\xc0\0\0\0\1" if cid % 2 else b"\xd0\x6b\x33\x43\xcf"
    return version + b"\x08" + cid.to_bytes(8, "big") + bytes([0,0,68,158]) + bytes(1178) + index.to_bytes(4,"big")


def run(exe, plan, kind, rounds, burst):
    with session(exe, plan) as (relay, proc, control), socket.socket(type=socket.SOCK_DGRAM) as sender, socket.socket(type=socket.SOCK_DGRAM) as peer:
        sender.settimeout(4)
        peer.settimeout(4)
        peer.bind(("127.0.0.1",0))
        header = bytes([0,0,0,1,127,0,0,1])+peer.getsockname()[1].to_bytes(2,"big")
        reversed_ids = []
        for r in range(rounds):
            cid = r+1
            if kind == "boundary" and cid > 68:
                cid = 1  # previously observed CID
            batch = [initial(cid, r*burst+i) if kind != "plain" else bytes(1196)+(r*burst+i).to_bytes(4,"big") for i in range(burst)]
            for data in batch:
                sender.sendto(header+data,relay)
            incoming = []
            for _ in batch:
                data, source = peer.recvfrom(2048)
                incoming.append(data)
                peer.sendto(data,source)
            if incoming != batch:
                assert kind == "boundary" and incoming == batch[::-1] and r < 64, r
                reversed_ids.append(r+1)
            replies = [sender.recvfrom(2048) for _ in batch]
            assert all(source == relay and data.startswith(header) for data, source in replies)
            assert sorted(data[10:] for data, _ in replies) == batch
        # Closing TCP tears down this association without terminating the server.
        # Release it before reading the two aggregate lines.
        control.close()
        timer = threading.Timer(5, proc.terminate)
        timer.start()
        try:
            rows = report(proc, rounds*burst)
        finally:
            timer.cancel()
        assert int(rows["up"]["pairs"]) == len(reversed_ids)
        print(plan, kind, "burst", burst, "per_direction", rounds*burst,
              "p50/p95/p99 us", *[d+"="+"/".join(f"{int(rows[d][p+'_ns'])/1000:.3f}" for p in ("p50","p95","p99")) for d in ("up","down")], flush=True)
        if kind == "boundary":
            print("pairs",len(reversed_ids),"reversed at 63..68", [i for i in reversed_ids if i>=63], flush=True)


if __name__ == "__main__":
    for mode in ("direct","auto-quic","auto-udp"):
        for size in (1, 16):
            run(sys.argv[1],mode,"plain",4096//size,size)
    for mode in ("auto-quic", "auto-udp", "auto --quic-pair"):
        run(sys.argv[1],mode,"single",64,1)
        run(sys.argv[1],mode,"boundary",69,2)
