"""Open-loop CPU and latency. Values are p50/p95/p99 in microseconds."""
import subprocess
import sys
import psutil


def cycles(pid):
    if sys.platform != "win32":
        return None
    import ctypes as c
    from ctypes import wintypes as w
    kernel = c.WinDLL("kernel32", use_last_error=True)
    kernel.OpenProcess.argtypes = [w.DWORD, w.BOOL, w.DWORD]
    kernel.OpenProcess.restype = w.HANDLE
    kernel.QueryProcessCycleTime.argtypes = [w.HANDLE, c.POINTER(c.c_ulonglong)]
    kernel.CloseHandle.argtypes = [w.HANDLE]
    handle = kernel.OpenProcess(0x1000, False, pid)
    if not handle:
        raise c.WinError(c.get_last_error())
    try:
        value = c.c_ulonglong()
        if not kernel.QueryProcessCycleTime(handle, c.byref(value)):
            raise c.WinError(c.get_last_error())
        return value.value
    finally:
        kernel.CloseHandle(handle)


def cpu(p):
    t = p.cpu_times()
    return t.user + t.system


def trial(exe, generator, mode, rate, burst):
    core = subprocess.Popen([exe,"serve","rules.txt","0",mode], stdout=subprocess.PIPE, text=True)
    try:
        port = core.stdout.readline().strip().split(":")[-1]
        process = psutil.Process(core.pid)
        with subprocess.Popen([generator, port, str(rate), "5", str(burst)], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, text=True) as load:
            assert load.stdout.readline().strip() == "ready"
            first = cycles(core.pid)
            before = cpu(process)
            load.stdin.write("x")
            load.stdin.flush()
            label, duration = load.stdout.readline().split()
            consumed = cpu(process)-before
            last = cycles(core.pid)
            work = "" if first is None else f"cycles/echo={(last-first)/(5*rate):.0f}"
            assert label == "sent"
            summary = load.stdout.readline().strip()
            assert load.wait(timeout=5) == 0
            print(mode, rate, burst, f"CPU={100*consumed/float(duration):.2f}% seconds={duration}", work, summary, flush=True)
    finally:
        core.terminate()
        core.wait(timeout=5)


if __name__ == "__main__":
    for pps, size in [(8003,1),(32016,16)]:
        for plan in ["auto-quic","auto-udp","auto-udp","auto-quic"]:
            trial(sys.argv[1], sys.argv[2], plan, pps, size)
