"""Synthetic GitHub responses, real native import/list/rollback."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import catalog


def tree(payload, revision):
    header = f"blob {len(payload)}".encode() + bytes([0])
    blob = hashlib.sha1(header + payload, usedforsecurity=False).hexdigest()
    return catalog.encode(dict(sha=revision*40, tree=[
        dict(type="blob", path="README.md", size=len(payload), sha=blob)]))


def main(binary):
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        native = root / "native"
        active = native / "catalog.v1"
        sources = ["byedpi", "zapret"]
        a, b = b"--split 1", b"--split-pos=2"
        ta, tb = tree(a,"a"), tree(b,"b")
        with patch.object(catalog,"get",side_effect=[ta,a,tb,b]):
            catalog.sync(root,sources,binary)
        original = active.read_bytes()
        assert b"byedpi@" + b"a"*40 in original
        assert not (root/"catalog.json").exists()
        with patch.object(catalog,"get",side_effect=[ta,tb]) as get:
            catalog.sync(root,sources,binary)
            assert get.call_count == 2
        assert not (native/"previous.v1").exists()
        c = b"--split 3"
        tc = tree(c,"c")
        for destination in (binary,None):
            with patch.object(catalog,"get",side_effect=[tc,c,OSError("offline")]):
                try:
                    catalog.sync(root,sources,destination)
                except ValueError as exc:
                    assert "offline" in str(exc)
                else:
                    raise AssertionError("partial sync reported success")
            assert active.read_bytes() == original
            assert not (root/"catalog.json").exists()
            (root/"byedpi.cache").write_bytes(b"broken")
        with patch.object(catalog,"get",side_effect=[tc,c,tb]):
            catalog.sync(root,sources,binary)
        assert b"split:3" in active.read_bytes()
        subprocess.run([binary,"catalog-rollback",native],check=True,timeout=10)
        assert active.read_bytes() == original
        print("PASS: native sync, revision cache, partial failures, cache repair and rollback")


if __name__ == "__main__":
    main(Path(sys.argv[1]).resolve())
