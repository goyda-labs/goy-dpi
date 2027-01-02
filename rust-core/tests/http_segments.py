"""Measure outgoing HTTP segments on Windows loopback with WinDivert 2.2."""
from contextlib import contextmanager
import ctypes as c
from ctypes import wintypes as w
from pathlib import Path
import socket
import sys
import threading

from throughput import proxy, receive


@contextmanager
def observe(port):
    dll = c.WinDLL(str(Path("WinDivert.dll").resolve()), use_last_error=True)
    dll.WinDivertOpen.argtypes = [c.c_char_p, c.c_int, c.c_int16, c.c_uint64]
    dll.WinDivertOpen.restype = w.HANDLE
    dll.WinDivertRecv.argtypes = [w.HANDLE, c.c_void_p, w.UINT, c.POINTER(w.UINT), c.c_void_p]
    dll.WinDivertShutdown.argtypes = [w.HANDLE, c.c_int]
    dll.WinDivertClose.argtypes = [w.HANDLE]
    filter_bytes = (
        f"loopback and ip and tcp.DstPort == {port} and tcp.PayloadLength > 0 "
        "and ip.SrcAddr == 127.0.0.1 and ip.DstAddr == 127.0.0.1"
    ).encode()
    handle = dll.WinDivertOpen(filter_bytes, 0, 0, 5)  # SNIFF | RECV_ONLY
    if handle == c.c_void_p(-1).value:
        raise c.WinError(c.get_last_error())
    rows = []
    error = []

    def collect():
        packet = c.create_string_buffer(65535)
        addr = (c.c_uint64 * 10)()
        n = w.UINT()
        while dll.WinDivertRecv(handle, packet, len(packet), c.byref(n), addr):
            raw = packet.raw[:n.value]
            ip = (raw[0] & 15) * 4
            tcp = (raw[ip + 12] >> 4) * 4
            seq = int.from_bytes(raw[ip + 4:ip + 8], "big")
            rows.append((addr[0], seq, raw[ip + tcp:]))
        if c.get_last_error() != 232:  # ERROR_NO_DATA after shutdown and drain
            error.append(c.WinError(c.get_last_error()))

    thread = threading.Thread(target=collect, daemon=True)
    thread.start()
    try:
        yield rows
    finally:
        dll.WinDivertShutdown(handle, 1)
        thread.join(3)
        dll.WinDivertClose(handle)
        assert not thread.is_alive()
        if error:
            raise error[0]


def run(exe, plan, width):
    line = b"GET /probe HTTP/1.1\r\n"
    request = line + b"Host: localhost\r\nX-Test: " + b"a" * width + b"\r\n\r\n"
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        listener.settimeout(4)
        dest = listener.getsockname()[1]
        with proxy(exe, plan) as port, observe(dest) as rows:
            with socket.create_connection(("127.0.0.1", port), timeout=4) as client:
                client.sendall(bytes([5,1,0,5,1,0,1,127,0,0,1]) + dest.to_bytes(2, "big"))
                assert receive(client, 12)[:4] == bytes([5,0,5,0])
                with listener.accept()[0] as peer:
                    peer.settimeout(4)
                    client.sendall(request)
                    assert receive(peer, len(request)) == request
    assert b"".join(payload for _, _, payload in rows) == request
    for (_, seq, data), (_, nxt, _) in zip(rows, rows[1:]):
        assert (seq + len(data)) % 2**32 == nxt
    if plan == "http:pace-head":
        assert rows[0][2] == line and len(rows) >= 2
    freq = c.c_int64()
    assert c.windll.kernel32.QueryPerformanceFrequency(c.byref(freq))
    gap = (rows[1][0] - rows[0][0]) * 1000 / freq.value if len(rows) > 1 else None
    return tuple(len(payload) for _, _, payload in rows), gap


if __name__ == "__main__":
    for width in (12, 3000):
        for plan in ("direct", "http:pace-head"):
            runs = [run(sys.argv[1], plan, width) for _ in range(5)]
            print(plan, width, runs, flush=True)
