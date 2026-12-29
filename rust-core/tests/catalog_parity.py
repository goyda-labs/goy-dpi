"""Compare decisions and canonical plans for individual numeric fragments."""
from pathlib import Path
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import catalog


def main():
    count = 0
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "fragment.txt"
        for n in (0, 1, 7, 16384, 16385, 99999):
            for flag in ("-s", "--split=", "--split-pos=", "--lua-desync=multisplit:pos=",
                         "--dpi-desync=multisplit --dpi-desync-split-pos="):
                for tail in ("", " --unknown", ",2", " -s2"):
                    fragment = flag + str(n) + tail
                    path.write_text(fragment, encoding="utf-8")
                    output = subprocess.check_output(
                        [sys.argv[1], "audit", path], text=True, timeout=10).splitlines()
                    try:
                        plan = catalog.compile_rule(fragment)[1]
                    except ValueError:
                        expected = "accepted=0 unique=0 rejected=1"
                    else:
                        expected = "accepted=1 unique=1 rejected=0"
                        if output[0] != plan + " refs=1":
                            raise ValueError(f"plan mismatch: {fragment}")
                    if output[-1] != expected:
                        raise ValueError(f"decision mismatch: {fragment}")
                    count += 1
    print(count, "numeric fragment checks passed")


if __name__ == "__main__":
    main()
