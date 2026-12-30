"""Integrity and ABI checks for a trusted, unpacked GoyDPI SDK. Python 3.9+."""
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def contract(header):
    # This intentionally only understands declarations used by our C header.
    text = re.sub(r"/\*.*?\*/|//[^\n]*", "", header, flags=re.S)
    tokens = r"[A-Za-z_]\w*|\d+|[^\s]"
    entries = {}
    for line in re.findall(r"^#define GOYDPI_CALL[^\n]*", text, re.M):
        entries.setdefault("calling convention", []).append(line.split())
    for proto in re.findall(r"^.*?GOYDPI_CALL\s+goydpi_\w+\([^;]*\);", text, re.M):
        name = re.search(r"goydpi_\w+", proto)[0]
        entries[name] = re.findall(tokens, proto)
    for fields, name in re.findall(r"typedef\s+struct\s*\{([^}]*)\}\s*(\w+)\s*;", text):
        entries[name] = re.findall(tokens, fields)
    for name, value in re.findall(r"(GOYDPI_\w+)\s*=\s*(\d+)\b", text):
        entries[name] = int(value)
    return entries


def check_header(baseline, header):
    expected, actual = contract(baseline), contract(header)
    require(sum(k.startswith("goydpi_") and isinstance(v, list) and "(" in v
                for k, v in expected.items()) == 11, "invalid ABI baseline")
    for key, value in expected.items():
        require(actual.get(key) == value, "ABI v1 changed: " + key)


def verify(root):
    manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
    require(manifest["abi"] == 1, "unsupported ABI")
    for name, expected in manifest["sha256"].items():
        require(digest(root / name) == expected, "checksum mismatch: " + name)
    check_header((root / "abi-v1.h").read_text(), (root / "include/goydpi.h").read_text())
    if manifest["platform"] == "android":
        from android_check import check_aar
        check_aar(root / "goydpi-core.aar")
    else:
        require(sys.platform == manifest["platform"], "run on the SDK target OS")
        subprocess.run([sys.executable, "-I", "abi.py", "lib"], cwd=root, check=True, timeout=90)
    print("PASS SDK", manifest["version"], manifest["platform"], manifest["revision"])


if __name__ == "__main__":
    verify(Path(__file__).resolve().parent)
