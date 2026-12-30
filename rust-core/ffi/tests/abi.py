"""Load the built library and check the C ABI against the CLI."""
import ctypes as c
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import subprocess
import sys

root = Path(sys.argv[1] if len(sys.argv) > 1 else "target/release").resolve()
name = {"linux":"libgoydpi_ffi.so","darwin":"libgoydpi_ffi.dylib","win32":"goydpi_ffi.dll"}[sys.platform]
cli = root / ("goydpi-core.exe" if sys.platform=="win32" else "goydpi-core")
lib = c.CDLL(str(root / name))
lib.goydpi_abi_version.restype = c.c_uint32
assert lib.goydpi_abi_version() == 1
for fn in [lib.goydpi_v1_version, lib.goydpi_v1_capabilities]:
    fn.argtypes = []
    fn.restype = c.c_char_p
check = lib.goydpi_v1_validate_profile
check.argtypes = [c.c_char_p,c.c_size_t]
check.restype = c.c_int32
assert b"GoyDPI Core "+lib.goydpi_v1_version() == subprocess.check_output([cli,"--version"]).strip()
expected = json.loads(subprocess.check_output([cli,"capabilities"]))
valid = Path("example.profile").read_bytes()
def trial(_):
    assert json.loads(lib.goydpi_v1_capabilities()) == expected
    assert check(valid,len(valid)) == 0
with ThreadPoolExecutor(8) as pool:
    list(pool.map(trial,range(512)))
for data, code in [(None,1),(b"",4),(b" "*16385,2),(bytes([255]),3),
                   (valid+b"\x00",4),(valid.replace(b"direct",b"packet"),
                   0 if expected["plans"]["packet"]=="driver_unverified" else 5)]:
    assert check(data,len(data or b"")) == code
print("PASS: ABI v1, CLI parity, 512 threaded calls and error codes")

import socket

start = lib.goydpi_v1_start
start.argtypes = check.argtypes
start.restype = c.c_int32
stop, status, port = lib.goydpi_v1_stop, lib.goydpi_v1_status, lib.goydpi_v1_port
for fn in (stop, status, port):
    fn.argtypes = []
    fn.restype = c.c_uint16 if fn is port else c.c_int32

def launch(number):
    data = valid.replace(b"10808", str(number).encode())
    return start(data, len(data))

assert start(None, 0) == 1 and start(b"", 0) == 4
with socket.socket() as busy:
    busy.bind(("127.0.0.1", 0))
    busy.listen()
    assert launch(busy.getsockname()[1]) == 7
assert status() == port() == stop() == 0
try:
    with ThreadPoolExecutor(8) as pool:
        assert sorted(pool.map(launch, [0]*8)) == [0] + [6]*7
    number = port()
    assert status() == 1 and number > 0
    with socket.create_connection(("127.0.0.1", number), timeout=3) as client:
        client.sendall(bytes([5, 1, 0]))
        with client.makefile("rb") as reader:
            assert reader.read(2) == bytes([5, 0])
            assert stop() == 0
            try:
                assert reader.read(1) == b""
            except ConnectionResetError:
                pass
    for _ in range(5):
        assert launch(number) == 0 and port() == number
        assert stop() == 0 and status() == port() == 0
finally:
    assert stop() == 0
print("PASS: busy port, concurrent start, SOCKS handshake, shutdown and restart")

import time

class Stats(c.Structure):
    _fields_ = [(key, c.c_uint64) for key in
                "admitted active rejected_limit tcp_up tcp_down udp_up udp_down".split()]

snapshot = lib.goydpi_v1_stats
snapshot.argtypes = [c.POINTER(Stats)]
snapshot.restype = c.c_int32

def expect_stats(*expected):
    deadline = time.monotonic() + 3
    data = Stats()
    while True:
        assert snapshot(c.byref(data)) == 0
        actual = tuple(getattr(data, key) for key, _ in data._fields_)
        if actual == expected:
            return
        assert time.monotonic() < deadline, (actual, expected)
        time.sleep(0.01)

def receive(sock, size):
    data = bytearray()
    while len(data) < size:
        part = sock.recv(size - len(data))
        assert part
        data.extend(part)
    return data

def request(sock, command, target):
    sock.sendall(bytes([5, 1, 0]))
    assert receive(sock, 2) == bytes([5, 0])
    sock.sendall(bytes([5, command, 0, 1, 127, 0, 0, 1]) + target.to_bytes(2, "big"))
    response = receive(sock, 10)
    assert response[:4] == bytes([5, 0, 0, 1])
    return int.from_bytes(response[-2:], "big")

