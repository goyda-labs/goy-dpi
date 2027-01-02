"""One-command local diagnostics. Reports contain only allowlisted fields."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import socket
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parent
VERSION = "0.3.0-alpha.1"
NAME = "goydpi-core.exe" if os.name == "nt" else "goydpi-core"
PY = [sys.executable, "-B", "-E"]
PLANS = ["direct","split:1","split:2","split:3,7","split:5"]
class CheckError(Exception):
    pass

def run(args, expected=None, negative=False, timeout=30):
    proc = subprocess.run(args,cwd=ROOT,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=timeout)
    if negative:
        if proc.returncode != 1:
            raise CheckError("invalid_input_accepted_or_crash")
        return
    if proc.returncode:
        # Keep paths, local hostnames and arbitrary subprocess text out of the report.
        codes = re.findall(rb"(byedpi|zapret2?|flowseal): (github_(?:(?:api|raw)(?:_quota|_secondary|_retry)?_[0-9]{3}|blob_mismatch))",proc.stderr)
        if codes:
            raise CheckError(",".join((source+b":"+code).decode() for source,code in codes))
        lines = re.findall(rb'File "[^"]*smoke.py", line ([0-9]+)',proc.stderr)
        if lines and b"timed out" in proc.stderr:
            raise CheckError("timeout_smoke_lines_" + "_".join(n.decode() for n in lines[-3:]))
        for needle, tag in [(b"name resolution","dns"),(b"getaddrinfo","dns"),
                            (b"HTTP Error 403","http_403"),(b"HTTP Error 429","http_429"),
                            (b"HTTP Error 404","http_404"),(b"CERTIFICATE_VERIFY_FAILED","certificate"),
                            (b"timed out","timeout"),(b"ConnectionRefused","refused")]:
            if needle in proc.stderr:
                raise CheckError(tag)
        where = "_line_"+lines[-1].decode() if lines else ""
        raise CheckError("exit_"+str(proc.returncode)+where)
    if expected is not None and proc.stdout.decode().strip()!=expected:
        raise CheckError("unexpected_output")

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--online",action="store_true",help="also test GitHub in a temporary directory")
    parser.add_argument("--binary",type=Path)
    parser.add_argument("--output",type=Path,default=Path("feedback.json"))
    args = parser.parse_args()
    exe = args.binary.resolve() if args.binary else next((p for p in (
        ROOT/NAME, ROOT/"target"/"release"/NAME, ROOT/"dist"/"v03"/NAME) if p.is_file()),ROOT/NAME)
    rows = []
    report = dict(schema=1,release=VERSION,os=platform.system(),arch=platform.machine(),
                  python=platform.python_version(),checks=rows)
    def check(name,fn):
        now = time.monotonic()
        row = dict(name=name,status="pass")
        try:
            fn()
        except Exception as exc:
            row.update(status="fail",reason=str(exc) if isinstance(exc,CheckError) else type(exc).__name__)
            if isinstance(exc,OSError):
                row["errno"] = exc.errno
        row["ms"] = round((time.monotonic()-now)*1000)
        rows.append(row)
        print(row["status"].upper(),name,row.get("reason",""),flush=True)
        return row["status"]=="pass"

    def version():
        report["sha256"] = hashlib.sha256(exe.read_bytes()).hexdigest()
        run([exe,"--version"],"GoyDPI Core "+VERSION)
    def capabilities():
        raw = subprocess.check_output([exe,"capabilities"],cwd=ROOT,timeout=10)
        info = json.loads(raw)
        system = {"Windows":"windows","Linux":"linux","Darwin":"macos"}.get(platform.system())
        if not isinstance(info,dict) or info.get("os") != system or not system:
            raise CheckError("capability_os")
        arch = info.get("arch")
        if not isinstance(arch,str) or not re.fullmatch("[a-z0-9_]{1,24}",arch):
            raise CheckError("capability_arch")
        modes = dict.fromkeys(("direct","http:lower-host","http:split-host","http:split-method","http:host-order","http:host-space","http:target-escape-case","http:absolute-target","http:escape-path","http:pace-head","http:explicit-accept","split:numeric,sni","split:numeric,mid-sni","split:numeric,mid-sld","split:numeric","split:tls","split:sni","split:mid-sni","split:sni,mid-sni","split:mid-sld","split:1,5,sni","split:5,sni","split:1,5,mid-sni","split:5,mid-sni","split:1,5,mid-sld","split:5,mid-sld","split:1,sni","split:1,mid-sni","split:1,mid-sld","tlsrec:numeric+s","tlsrec:1+s","tlsrec:3+s","tlsrec:1+s,3+s","tlsrec:end-3,end-1","tlsrec:mid-sni","tlsrec:mid-sld","tlsrec:end-N","tlsrec:sni-start","tlsrec:sni-length","tlsrec:sni-type","tlsrec:sni-list","tlsrec:extension-length","tlsrec:extension-start","tlsrec:suites","tlsrec:extensions","tlsrec:session-id","tlsrec:compression","tlsrec:hello-body","tlsrec:body-sni","tlsrec:body-mid-sni","tlsrec:body-sni-length","tlsrec:body-extension-start","tlsrec:body-sni-list","tlsrec:body-extension-length","tlsrec:body-sni-type","tlsrec:body-extensions","tlsrec:body-suites","tlsrec:body-compression","tlsrec:random","tlsrec:first-dot","tlsrec:first-label","tlsrec:mid-first-label","tlsrec:mid-last-label","tlsrec:sld-head","tlsrec:sld-tail","tlsrec:first-tail","tlsrec:last-head","tlsrec:last-dot","tlsrec:last-label","auto","auto-quic","auto-udp","auto-connect","auto-dual","auto-dns", "auto-hybrid"),"compiled")
        driver = "driver_unverified" if (system, arch)==("windows","x86_64") else "platform_limited"
        modes.update(dict.fromkeys(("auto-chain:torst=3+s,reset=8+s","packet","packet-sni","auto-packet","auto-packet-fast","auto-packet-race","disorder:1","disorder:1/torst/tlsrec:1+s","disorder:1/torst/tlsrec:numeric+s","disorder:1/reset/tlsrec:numeric+s","disorder:1/timeout/tlsrec:numeric+s"),driver))
        expected = dict(schema=1,version=VERSION,os=system,arch=arch,plans=modes,
                        max_sessions=128,quic_pair="experimental")
        if info != expected:
            raise CheckError("capability_schema_or_modes")
        with tempfile.TemporaryDirectory() as tmp:
            profile = Path(tmp)/"candidate.profile"
            for mode,status in modes.items():
                plan = mode.replace("split:numeric", "split:1,2").replace("tlsrec:numeric+s", "tlsrec:2+s").replace("tlsrec:end-N","tlsrec:end-2")
                profile.write_text(f"version=1\nport=0\nplan={plan}\nmax_sessions=128\n",encoding="utf-8")
                run([exe,"check-profile",profile],None if status=="platform_limited" else "OK",
                    negative=status=="platform_limited")
        report["capabilities"] = expected

    def loopback():
        with socket.socket() as sock:
            sock.bind(("127.0.0.1",0))
            sock.listen()
    def importer():
        with tempfile.TemporaryDirectory() as tmp:
            run(PY+["catalog.py","--dir",tmp,"import","examples.txt"])
            obj = json.loads((Path(tmp)/"catalog.json").read_bytes())
            if set(obj["plans"])!=set(PLANS[1:]) or len(obj["rejected"])!=2:
                raise CheckError("catalog_mismatch")
            for key in obj["plans"]:
                run([exe,"plan",key],key)
    def native_storage():
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            data = root / "input.txt"
            data.write_text("--split 1", encoding="utf-8")
            run([exe, "catalog-build", tmp, data])
            run([exe, "catalog-build", tmp, "examples.txt"])
            run([exe, "catalog-list", tmp], "split:1 refs=2\nsplit:2 refs=1\nsplit:3,7 refs=3\nsplit:5 refs=1")
            active = root / "catalog.v1"
            active.write_bytes(active.read_bytes()[:-1])
            run([exe, "catalog-status", tmp], negative=True)
            run([exe, "catalog-rollback", tmp])
            run([exe, "catalog-list", tmp], "split:1 refs=1")

    def profile_recovery():
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            profile = root / "input.profile"
            for port in (10001, 10002):
                profile.write_text(f"version=1\nport={port}\nplan=direct\n", encoding="utf-8")
                run([exe, "apply-profile", profile, tmp])
            profile.write_text("version=999", encoding="utf-8")
            run([exe, "apply-profile", profile, tmp], negative=True)
            run([exe, "rollback-profile", tmp])
            for name, port in [("active",10001), ("previous",10002)]:
                saved = root / (name + ".profile")
                run([exe, "check-profile", saved], "OK")
                if f"port={port}" not in saved.read_text(encoding="utf-8").splitlines():
                    raise CheckError("profile_rollback_mismatch")

    def windows_lists():
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/"list-general-user.txt").write_bytes(
                b"\xef\xbb\xbfExample.org\r\nblocked.example\r\ndomain.example.abc\r\n")
            (root/"list-exclude-user.txt").write_bytes(b"safe.example.org\r\nblocked.example\r\n")
            ips = root/"ipset-exclude-user.txt"
            ips.write_bytes(b"192.0.2.0/24\r\n2001:db8::/32\r\n")
            cmd = [exe, "--lists", tmp, "route", "rules.txt"]
            for host, result in [("X.Example.org.", "split:3,7"), ("x.safe.example.org", "DIRECT"),
                                 ("blocked.example", "BLOCK"), ("domain.example.abc", "DIRECT"),
                                 ("192.0.2.9", "DIRECT"), ("other.example", "DIRECT")]:
                run(cmd+[host, "split:3,7"], result)
            ips.write_bytes(b"0.0.0.0/0")
            run(cmd+["example.org", "split:3,7"], negative=True)
            ips.unlink()
            run(cmd+["example.org", "split:3,7"], negative=True)

    def online():
        with tempfile.TemporaryDirectory() as tmp:
            run(PY+["catalog.py","--dir",tmp,"sync","byedpi","zapret","zapret2","flowseal"],timeout=240)
            if not (Path(tmp)/"catalog.json").exists():
                raise CheckError("no_supported_plan")

    ok = check("binary",version)
    check("catalog_tests",lambda:run(PY+["-m","unittest","discover","-s","tests"]))
    if ok:
        check("capabilities",capabilities)
        check("catalog_to_rust",importer)
        check("native_storage",native_storage)
        check("profile_recovery",profile_recovery)
        check("windows_lists",windows_lists)
        check("route_block",lambda:run([exe,"route","rules.txt","X.Blocked.Example."],"BLOCK"))
        check("route_direct",lambda:run([exe,"route","rules.txt","example.org"],"DIRECT"))
        check("invalid_offset",lambda:run([exe,"plan","split:16385"],negative=True))
        for plan in PLANS:
            check("memory_"+plan,lambda:run([exe,"selftest",plan],"PASS "+plan+" 9"))
        ready = check("loopback_available",loopback)
        for plan in ["direct","split:3,7","auto"]:
            if ready:
                check("socks_"+plan,lambda:run(PY+["tests/smoke.py",exe,plan],timeout=45))
            else:
                rows.append(dict(name="socks_"+plan,status="skip",reason="loopback_unavailable"))
    if args.online:
        check("github",online)
    else:
        rows.append(dict(name="github",status="skip",reason="opt_in"))
    report["summary"] = {s:sum(r["status"]==s for r in rows) for s in ["pass","fail","skip"]}
    args.output.write_text(json.dumps(report,indent=2)+"\n",encoding="utf-8")
    print(report["summary"],args.output)
    return int(bool(report["summary"]["fail"]))

if __name__=="__main__":
    sys.exit(main())
