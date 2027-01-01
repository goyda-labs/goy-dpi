"""Golden counts for local fixtures. Never execute input files."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile

exe = Path(sys.argv[1]).resolve()


def report(*files):
    raw = subprocess.check_output([exe, "compatibility", *files], timeout=15)
    result = json.loads(raw)
    assert result["schema"] == 1 and result["scope"] == "fragments"
    assert len(result["sources"]) == len(files)
    for i, source in enumerate(result["sources"]):
        assert source["source"] == i + 1
        assert source["bytes"] == Path(files[i]).stat().st_size
    for counts in [result["total"]] + [s["counts"] for s in result["sources"]]:
        assert counts["accepted"] == sum(counts["formats"].values())
        assert counts["rejected"] == sum(counts["reasons"].values())
        assert counts["duplicates"] == counts["accepted"] - counts["unique"]
    return result


a, b = "examples.txt", "tests/catalog_fixture.md"
mixed = report(a, b)
assert mixed["total"] == dict(accepted=10, rejected=3, unique=4, duplicates=6,
    formats=dict(byedpi=5, tpws=3, zapret=1, zapret2=1),
    reasons=dict(out_of_range=1, unsupported_options=2))
assert report(b, a)["total"] == mixed["total"]
for i, path in enumerate([a,b]):
    assert report(path)["total"] == mixed["sources"][i]["counts"]
many = report(*([a]*64))
assert many["total"]["unique"] == 4 and many["total"]["accepted"] == 448
assert many["sources"][-1]["counts"]["unique"] == 4
with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp)/"private-source.txt"
    path.write_text("# ignored\n", encoding="utf-8")
    assert report(path)["total"]["accepted"] == 0
    path.write_text("ciadpi\n-s\n-s0\n--split-pos=host\nsecret-value\n", encoding="utf-8")
    result = report(path)
    assert result["total"]["reasons"] == dict(empty=1,missing_position=1,
        out_of_range=1,invalid_positions=1,unsupported_options=1)
    assert "private-source" not in str(result) and "secret-value" not in str(result)
print("PASS: compatibility counts, source order, 64 sources, rejection codes and redaction")

with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp)/"private-source.txt"
    db = Path(tmp)/"catalog"
    path.write_text("ciadpi -s1\n--split-pos=1\n-s2 --new bad\n-s3 --new -s4\n"
                    "nfqws -s5\n-s6 --new\nsecret-value\n--split 7 ^\n --split 9\n", encoding="utf-8")
    def cli(*args):
        return subprocess.check_output([exe, *args], timeout=15, text=True)
    data = json.loads(cli("strategy-audit", path))
    assert data["scope"] == "commands" and data["schema"] == 1
    assert data["commands"] == 8 and data["unique_plans"] == 2
    assert data["counts"] == dict(single=3, partial=1, multiple=1, malformed=1,
                                unsupported=1, dialect_mismatch=1)
    assert data["rows"][2] == dict(source=1, line=3, status="partial", blocks=2, matched=1,
                                   reasons=["multiple_blocks", "unsupported_options"])
    assert data["rows"][-1]["line"] == 8
    assert "private-source" not in str(data) and "secret-value" not in str(data)
    cli("catalog-build-strict", db, path)
    before = cli("catalog-list", db)
    assert "split:1 refs=2" in before and "split:7,9 refs=1" in before, before
    assert before.count("refs=") == 2
    path.write_text("-s2 --new bad\n", encoding="utf-8")
    for source in (path, b):
        assert subprocess.run([exe, "catalog-build-strict", db, source],
                              capture_output=True, timeout=15).returncode != 0
        assert cli("catalog-list", db) == before
print("PASS: whole commands, strict deduplication and preservation on rejection")

with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp)/"inputs.txt"
    path.write_text(r"""./ciadpi -s1