assert snapshot(None) == 1
assert snapshot(c.byref(Stats())) == 10
profile = valid.replace(b"10808", b"0").replace(b"max_sessions=64", b"max_sessions=1")
assert start(profile, len(profile)) == 0
host = "127.0.0.1"
proxy = (host, port())
try:
    expect_stats(0, 0, 0, 0, 0, 0, 0)
    with socket.socket() as listener, socket.create_connection(proxy, 3) as client:
        listener.bind((host, 0))
        listener.listen()
        listener.settimeout(3)
        request(client, 1, listener.getsockname()[1])
        with listener.accept()[0] as peer:
            peer.settimeout(3)
            with socket.create_connection(proxy, 3):
                expect_stats(1, 1, 1, 0, 0, 0, 0)
            client.sendall(b"x"*8193)
            assert receive(peer, 8193) == b"x"*8193
            peer.sendall(b"reply")
            assert receive(client, 5) == b"reply"
            expect_stats(1, 1, 1, 8193, 5, 0, 0)
    expect_stats(1, 0, 1, 8193, 5, 0, 0)
    with socket.create_connection(proxy, 3) as control, socket.socket(
            type=socket.SOCK_DGRAM) as sender, socket.socket(type=socket.SOCK_DGRAM) as peer:
        peer.settimeout(3)
        sender.settimeout(3)
        peer.bind((host, 0))
        relay = request(control, 3, 0)
        header = bytes([0, 0, 0, 1, 127, 0, 0, 1]) + peer.getsockname()[1].to_bytes(2, "big")
        sender.sendto(header + b"ping", (host, relay))
        payload, address = peer.recvfrom(1024)
        assert payload == b"ping"
        peer.sendto(b"ok", address)
        assert sender.recv(1024) == header + b"ok"
        expect_stats(2, 1, 1, 8193, 5, 4, 2)
finally:
    assert stop() == 0
assert launch(0) == 0
try:
    expect_stats(0, 0, 0, 0, 0, 0, 0)
finally:
    assert stop() == 0
print("PASS: live TCP/UDP payload counters, limit rejection, cleanup and reset")

class Event(c.Structure):
    _fields_ = [("sequence", c.c_uint64), ("session_id", c.c_uint64),
                ("kind", c.c_uint32), ("code", c.c_uint32)]

poll = lib.goydpi_v1_poll_event
poll.argtypes = [c.POINTER(Event)]
poll.restype = c.c_int32

def expect_event(sequence, session, kind, code=0):
    record = Event()
    deadline = time.monotonic() + 3
    while True:
        rc = poll(c.byref(record))
        if rc == 0:
            break
        assert rc in (11, 12) and time.monotonic() < deadline, (rc, sequence)
        time.sleep(0.005)
    actual = (record.sequence, record.session_id, record.kind, record.code)
    assert actual == (sequence, session, kind, code), actual

sentinel = Event(99, 98, 97, 96)
assert poll(None) == 1
assert poll(c.byref(sentinel)) == 10 and sentinel.sequence == 99
assert start(profile, len(profile)) == 0
try:
    proxy = (host, port())
    expect_event(1, 0, 1)
    assert poll(c.byref(sentinel)) == 11 and sentinel.sequence == 99
    with socket.create_connection(proxy, 3) as client:
        expect_event(2, 1, 2)
        with socket.create_connection(proxy, 3):
            expect_event(3, 0, 4)
        client.sendall(bytes([5, 1, 2]))
        assert receive(client, 2) == bytes([5, 255])
        expect_event(4, 1, 5)
        expect_event(5, 1, 3)
    with socket.create_connection(proxy, 3) as client:
        client.sendall(bytes([4, 0]))
        expect_event(6, 2, 2)
        expect_event(7, 2, 7, 1)
        expect_event(8, 2, 3)
    with socket.create_connection(proxy, 3) as client:
        client.sendall(bytes([5, 1, 0]))
        assert receive(client, 2) == bytes([5, 0])
        client.sendall(bytes([5, 1, 0, 1, 127, 0, 0, 1]) + port().to_bytes(2, "big"))
        assert receive(client, 10)[1] == 2
        expect_event(9, 3, 2)
        expect_event(10, 3, 6, 2)
        expect_event(11, 3, 3)
    with socket.create_connection(proxy, 3):
        expect_stats(4, 1, 1, 0, 0, 0, 0)
finally:
    assert stop() == 0
assert launch(0) == 0
try:
    expect_event(1, 0, 1)
    assert poll(c.byref(sentinel)) == 11
finally:
    assert stop() == 0
print("PASS: ordered events, limit, negotiation, session and connect errors, restart")

reload_profile = lib.goydpi_v1_reload
reload_profile.argtypes = check.argtypes
reload_profile.restype = c.c_int32

def apply_profile(data):
    return reload_profile(data, len(data))

