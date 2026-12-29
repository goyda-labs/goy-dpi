"""Loopback process + kernel accounting, sampled under controlled backpressure."""
from contextlib import ExitStack
from statistics import median
import concurrent.futures
import ctypes as ct
import re
import socket
import subprocess
import sys
import time

import psutil
from throughput import LOCAL, receive

MIB = 1024**2


def kernel(pid, count):
    if sys.platform == "win32":
        class Info(ct.Structure):
            _fields_ = ([("cb", ct.c_ulong)] +
                        [(name, ct.c_size_t) for name in
                         "total limit peak physical available cache kernel paged nonpaged page".split()] +
                        [(name, ct.c_ulong) for name in ("handles", "processes", "threads")])
        info = Info()
        if not ct.windll.psapi.GetPerformanceInfo(ct.byref(info), ct.sizeof(info)):
            raise ct.WinError()
        return info.nonpaged * info.page
    if sys.platform == "darwin":
        data = subprocess.check_output(["netstat", "-m"], text=True)
        amount, pct = re.search(r"([0-9]+) KB allocated to network \(([0-9.]+)% in use", data).groups()
        return int(amount) * 1024 * float(pct) / 100
    if not pid:
        return 0
    data = subprocess.check_output(["ss", "-tnmpHO", "state", "established"], text=True)
    return socket_bytes(data, pid, count)


def socket_bytes(data, pid, count):
    """Refuse incomplete samples rather than counting missing fields as zero."""
    total = matched = 0
    for line in re.sub(r"\n[ \t]*skmem:", " skmem:", data).splitlines():
        if not re.search(rf"\bpid={pid},", line):
            continue
        matched += 1
        block = re.search(r"skmem:\(([^)]*)\)", line)
        values = {}
        if block:
            for field in block[1].split(","):
                entry = re.fullmatch(r"([rfwo])([0-9]+)", field.strip())
                if entry:
                    if entry[1] in values:
                        raise RuntimeError(f"duplicate ss counter {entry[1]} on socket {matched}")
                    values[entry[1]] = int(entry[2])
        missing = sorted(set("rfwo") - values.keys())
        if missing:
            raise RuntimeError(f"incomplete ss skmem on socket {matched}: missing {','.join(missing)}")
        # Exclude capacity (rb, tb) and overlapping transmit accounting (t).
        total += sum(values.values())
    if matched != 2 * count:
        raise RuntimeError(f"expected {2*count} TCP sockets, observed {matched}")
    return total


def snapshot(pid, count):
    time.sleep(.15)
    return median(kernel(pid, count) for _ in range(5))


def measure(binary, count, size):
    base = snapshot(None, count)
    with ExitStack() as stack:
        pid = port = None
        if binary:
            proxy = stack.enter_context(subprocess.Popen(
                [binary, "serve", "rules.txt", "0", "direct", "--max-sessions", "128"],
                stdout=subprocess.PIPE))
            stack.callback(proxy.kill)
            pid = proxy.pid
            port = int(proxy.stdout.readline().rsplit(b":", 1)[1])
        pairs = []
        with socket.socket() as listener:
            listener.bind((LOCAL, 0))
            listener.listen()
            listener.settimeout(10)
            target = listener.getsockname()[1]
            for i in range(count):
                c = stack.enter_context(socket.create_connection((LOCAL, port or target), timeout=10))
                if binary:
                    c.sendall(bytes([5,1,0,5,1,0,1,127,0,0,1])+target.to_bytes(2, "big"))
                    if receive(c, 12)[:6] != bytes([5,0,5,0,0,1]):
                        raise ConnectionError("CONNECT failed")
                p = stack.enter_context(listener.accept()[0])
                p.settimeout(10)
                pairs.append((c, p, bytes([i])*size))
        # Hold the receiving side still while measuring both the reference
        # and the relay. The same payload must be delivered in both runs.
        with concurrent.futures.ThreadPoolExecutor(min(count, 8)) as pool:
            sends = [pool.submit(c.sendall, data) for c, _, data in pairs]
            delta = snapshot(pid, count) - base
            rss = psutil.Process(pid).memory_info().rss if pid else 0
            for _, p, data in pairs:
                if receive(p, size) != data:
                    raise ValueError("payload mismatch")
            for future in sends:
                future.result()
        return rss, delta


if __name__ == "__main__":
    for n, size in ((128, 64), (128, 1024), (8, 2*MIB)):
        results = []
        for i in range(3):
            order = (None, sys.argv[1]) if i != 1 else (sys.argv[1], None)
            values = {exe: measure(exe, n, size) for exe in order}
            rss, pool = values[sys.argv[1]]
            net = pool - values[None][1]
            results.append((rss, net, rss+net))
        print(f"MEM {sys.platform} n={n} bytes={size} "
              + " ".join(f"{key}_MiB={median(col)/MIB:.3f}" for key, col in
                         zip(("rss","kernel_delta","combined"), zip(*results)))
              + " samples_MiB=" + ",".join(f"{v[-1]/MIB:.3f}" for v in results), flush=True)