/usr/bin/tpws --split-pos=1
"C:\bin\winws.exe" --dpi-desync=multisplit --dpi-desync-split-pos=1
.\winws2.exe --lua-desync=multisplit:pos=1
start ciadpi -s1
$PRIVATE/ciadpi -s1
./-s1
/bin/nfqws -s1
--filter-tcp=443 --hostlist=PRIVATE --lua-init=PRIVATE --lua-desync=unknown
--qnum=1 --debug --dpi-desync=unknown
--auto=unknown --fake 1
-s0
""", encoding="utf-8")
    result = json.loads(cli("strategy-audit", path))
    assert result["counts"] == dict(single=4, unsupported=7, dialect_mismatch=1)
    assert result["unique_plans"] == 1
    assert "PRIVATE" not in str(result)
    assert result["reasons"] == dict(shell_wrapper=1, unsupported_options=6,
        dialect_mismatch=1, traffic_selection=1, lua_setup=1, lua_action=1,
        runtime_options=1, desync_action=1, additional_actions=1, out_of_range=1)
    for code, count in result["reasons"].items():
        assert sum(code in r["reasons"] for r in result["rows"]) == count
    cli("catalog-build-strict", Path(tmp)/"db", path)
    assert "split:1 refs=4" in cli("catalog-list", Path(tmp)/"db")
print("PASS: launcher paths, four dialects, diagnostic counts and redaction")

action = "--dpi-desync=multisplit --dpi-desync-split-pos="
command = f"nfqws --filter-tcp=10-20 {action}1 --new --filter-tcp=20,30 {action}2"
def preview(port):
    return json.loads(cli("strategy-preview", str(port), command))
assert preview(20) == dict(schema=1, scope="tcp_preview",
                           selected=dict(block=1, plan="split:1"), other_matches=[2])
assert preview(30)["selected"] == dict(block=2, plan="split:2")
assert preview(31)["selected"] is None
for port, tail in [("0", ""), ("65536", ""), ("10", " --new --PRIVATE")]:
    rejected = subprocess.run([exe, "strategy-preview", port, command + tail],
                              capture_output=True, timeout=15)
    assert rejected.returncode and not rejected.stdout and b"PRIVATE" not in rejected.stderr
with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp)/"conditional.txt"
    path.write_text(command, encoding="utf-8")
    assert json.loads(cli("strategy-audit", path))["unique_plans"] == 0
print("PASS: ordered TCP preview, no partial result or unconditional import")

with tempfile.TemporaryDirectory() as tmp:
    db = Path(tmp)
    current = db/"preview.v1"
    previous = db/"preview.previous.v1"
    cli("catalog-build", db, "examples.txt")
    catalog = (db/"catalog.v1").read_bytes()
    cli("preview-save", db, "/PRIVATE/bin/" + command)
    original = current.read_bytes()
    assert b"PRIVATE" not in original
    for port in [1, 10, 19, 20, 21, 30, 31, 65535]:
        assert json.loads(cli("preview-load", db, str(port))) == preview(port)

    def refuse(*args):
        p = subprocess.run([exe, *args], capture_output=True, timeout=15)
        assert p.returncode and not p.stdout, p

    refuse("preview-save", db, command + " --new --unknown")
    assert current.read_bytes() == original and not previous.exists()
    alternate = "--lua-desync=multisplit:pos=3"
    lock = db/".catalog.lock"
    lock.touch()
    refuse("preview-save", db, alternate)
    lock.unlink()
    cli("preview-save", db, alternate)
    cli("preview-save", db, "  nfqws2  " + alternate)
    assert previous.read_bytes() == original
    assert json.loads(cli("preview-load", db, "20"))["selected"]["plan"] == "split:3"
    cli("preview-rollback", db)
    assert current.read_bytes() == original
    damaged = original.replace(b"10-20", b"10-21")
    assert damaged != original
    current.write_bytes(damaged)
    refuse("preview-load", db, "20")
    refuse("preview-save", db, alternate)
    cli("preview-rollback", db)
    assert json.loads(cli("preview-load", db, "20"))["selected"]["plan"] == "split:3"
    previous.write_bytes(damaged)
    refuse("preview-rollback", db)
    assert (db/"catalog.v1").read_bytes() == catalog
    assert not lock.exists()
print("PASS: preview persistence, integrity, locking, rollback and catalog isolation")

# Independent expectations for overlap, exclusion and the catch-all profile.
with tempfile.TemporaryDirectory() as tmp:
    for prefix in [action, "--lua-desync=multisplit:pos="]:
        rules = f"--filter-tcp=~10-20,15 {prefix}1 --new --filter-tcp=* {prefix}2"
        cli("preview-save", tmp, rules)
        for port, index in [(1, 1), (9, 1), (10, 2), (15, 1), (20, 2), (21, 1), (65535, 1)]:
            expected = dict(schema=1, scope="tcp_preview",
                            selected=dict(block=index, plan=f"split:{index}"),
                            other_matches=[2] if index == 1 else [])
            assert json.loads(cli("strategy-preview", str(port), rules)) == expected
            assert json.loads(cli("preview-load", tmp, str(port))) == expected
        refuse("preview-save", tmp, rules.replace("~10-20", "~*"))
        assert json.loads(cli("preview-load", tmp, "10"))["selected"]["block"] == 2
print("PASS: inverted ranges and wildcard before and after snapshot in both dialects")

# Compare interval accounting against explicit port sets, including joint shadowing.
all_ports = set(range(1, 65536))
cases = [
    ("1-5,3-6", 1, set(range(1, 7)), "clear"),
    ("5-10", 2, set(range(5, 11)), "partial"),
    ("1-10", 1, set(range(1, 11)), "unreachable"),
    ("~1-65535", 2, set(), "empty"),
    ("~1-12,11", 2, all_ports - set(range(1, 11)) - {12}, "clear"),
    ("65535", 1, {65535}, "unreachable"),
    ("*", 1, all_ports, "partial"),
]
with tempfile.TemporaryDirectory() as tmp:
    for prefix in [action, "--lua-desync=multisplit:pos="]:
        parts, winners, blocks = [], {}, []
        for i, (spec, plan, ports, status) in enumerate(cases, 1):
            parts.append(f"--filter-tcp={spec} {prefix}{plan}")
            earlier = [winners[p] for p in ports if p in winners]
            same = sum(n == plan for _, n in earlier)
            blocks.append(dict(block=i, status=status, selected=len(ports)-len(earlier),
                               same_plan=same, different_plan=len(earlier)-same,
                               blocked_by=sorted({b for b, _ in earlier})))
            for p in ports:
                winners.setdefault(p, (i, plan))
            line = " --new ".join(parts)
            expected = dict(schema=1, scope="tcp_coverage", unmatched=65535-len(winners),
                            blocks=blocks)
            assert json.loads(cli("preview-coverage", line)) == expected
            cli("preview-save", tmp, line)
            assert json.loads(cli("preview-coverage-load", tmp)) == expected
        refuse("preview-coverage", line + " --new --unknown")
    (Path(tmp)/"preview.v1").write_bytes(b"invalid")
    refuse("preview-coverage-load", tmp)
print("PASS: interval coverage, shadowing, conflicts and saved snapshots in both dialects")

with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp) / "commands.txt"
    db = Path(tmp) / "db"
    commands = ["nfqws --dpi-desync=multisplit --dpi-desync-split-pos=midsld",
                "nfqws2 --lua-desync=multisplit:pos=midsld"]
    for positions, native in [("midsld", "split:mid-sld"), ("1,midsld", "split:1,mid-sld"), ("1,5,midsld", "split:1,5,mid-sld"), ("2,7,11,24,midsld", "split:2,7,11,24,mid-sld")]:
        variants = [cmd.replace("midsld", positions) for cmd in commands]
        path.write_text("\n".join(variants), encoding="utf-8")
        assert report(path)["total"]["accepted"] == 0
        assert json.loads(cli("strategy-audit", path))["counts"]["single"] == 2
        cli("catalog-build-strict", db, path)
        before = cli("catalog-list", db)
        assert before.strip() == native + " refs=2"
        for cmd in variants:
            filtered = cmd + " --filter-tcp=443"
            assert json.loads(cli("strategy-preview", "443", filtered))["selected"]["plan"] == native
            assert json.loads(cli("strategy-preview", "80", filtered))["selected"] is None
            for invalid in [filtered, cmd + " --unknown", cmd + ",1"]:
                path.write_text(invalid, encoding="utf-8")
                refuse("catalog-build-strict", db, path)
                assert cli("catalog-list", db) == before
print("PASS: standalone midsld, both dialects, filtered preview and strict isolation")

with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp) / "records.txt"
    db = Path(tmp) / "db"
    path.write_text("ciadpi --tlsrec 1+s\nciadpi.exe --tlsrec=3+s\n-r 1+s\n-r 8+s\n--lua-desync=multisplit:pos=5,midsld\n", encoding="utf-8")
    cli("catalog-build-strict", db, path)
    before = cli("catalog-list", db)
    assert before.splitlines() == ["split:5,mid-sld refs=1", "tlsrec:1+s refs=2", "tlsrec:3+s refs=1", "tlsrec:8+s refs=1"]
    for invalid in ["nfqws --tlsrec 1+s", "--tlsrec 0+s", "--tlsrec 253+s", "--tlsrec 01+s", "--tlsrec 1+s --unknown",
                    "ciadpi --disorder 2 --auto=torst --tlsrec 1+s",
                    "ciadpi --disorder 1 --auto=torst --tlsrec 253+s",
                    "ciadpi --disorder 1 --auto=none --tlsrec 1+s",
                    "ciadpi --disorder 1 --auto=torst --tlsrec 1+s --private",
                    "ciadpi --auto=torst --tlsrec 1+s"]:
        path.write_text(invalid, encoding="utf-8")
        refuse("catalog-build-strict", db, path)
        assert cli("catalog-list", db) == before
        row, = json.loads(cli("strategy-audit", path))["rows"]
        assert row["status"] != "single"
    path.write_text("ciadpi --disorder 1 --auto=torst --tlsrec 1+s\nciadpi --disorder 1 --auto=torst --tlsrec 3+s\nciadpi --disorder 1\n", encoding="utf-8")
    cli("catalog-build-strict", db, path)
    assert set(cli("catalog-list", db).splitlines()) == {
        "disorder:1/torst/tlsrec:3+s refs=1", "disorder:1 refs=1", "disorder:1/torst/tlsrec:1+s refs=1"}
    assert report(path)["total"]["accepted"] == 0
    cli("catalog-rollback", db)
    assert cli("catalog-list", db) == before
print("PASS: TLS record plans and rejection of incomplete stage imports")
