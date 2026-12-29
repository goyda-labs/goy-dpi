"""Round-trip the Python schema through the native CLI without modifying the source."""
from pathlib import Path
import subprocess
import sys
import tempfile

exe = Path(sys.argv[1]).resolve()

def run(*args, fail=False, data=b""):
    result = subprocess.run(args,input=data,capture_output=True,timeout=15)
    if (result.returncode != 0) != fail:
        raise RuntimeError(result.stderr.decode(errors="replace"))
    return result.stdout.splitlines()

with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    store = root / "native"
    py = [sys.executable, "catalog.py", "--dir", root]
    run(*py, "import", "examples.txt")
    old = (root/"catalog.json").read_bytes()
    run(*py, "migrate", exe, store)
    expected = [b"split:1 refs=2",b"split:2 refs=1",b"split:3,7 refs=3",b"split:5 refs=1"]
    assert run(exe,"catalog-list",store) == expected
    assert (root/"catalog.json").read_bytes() == old
    active = store/"catalog.v1"
    original = active.read_bytes()
    for data in [b"",b"split:1\tbad\t1\t1\tx\n",b"split:0\ttpws\t1\t1\tx\n"]:
        run(exe,"catalog-import",store,fail=True,data=data)
        assert active.read_bytes() == original
    for _ in range(2):
        run(exe,"catalog-build",store,"tests/catalog_fixture.md")
    assert (store/"previous.v1").read_bytes() == original
    current = active.read_bytes()
    run(exe,"catalog-rollback",store)
    assert active.read_bytes() == original
    run(exe,"catalog-rollback",store)
    assert active.read_bytes() == current
    active.write_bytes(current.replace(b"split:1",b"split:2"))
    run(exe,"catalog-list",store,fail=True)
    run(exe,"catalog-rollback",store)
    assert active.read_bytes() == original
    assert run(exe,"catalog-list",store) == expected
    print("PASS: schema 1 migration, validation, repeated save, rollback and corruption recovery")
