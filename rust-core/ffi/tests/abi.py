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
