"""Assemble the Windows test ZIP. Include the official DLL and driver without loading them."""
import argparse
import hashlib
from pathlib import Path
import urllib.request
from zipfile import ZipFile, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parent
RELEASE = "https://github.com/basil00/WinDivert/releases/download/v2.2.2/WinDivert-2.2.2-A.zip"
SOURCE = "https://codeload.github.com/basil00/WinDivert/zip/refs/tags/v2.2.2"


def verified(name, url, expected):
    path = ROOT / "target" / name
    path.parent.mkdir(exist_ok=True)
    if not path.exists():
        with urllib.request.urlopen(url, timeout=45) as response:
            data = response.read(16 * 1024 * 1024)
        if hashlib.sha256(data).hexdigest() != expected:
            raise ValueError(f"{name} download hash mismatch")
        path.write_bytes(data)
    if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
        raise ValueError(f"{name} cache hash mismatch")
    return path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--binary", type=Path, default=ROOT/"target/release/goydpi-core.exe")
    parser.add_argument("--output", type=Path, default=ROOT/"dist/goydpi-windows-x64.zip")
    args = parser.parse_args()
    binary = verified("windivert.zip", RELEASE,
                      "63cb41763bb4b20f600b6de04e991a9c2be73279e317d4d82f237b150c5f3f15")
    source = verified("windivert-source.zip", SOURCE,
                      "65ec79c9e6afa99f648a3f4d1f6db794640b40d0b65bd438770ea503ee14ecb7")
    args.output.parent.mkdir(exist_ok=True, parents=True)
    with ZipFile(binary) as upstream, ZipFile(args.output, "w", ZIP_DEFLATED) as out:
        out.write(args.binary, "goydpi-core.exe")
        launcher = (ROOT/"Test-Windows.cmd").read_text()
        launcher = launcher.replace("@EXE_SHA256@", hashlib.sha256(args.binary.read_bytes()).hexdigest())
        out.writestr("Test-Windows.cmd", launcher.replace("\n", "\r\n"))
        for name in ["README.md", "rules.txt", "examples.txt", "catalog.py", "feedback.py"]:
            out.write(ROOT/name, name)
        for test in sorted((ROOT/"tests").glob("*.py")):
            out.write(test, "tests/"+test.name)
        for src, dst in [("x64/WinDivert.dll", "WinDivert.dll"),
                         ("x64/WinDivert64.sys", "WinDivert64.sys"),
                         ("LICENSE", "WinDivert/LICENSE.txt"), ("README", "WinDivert/README.txt")]:
            out.writestr(dst, upstream.read("WinDivert-2.2.2-A/"+src))
        out.write(source, "WinDivert/WinDivert-2.2.2-source.zip")
    with ZipFile(args.output) as check:
        if check.testzip() is not None:
            raise ValueError("ZIP validation failed")


if __name__ == "__main__":
    main()
