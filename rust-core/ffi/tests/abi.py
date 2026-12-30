"""Load the built library and check the C ABI against the CLI."""
import ctypes as c
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import subprocess
import sys

root = Path("target/release").resolve()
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
