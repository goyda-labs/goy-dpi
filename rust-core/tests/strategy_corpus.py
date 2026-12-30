"""Audit input as data only. Never invoke a launcher or install a profile."""
import argparse
import ctypes as c
import sys
from collections import Counter
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import urllib.request


def archived(source):
    url = "https://raw.githubusercontent.com/{repo}/{revision}/{path}".format(**source)
    with urllib.request.urlopen(url, timeout=30) as response:
        raw = response.read(4_000_001)
    blob = hashlib.sha1(f"blob {len(raw)}\0".encode() + raw).hexdigest()
    if blob != source["blob"]:
        raise ValueError(f"source changed: {url}")
    lines = raw.decode("utf-8-sig").splitlines()
    for number in source["lines"]:
        end = number
        command = lines[number - 1].strip()
        while command.endswith(("\\", "^")):
            command = command[:-1].rstrip() + " " + lines[end].strip()
            end += 1
        yield number, command


def measure(exe, path, command):
    def run(*args):
        return subprocess.run([exe, *args], capture_output=True, timeout=15)

    def report(mode):
        result = run(mode, path)
        result.check_returncode()
        return json.loads(result.stdout)

    path.write_text(command + "\n", encoding="utf-8")
    fragments = report("compatibility")["total"]["accepted"]
    row, = report("strategy-audit")["rows"]
    preview = run("strategy-preview", "443", command)
    if preview.returncode == 0:
        selected = json.loads(preview.stdout)["selected"]
    elif preview.returncode == 1 and preview.stderr.startswith(b"Error:"):
        selected = "rejected"
    else:
        raise AssertionError(f"unexpected preview failure {preview.returncode}")
    return dict(fragments=fragments, status=row["status"], reasons=row["reasons"],
                preview443=selected)


def check_ffi(exe, command, rejected):
    filename = {"darwin": "libgoydpi_ffi.dylib", "linux": "libgoydpi_ffi.so",
                "win32": "goydpi_ffi.dll"}[sys.platform]
    coverage = c.CDLL(str(exe.with_name(filename))).goydpi_v1_preview_coverage
    coverage.argtypes = [c.c_char_p, c.c_size_t, c.c_void_p, c.c_size_t]
    coverage.restype = c.c_size_t
    data = command.encode()
    size = coverage(data, len(data), None, 0)
    result = subprocess.run([exe, "preview-coverage", command], capture_output=True, timeout=15)
    if rejected:
        if size or result.returncode != 1 or not result.stderr.startswith(b"Error:"):
            raise AssertionError("coverage accepted rejected input or crashed")
        return
    result.check_returncode()
    expected = result.stdout.rstrip(b"\r\n")
    if size != len(expected) or not size:
        raise AssertionError("coverage size mismatch")
    buf = c.create_string_buffer(size)
    if coverage(data, len(data), buf, size) != size or buf.raw != expected:
        raise AssertionError("coverage differs between CLI and ABI")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("exe", type=Path)
    parser.add_argument("--archive", action="store_true", help="fetch pinned source files")
    parser.add_argument("--ffi", action="store_true", help="compare coverage with sibling library")
    args = parser.parse_args()
    corpus = json.loads(Path(__file__).with_name("strategy_cases.json").read_text(encoding="utf-8"))
    with tempfile.TemporaryDirectory() as tmp:
        for group in (["local", "archive"] if args.archive else ["local"]):
            counts = Counter()
            for source in corpus[group]:
                cases = archived(source) if group == "archive" else enumerate(source["commands"], 1)
                for (line, command), expected in zip(cases, source["expected"], strict=True):
                    actual = measure(args.exe.resolve(), Path(tmp)/"case.txt", command)
                    if actual != expected:
                        raise AssertionError(f"{source['path']}:{line} expected {expected}, got {actual}")
                    if args.ffi:
                        check_ffi(args.exe.resolve(), command, actual["preview443"] == "rejected")
                    counts["commands"] += 1
                    counts["with_fragments"] += int(actual["fragments"] > 0)
                    counts["single"] += int(actual["status"] == "single")
                    counts["preview"] += int(actual["preview443"] != "rejected")
            if counts["commands"] != {"archive": 21, "local": 8}[group]:
                raise AssertionError(f"incomplete {group} corpus")
            print(group, dict(counts), "execution=untested")


if __name__ == "__main__":
    main()
