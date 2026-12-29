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
