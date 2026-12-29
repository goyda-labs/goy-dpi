"""Offline strategy importer and optional HTTPS synchronizer. No launcher execution."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
import time
import urllib.parse
import urllib.error
import urllib.request

SOURCES = {
    "zapret": ("bol-van/zapret", "master", r"(?i)(?:docs/)?(?:readme|manual|quick_start)(?:\.en|\.ru)?\.md"),
    "zapret2": ("bol-van/zapret2", "master", r"(?i)(?:docs/)?(?:readme|manual|quick_start)(?:\.en|\.ru)?\.md"),
    "byedpi": ("hufrea/byedpi", "main", r"README.md"),
    "flowseal": ("Flowseal/zapret-discord-youtube", "main", r"(?i)general[^/]*\.bat"),
}
LIMIT = 2_000_000

def digest(data):
    return hashlib.sha256(data).hexdigest()

def compile_rule(line):
    tokens = line.strip().split()
    if not tokens:
        raise ValueError("empty")
    if tokens[0].lower() in ("winws.exe","winws2.exe","nfqws","nfqws2","tpws","ciadpi","ciadpi.exe"):
        tokens.pop(0)
    if not tokens:
        raise ValueError("empty")
    if len(tokens) == 1 and tokens[0].startswith("--lua-desync=multisplit:pos="):
        kind, values = "zapret2", tokens[0].split("=")[-1]
        if tokens[0].count("=") != 2:
            raise ValueError("extra Lua options")
    elif len(tokens) == 1 and tokens[0].startswith("--split-pos="):
        kind, values = "tpws", tokens[0][12:]
    elif len(tokens) == 2 and "--dpi-desync=multisplit" in tokens:
        pos = next(t for t in tokens if t != "--dpi-desync=multisplit") if len(set(tokens)) > 1 else ""
        if not pos.startswith("--dpi-desync-split-pos="):
            raise ValueError("missing numeric split positions")
        kind, values = "zapret", pos.split("=",1)[1]
    else:
        kind, offsets = "byedpi", []
        it = iter(tokens)
        for t in it:
            if t in ("--split","-s"):
                v = next(it,"")
            elif t.startswith("--split="):
                v = t[8:]
            elif t.startswith("-s") and not t.startswith("--"):
                v = t[2:]
            else:
                raise ValueError("unsupported flags or filters")
            if not re.fullmatch("[0-9]{1,5}", v):
                raise ValueError("unsupported ByeDPI position")
            offsets.append(v)
        values = ",".join(offsets)
    parts = values.split(",")
    if len(parts) > 16 or not all(re.fullmatch("[0-9]{1,5}", p) and 1 <= int(p) <= 16384 for p in parts):
        raise ValueError("expected 1..16 absolute offsets in 1..16384")
    return kind, "split:" + ",".join(map(str,sorted(set(map(int,parts)))))

def records(data, markdown=False):
    if len(data) > LIMIT:
        raise ValueError("source too large")
    text = data.decode("utf-8-sig",errors="replace")
    text = re.sub(r"[\\^][ \t]*\r?\n"," ",text)
    for n,line in enumerate(text.splitlines(),1):
        if not line.strip() or line.lstrip().startswith(("#","::","rem ")):
            continue
        chunks = re.findall(r"`([^`]+)`",line) or [line] if markdown else [line]
        for chunk in chunks:
            if markdown and not re.search(r"--(?:split|dpi-desync|lua-desync)|(?:^| )-s\d?",chunk):
                continue
            for item in re.split(r"(?<!\S)--new(?!\S)",chunk):
                if item.strip():
                    yield n,item.strip()

def catalog(files):
    active, rejected, hashes, inventory = {}, [], {}, {}
    for name,data in sorted(files.items()):
        hashes[name] = digest(data)
        for line,raw in records(data,name.lower().endswith(".md")):
            origin = dict(source=name,line=line)
            if re.search(r"--(?:dpi-desync|lua-desync|split|disorder|fake|tlsrec)|(?:^| )-s", raw):
                key = digest(raw.encode())
                entry = inventory.setdefault(key,dict(text=raw,origins=[]))
                entry["origins"].append(origin)
            try:
                kind,plan = compile_rule(raw)
            except ValueError as exc:
                if len(rejected) < 20000:
                    rejected.append(dict(origin,reason=str(exc),sample=raw[:240]))
                else:
                    raise ValueError("too many rejected entries")
            else:
                active.setdefault(plan,[]).append(dict(origin,format=kind))
                if len(active)>4096 or len(active[plan])>4096:
                    raise ValueError("catalog limit exceeded")
    return dict(schema=1,files=hashes,plans=active,rejected=rejected,inventory=inventory)

def audit(files):
    """Report fragment compatibility without installing plans or echoing source text."""
    from collections import Counter
    formats = Counter()
    reasons = Counter()
    plans = set()
    reports = []
    for name, data in sorted(files.items()):
        accepted = 0
        issues = []
        for line, raw in records(data, name.lower().endswith(".md")):
            try:
                kind, plan = compile_rule(raw)
            except ValueError as exc:
                reason = str(exc)
                reasons[reason] += 1
                issues.append({"line": line, "reason": reason})
                if len(issues) > 20000:
                    raise ValueError("too many rejected entries")
            else:
                formats[kind] += 1
                plans.add(plan)
                accepted += 1
        reports.append({"source": name, "accepted": accepted,
                        "rejected": len(issues), "issues": issues})
    return {"scope": "fragments", "accepted": sum(formats.values()),
            "unique_plans": len(plans), "formats": dict(formats),
            "rejected": sum(reasons.values()), "reasons": dict(reasons), "files": reports}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):
        return None

class ApiQuotaExceeded(ValueError):
    pass

def get(url):
    request = urllib.request.Request(url,headers={"User-Agent":"GoyDPI-catalog/0.3"})
    try:
        with urllib.request.build_opener(NoRedirect).open(request,timeout=20) as r:
            data = r.read(LIMIT+1)
            if len(data)>LIMIT:
                raise ValueError("response too large")
            return data
    except urllib.error.HTTPError as error:
        with error:
            body = error.read(2048).lower()
            tag = "api" if request.host == "api.github.com" else "raw"
            if error.code in (403,429):
                if error.headers.get("X-RateLimit-Remaining")=="0":
                    if tag == "api":
                        raise ApiQuotaExceeded(f"github_api_quota_{error.code}") from None
                    tag += "_quota"
                elif b"secondary rate limit" in body:
                    tag += "_secondary"
                elif error.headers.get("Retry-After"):
                    tag += "_retry"
            raise ValueError(f"github_{tag}_{error.code}") from None

def fetch(source, previous=None):
    repo,ref,pattern = SOURCES[source]
    tree = json.loads(get(f"https://api.github.com/repos/{repo}/git/trees/{ref}?recursive=1"))
    sha = tree["sha"]
    if tree.get("truncated") or not re.fullmatch("[0-9a-f]{40}",sha):
        raise ValueError("invalid or truncated tree")
    if previous and previous.get("tree")==sha:
        return previous
    files = {}
    for node in tree["tree"]:
        path = node["path"]
        if node["type"]!="blob" or not re.fullmatch(pattern,path):
            continue
        if len(files)>=48 or node["size"]>LIMIT:
            raise ValueError("source exceeds limits")
        # Only the tree uses REST. Reject a branch change during the download.
        encoded = urllib.parse.quote(path,safe="/")
        data = get(f"https://raw.githubusercontent.com/{repo}/{ref}/{encoded}")
        header = f"blob {len(data)}".encode()+bytes([0])
        if len(data)!=node["size"] or hashlib.sha1(header+data,usedforsecurity=False).hexdigest()!=node["sha"]:
            raise ValueError("github_blob_mismatch")
        files[source+"/"+path] = data
    if not files:
        raise ValueError("no matching files")
    return dict(catalog(files),tree=sha)

def atomic(path,data):
    path.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
        temp = Path(f.name)
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    try:
        os.replace(temp,path)
    finally:
        temp.unlink(missing_ok=True)

def encode(obj):
    return (json.dumps(obj,ensure_ascii=False,sort_keys=True,indent=2)+"\n").encode()

def save(path,obj):
    data = encode(obj)
    if not obj["plans"]:
        raise ValueError("no supported plans, keeping last catalog")
    if path.exists():
        old = path.read_bytes()
        if old == data:
            return
        atomic(path.with_suffix(".bak"),old)
    atomic(path,data)

def publish_native(obj, binary, destination):
    import subprocess
    if not isinstance(obj,dict) or obj.get("schema") != 1 or not isinstance(obj.get("plans"),dict):
        raise ValueError("expected schema 1 catalog")
    rows = bytearray()
    for plan,refs in sorted(obj["plans"].items()):
        if not isinstance(refs,list) or not refs:
            raise ValueError("missing references")
        for part,ref in enumerate(refs,1):
            if not isinstance(ref,dict) or type(ref.get("line")) is not int:
                raise ValueError("invalid reference")
            fields = [plan,ref.get("format"),str(ref["line"]),str(part),ref.get("source")]
            if any(not isinstance(x,str) or not x.isprintable() for x in fields):
                raise ValueError("invalid field")
            source,sep,name = fields[-1].partition("/")
            tree = obj.get("versions",{}).get(source)
            if tree and sep:
                if not re.fullmatch("[a-f0-9]{40}",tree):
                    raise ValueError("invalid tree revision")
                fields[-1] = f"{source}@{tree}/{name}"
            rows.extend(("\t".join(fields)+"\n").encode())
            if len(rows)>8*1024*1024:
                raise ValueError("snapshot too large")
    try:
        proc = subprocess.run([binary.resolve(),"catalog-import",destination],input=rows,timeout=30)
    except subprocess.TimeoutExpired as exc:
        raise ValueError("native import timed out") from exc
    if proc.returncode:
        raise ValueError("native import failed")

def sync(root,sources,native=None):
    plans, versions, errors, inventory = {}, {}, [], {}
    for source in sorted(set(sources)):
        path = root/(source+".cache")
        old = None
        if path.exists():
            try:
                cached = json.loads(path.read_bytes())
                if (isinstance(cached,dict) and isinstance(cached.get("plans"),dict)
                        and isinstance(cached.get("inventory"),dict)
                        and isinstance(cached.get("rejected"),list)):
                    old = cached
            except ValueError:
                pass  # Rebuild a corrupt cache from the source.
        try:
            new = fetch(source,old)
            if old and old["plans"] and not new["plans"]:
                raise ValueError("all supported plans disappeared")
            if new is not old:
                atomic(path,encode(new))
        except (OSError,ValueError,KeyError,TypeError) as exc:
            errors.append(f"{source}: {exc}")
            # Every source needs the same API quota. Keep the published snapshot.
            if isinstance(exc, ApiQuotaExceeded):
                break
            continue
        if new:
            versions[source] = new["tree"]
            for key,entry in new["inventory"].items():
                record = inventory.setdefault(key,dict(text=entry["text"],origins=[]))
                record["origins"].extend(entry["origins"])
            for key,refs in new["plans"].items():
                plans.setdefault(key,[]).extend(refs)
            print(source,len(new["plans"]),"plans,",len(new["rejected"]),"rejected")
    # Caches may advance independently. Never publish a partial snapshot.
    if errors:
        raise ValueError("; ".join(errors))
    if len(versions)==len(set(sources)) and inventory:
        atomic(root/"inventory.json",encode(dict(versions=versions,entries=inventory)))
        print(len(inventory),"unique source fragments")
    if len(versions)==len(set(sources)) and plans:
        snapshot = dict(schema=1,plans=plans,versions=versions)
        if native is None:
            save(root/"catalog.json",snapshot)
        else:
            publish_native(snapshot, native, root/"native")
    elif inventory and len(versions)==len(set(sources)):
        print("inventory only: no supported plans, previous catalog retained")
    else:
        errors.append("incomplete or empty catalog, previous file retained")
    if errors:
        raise ValueError("; ".join(errors))

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dir",type=Path,default=Path("state"))
    sub = parser.add_subparsers(dest="action",required=True)
    sub.add_parser("audit").add_argument("files",type=Path,nargs="+")
    sub.add_parser("import").add_argument("files",type=Path,nargs="+")
    for mode in ("sync","watch"):
        cmd = sub.add_parser(mode)
        cmd.add_argument("--native",type=Path,metavar="BINARY",
                         help="publish to native/catalog.v1 instead of catalog.json")
        cmd.add_argument("sources",nargs="+",choices=list(SOURCES))
        if mode=="watch":
            cmd.add_argument("--hours",type=int,default=12,choices=range(1,169),metavar="1..168")
    run = sub.add_parser("serve")
    run.add_argument("plan")
    run.add_argument("--port",type=int,default=10808)
    run.add_argument("--rules",default="rules.txt")
    migrate = sub.add_parser("migrate")
    migrate.add_argument("binary",type=Path)
    migrate.add_argument("destination",type=Path)
    sub.add_parser("rollback")
    sub.add_parser("list")
    args = parser.parse_args()
    path = args.dir/"catalog.json"
    if args.action=="migrate":
        if path.stat().st_size > 64*1024*1024:
            raise ValueError("JSON too large")
        obj = json.loads(path.read_bytes())
        publish_native(obj,args.binary,args.destination)
    elif args.action=="audit":
        print(json.dumps(audit({str(p):p.read_bytes() for p in args.files}), indent=2, ensure_ascii=False))
    elif args.action=="import":
        obj = catalog({str(p):p.read_bytes() for p in args.files})
        print(len(obj["plans"]),"unique,",len(obj["rejected"]),"rejected")
        if not obj["plans"]:
            atomic(args.dir/"rejected.json",encode(obj))
        save(path,obj)
    elif args.action=="serve":
        if args.plan not in json.loads(path.read_bytes())["plans"]:
            raise ValueError("unknown plan")
        if not re.fullmatch(r"split:[0-9]{1,5}(?:,[0-9]{1,5}){0,15}",args.plan):
            raise ValueError("invalid plan")
        base = Path(__file__).resolve().parent
        name = "goydpi-core.exe" if os.name=="nt" else "goydpi-core"
        binary = next((p for p in (base/name,base/"target"/"release"/name,base/"dist"/"v03"/name) if p.is_file()),None)
        if binary is None:
            raise ValueError("build goydpi-core first")
        os.execv(str(binary),[name,"serve",args.rules,str(args.port),args.plan])
    elif args.action=="rollback":
        save(path,json.loads(path.with_suffix(".bak").read_bytes()))
    elif args.action=="sync":
        sync(args.dir,args.sources,args.native)
    elif args.action=="watch":
        while True:
            try:
                sync(args.dir,args.sources,args.native)
            except (OSError,ValueError) as exc:
                print(exc,flush=True)
            time.sleep(args.hours*3600)
    else:
        for plan,refs in json.loads(path.read_bytes())["plans"].items():
            print(plan,len(refs),"references")

if __name__=="__main__":
    try:
        main()
    except (OSError,ValueError) as exc:
        raise SystemExit(str(exc))
