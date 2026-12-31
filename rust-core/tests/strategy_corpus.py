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
                preview443=selected, **({"stages": row["stages"]} if "stages" in row else {}))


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


def check_conditions(exe, root, ffi):
    def run(*args, reject=False):
        result = subprocess.run([exe, *args], capture_output=True, timeout=15)
        if reject:
            if result.returncode != 1 or result.stdout:
                raise AssertionError(f"unexpected result for {args[0]}")
        else:
            result.check_returncode()
        return result.stdout.strip()

    source = root / "input.txt"
    db = root / "db"
    source.write_text("ciadpi -s1\n", encoding="utf-8")
    run("catalog-build-strict", db, source)
    initial = run("catalog-list", db)
    rows = Path(__file__).with_name("conditional.tsv").read_text(encoding="utf-8").splitlines()
    if len(rows) != 8:
        raise AssertionError("incomplete conditional corpus")
    for line in rows:
        command, port, expected = line.split("\t")
        rejected = expected == "reject"
        if ffi:
            check_ffi(exe, command, rejected)
        source.write_text(command + "\n", encoding="utf-8")
        run("catalog-build-strict", db, source, reject=True)
        if run("catalog-list", db) != initial:
            raise AssertionError("conditional import changed active plans")
        before = (db / "preview.v1").read_bytes() if rejected else None
        run("preview-save", db, command, reject=rejected)
        report = run("strategy-preview", port, command, reject=rejected)
        if rejected:
            if (db / "preview.v1").read_bytes() != before:
                raise AssertionError("invalid command changed snapshot")
        elif report != expected.encode() or run("preview-load", db, port) != report:
            raise AssertionError(f"unexpected selection on port {port}")
    print("PASS: 8 conditional cases, priority, snapshots and strict catalog isolation")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("exe", type=Path)
    parser.add_argument("--archive", action="store_true", help="fetch pinned source files")
    parser.add_argument("--ffi", action="store_true", help="compare coverage with sibling library")
    args = parser.parse_args()
    corpus = json.loads(Path(__file__).with_name("strategy_cases.json").read_text(encoding="utf-8"))
    with tempfile.TemporaryDirectory() as tmp:
        check_conditions(args.exe.resolve(), Path(tmp), args.ffi)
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
                    counts["staged_diagnostics"] += int("stages" in actual)
                    counts["single"] += int(actual["status"] == "single")
                    counts["preview"] += int(actual["preview443"] != "rejected")
            if counts["commands"] != {"archive": 21, "local": 8}[group]:
                raise AssertionError(f"incomplete {group} corpus")
            print(group, dict(counts), "execution=untested")


if __name__ == "__main__":
    main()
