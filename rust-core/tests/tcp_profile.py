"""Profile one Windows runner using a tcp-profile build. Loopback only."""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

for drivers, copy, send, recv in [
    (2,64,0,0), (2,16,0,0), (2,256,0,0),
    (2,64,512,0), (2,64,0,512), (2,64,512,512),
    (2,256,512,512), (4,64,0,0), (4,64,512,0),
    (4,256,512,512), (8,64,0,0), (2,64,0,0),
]:
    env = os.environ.copy()
    for name,value in zip(("DRIVERS","COPY","SEND","RECV"),(drivers,copy,send,recv)):
        key = "PROFILE_"+name
        env.pop(key,None)
        if value:
            env[key]=str(value)
    with tempfile.TemporaryFile(mode="w+t") as log:
        proc=subprocess.run([sys.executable,"-c",
            "from parallel import run,hello; import sys;run(sys.argv[1],'direct',8,hello())",
            str(Path(sys.argv[1]).resolve())],cwd=Path(__file__).parent.parent,
            env=dict(env,PYTHONPATH=str(Path(__file__).parent.resolve())),stdout=subprocess.PIPE,
            stderr=log,text=True)
        log.seek(0)
        data = log.readlines()
    if proc.returncode:
        raise RuntimeError(''.join(data[-12:]))
    rows=[list(map(int,line.split()[1:])) for line in data if line.startswith("PROFILE ")]
    if not rows:
        raise RuntimeError("expected --features tcp-profile")
    size,reads,r,w,sr,sw=map(sum,zip(*rows))
    print(f"drivers={drivers} copy={copy} send={send} recv={recv} samples={len(rows)} "
          f"bytes_read={size//reads} read_ms={r//10**6} write_ms={w//10**6} slow={sr}/{sw} "
          +proc.stdout.strip(),flush=True)