assert reload_profile(None, 0) == 1
assert apply_profile(profile) == 10
assert start(profile, len(profile)) == 0
try:
    proxy = (host, port())
    expanded = profile.replace(b"max_sessions=1", b"max_sessions=2").replace(
        b"direct", b"split:1").replace(b"false", b"true")
    with socket.socket() as listener, socket.create_connection(proxy, 3) as first:
        listener.bind((host, 0))
        listener.listen()
        listener.settimeout(3)
        target = listener.getsockname()[1]
        request(first, 1, target)
        with listener.accept()[0] as peer:
            peer.settimeout(3)
            first.sendall(b"before")
            assert receive(peer, 6) == b"before"
            expect_event(1, 0, 1)
            expect_event(2, 1, 2)
            assert apply_profile(expanded + b"\x00") == 4
            assert apply_profile(expanded.replace(b"port=0", b"port=1")) == 13
            assert poll(c.byref(sentinel)) == 11
            with socket.create_connection(proxy, 3):
                expect_event(3, 0, 4)
            assert apply_profile(expanded) == 0
            expect_event(4, 0, 9)
            assert port() == proxy[1]
            with socket.create_connection(proxy, 3) as second:
                request(second, 1, target)
                with listener.accept()[0] as other:
                    other.settimeout(3)
                    expect_event(5, 2, 2)
                    explicit = profile.replace(b"port=0", f"port={port()}".encode())
                    assert apply_profile(explicit) == 0
                    expect_event(6, 0, 9)
                    with socket.create_connection(proxy, 3):
                        expect_event(7, 0, 4)
                    first.sendall(b"after")
                    assert receive(peer, 5) == b"after"
                    second.sendall(b"second")
                    assert receive(other, 6) == b"second"
                    expect_stats(2, 2, 2, 17, 0, 0, 0)
finally:
    assert stop() == 0
print("PASS: live reload, rejection rollback, port, session limits and continuity")

get_sites = lib.goydpi_v1_check_sites_get
get_sites.argtypes = [c.c_void_p, c.c_size_t]
get_sites.restype = c.c_size_t
set_sites = lib.goydpi_v1_check_sites_set
set_sites.argtypes = check.argtypes
set_sites.restype = c.c_int32
reset_sites = lib.goydpi_v1_check_sites_reset
reset_sites.argtypes = []
reset_sites.restype = c.c_int32

def sites_text():
    size = get_sites(None, 0)
    assert 0 < size <= 16384
    buffer = c.create_string_buffer(size)
    assert get_sites(buffer, size) == size
    return buffer.raw

defaults = sites_text()
assert b"youtube.com" in defaults and b"discord.com" in defaults
tiny = c.create_string_buffer(b"X")
assert get_sites(tiny, 1) == len(defaults) and tiny.raw == b"X\x00"
custom = "Мой сайт https://example.org/".encode()
assert set_sites(custom, len(custom)) == 0 and sites_text() == custom
assert set_sites(b"bad", 3) == 14 and sites_text() == custom
assert set_sites(None, 0) == 1 and set_sites(b"\xff", 1) == 3
assert reset_sites() == 0 and sites_text() == defaults
print("PASS: check sites default, override, rollback, reset")

coverage = lib.goydpi_v1_preview_coverage
coverage.argtypes = [c.c_char_p, c.c_size_t, c.c_void_p, c.c_size_t]
coverage.restype = c.c_size_t
commands = [
    b"--filter-tcp=~1-65535 --lua-desync=multisplit:pos=1",
    b"--lua-desync=multisplit:pos=1 --new --lua-desync=multisplit:pos=2",
    b"--filter-tcp=1-3 --dpi-desync=multisplit --dpi-desync-split-pos=1 "
    b"--new --filter-tcp=2-4 --dpi-desync=multisplit --dpi-desync-split-pos=2",
]
reports = [subprocess.check_output([cli, "preview-coverage", cmd.decode()]).rstrip(b"\r\n")
           for cmd in commands]
def verify_coverage(i):
    data, expected_json = commands[i % len(commands)], reports[i % len(commands)]
    n = coverage(data, len(data), None, 0)
    assert n == len(expected_json)
    buf = c.create_string_buffer(b"!" * (n + 1), n + 1)
    assert coverage(data, len(data), buf, n-1) == n and buf.raw == b"!" * (n+1)
    assert coverage(data, len(data), buf, n) == n and buf.raw == expected_json + b"!"
with ThreadPoolExecutor(8) as pool:
    list(pool.map(verify_coverage, range(96)))
for data in (None, b"", b"\xff", b" " * 16385, commands[0] + b" --new", commands[0]+b"\0"):
    buf = c.create_string_buffer(b"sentinel")
    assert coverage(data, len(data or b""), buf, len(buf)) == 0 and buf.value == b"sentinel"
print("PASS: preview coverage, exact CLI JSON, concurrent calls and untouched buffers")
