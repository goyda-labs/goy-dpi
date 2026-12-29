import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import catalog as c

class CatalogTests(unittest.TestCase):
    def test_audit_matches_import_without_source_text(self):
        files = {"examples.txt": Path("examples.txt").read_bytes(),
                 "other.txt": b"# comment\n--split 7 --new --unknown sensitive-value"}
        report = c.audit(files)
        imported = c.catalog(files)
        self.assertEqual(report["accepted"], sum(map(len, imported["plans"].values())))
        self.assertEqual(report["unique_plans"], len(imported["plans"]))
        self.assertEqual(report["rejected"], len(imported["rejected"]))
        self.assertEqual(report["files"][1]["issues"][0]["line"], 2)
        self.assertNotIn("sensitive-value", json.dumps(report))

    def test_examples(self):
        obj = c.catalog({"a":Path("examples.txt").read_bytes()})
        self.assertEqual(len(obj["plans"]),4)
        self.assertEqual(len(obj["plans"]["split:3,7"]),3)
        self.assertEqual(len(obj["rejected"]),2)

    def test_bad(self):
        for line in ["--split 0","-s16385","--split-pos=host","--split 3 && something",
                     "--lua-desync=multisplit:pos=3:foo","--split 2 --disorder 3",
                     "--split 2 --filter-tcp=80","--split 1+s"]:
            with self.assertRaises(ValueError):
                c.compile_rule(line)

    def test_new(self):
        obj = c.catalog({"test.bat":b"winws.exe ^\r\n --dpi-desync=multisplit --dpi-desync-split-pos=1 --new --split-pos=2"})
        self.assertEqual(set(obj["plans"]),{"split:1","split:2"})

    def test_rollback(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d)/"catalog.json"
            a = c.catalog({"a":b"--split 1"})
            b = c.catalog({"b":b"-s2"})
            for obj in [a,b,b]:
                c.save(path,obj)
            self.assertEqual(json.loads(path.with_suffix(".bak").read_bytes()),a)
            with self.assertRaises(ValueError):
                c.save(path,c.catalog({"a":b"bad"}))
            self.assertEqual(json.loads(path.read_bytes()),b)

    def test_remote(self):
        raw = b"Example: `--split 3 --split 7`"
        tree = c.encode(dict(sha="a"*40,tree=[dict(type="blob",path="README.md",size=len(raw),sha=hashlib.sha1(b"blob "+str(len(raw)).encode()+bytes([0])+raw).hexdigest())]))
        blob = raw
        with tempfile.TemporaryDirectory() as d,patch.object(c,"get",side_effect=[tree,blob,tree,OSError("offline")]) as get:
            root = Path(d)
            c.sync(root,["byedpi"])
            path = root/"catalog.json"
            self.assertIn("split:3,7",json.loads(path.read_bytes())["plans"])
            old = path.read_bytes()
            c.sync(root,["byedpi"])
            self.assertEqual(get.call_count,3)
            with self.assertRaises(ValueError):
                c.sync(root,["byedpi"])
            self.assertEqual(path.read_bytes(),old)

    def test_inventory(self):
        raw = b"--filter-tcp=443 --lua-desync=multisplit:pos=3:seqovl=1"
        obj = c.catalog({"a":raw,"b":raw})
        self.assertFalse(obj["plans"])
        self.assertEqual(len(obj["inventory"]),1)
        self.assertEqual(len(next(iter(obj["inventory"].values()))["origins"]),2)

    def test_selection(self):
        with tempfile.TemporaryDirectory() as d:
            c.save(Path(d)/"catalog.json", c.catalog({"a":b"--split 1"}))
            with patch("sys.argv",["catalog.py","--dir",d,"serve","split:1"]),patch.object(c.os,"execv") as launch,patch.object(Path,"is_file",return_value=True):
                c.main()
                self.assertEqual(launch.call_args.args[1][-1],"split:1")

    def test_quota(self):
        import io
        import urllib.error
        for headers, code in [({"X-RateLimit-Remaining":"0"},"api_quota_403"),({},"api_403")]:
            error = urllib.error.HTTPError("url",403,"Forbidden",headers,io.BytesIO(b""))
            with patch("urllib.request.build_opener") as opener:
                opener.return_value.open.side_effect = error
                with self.assertRaisesRegex(ValueError,code):
                    c.get("https://api.github.com/test")

    def test_shared_quota_stops_sync(self):
        import io
        import urllib.error
        error = urllib.error.HTTPError("url", 403, "Forbidden",
                                       {"X-RateLimit-Remaining": "0"}, io.BytesIO())
        with tempfile.TemporaryDirectory() as d, patch("urllib.request.build_opener") as opener:
            root = Path(d)
            path = root / "catalog.json"
            c.save(path, c.catalog({"a": b"--split 1"}))
            before = path.read_bytes()
            opener.return_value.open.side_effect = error
            with self.assertRaisesRegex(ValueError, "byedpi: github_api_quota_403"):
                c.sync(root, ["byedpi", "zapret"])
            self.assertEqual(opener.return_value.open.call_count, 1)
            self.assertEqual(path.read_bytes(), before)

    def test_changed_branch(self):
        tree = c.encode(dict(sha="a"*40,tree=[dict(type="blob",path="README.md",size=3,sha="b"*40)]))
        with patch.object(c,"get",side_effect=[tree,b"abc"]):
            with self.assertRaisesRegex(ValueError,"github_blob_mismatch"):
                c.fetch("byedpi")

    def test_raw_quota(self):
        import io
        import urllib.error
        error = urllib.error.HTTPError("url", 403, "Forbidden",
                                       {"X-RateLimit-Remaining": "0"}, io.BytesIO())
        with patch("urllib.request.build_opener") as opener:
            opener.return_value.open.side_effect = error
            with self.assertRaisesRegex(c.ApiQuotaExceeded, "github_raw_quota_403"):
                c.get("https://raw.githubusercontent.com/test")
