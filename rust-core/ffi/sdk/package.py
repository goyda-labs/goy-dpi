"""Build and smoke-test one SDK from the current release outputs."""
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
from zipfile import ZipFile, ZIP_DEFLATED

from android_check import check_aar
from verify import check_header, contract, digest, require

ROOT = Path(__file__).resolve().parents[2]


def build(android):
    os.chdir(ROOT)
    target = "android" if android else sys.platform
    baseline = Path("ffi/sdk/abi-v1.h").read_text()
    check_header(baseline, Path("ffi/include/goydpi.h").read_text())
    exports = {k for k, v in contract(Path("ffi/include/goydpi.h").read_text()).items() if k.startswith("goydpi_") and "(" in v}
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    cli = Path("target/release/goydpi-core" + (".exe" if target == "win32" else ""))
    metadata = json.loads(subprocess.check_output(
        ["cargo", "metadata", "--locked", "--offline", "--no-deps", "--format-version", "1"]))
    version = next(p["version"] for p in metadata["packages"] if p["name"] == "goydpi-core")
    if not android:
        require(subprocess.check_output([cli, "--version"], text=True).strip() ==
                "GoyDPI Core " + version, "CLI version mismatch")
    arch = "multi" if android else platform.machine().lower().replace("amd64", "x86_64")
    files = {f.name: f for f in map(Path, [
        "ffi/sdk/verify.py", "ffi/sdk/abi-v1.h", "ffi/sdk/README.md", "example.profile"])}
    files["include/goydpi.h"] = Path("ffi/include/goydpi.h")
    files["ABI.md"] = Path("ffi/README.md")
    if android:
        aar = Path("target/kotlin/goydpi-core.aar")
        nm = Path(os.environ["ANDROID_NDK_HOME"]) / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"
        check_aar(aar, nm, exports)
        files[aar.name] = aar
        files["android_check.py"] = Path("ffi/sdk/android_check.py")
        files["kotlin/README.md"] = Path("ffi/kotlin/README.md")
    else:
        native = {"win32": "goydpi_ffi.dll", "linux": "libgoydpi_ffi.so",
                  "darwin": "libgoydpi_ffi.dylib"}[target]
        files["lib/" + native] = cli.parent / native
        files["lib/" + cli.name] = cli
        files["abi.py"] = Path("ffi/tests/abi.py")
        files["client.c"] = Path("ffi/tests/client.c")
        if target == "win32":
            files["lib/goydpi_ffi.dll.lib"] = cli.parent / "goydpi_ffi.dll.lib"
            files["lib/GoyDpi.Native.dll"] = Path("target/csharp-x64/GoyDpi.Native.dll")
            files["lib/Smoke.exe"] = Path("target/csharp-x64/Smoke.exe")
            files["csharp/README.md"] = Path("ffi/csharp/README.md")
        else:
            for name in ("README.md", "module.modulemap", "GoyDpi.swift", "main.swift"):
                files["swift/" + name] = Path("ffi/swift") / name

    manifest = dict(version=version, abi=1, revision=revision, platform=target, arch=arch,
                    exports=sorted(exports), sha256={k: digest(v) for k, v in files.items()})
    out = Path("target/sdk") / target / revision
    out.mkdir(parents=True, exist_ok=True)
    name = f"goydpi-sdk-{version}-{target}-{arch}.zip"
    with tempfile.TemporaryDirectory(dir=out) as temp:
        archive = Path(temp) / name
        with ZipFile(archive, "w", ZIP_DEFLATED) as z:
            for dest, src in files.items():
                z.write(src, dest)
            z.writestr("manifest.json", json.dumps(manifest, indent=2, sort_keys=True) + "\n")
        unpack = Path(temp).resolve() / "unpacked"
        with ZipFile(archive) as z:
            require(z.testzip() is None, "corrupt ZIP")
            z.extractall(unpack)
        if not android and target != "win32":
            (unpack / "lib" / cli.name).chmod(0o755)
        subprocess.run([sys.executable, "verify.py"], cwd=unpack, check=True, timeout=120)
        if not android and target != "win32":
            compiler = os.environ.get("CC", "cc")
            subprocess.run([compiler, "-Wall", "-Wextra", "-Werror", "-Iinclude", "client.c",
                            "-Llib", "-lgoydpi_ffi", "-o", "client"], cwd=unpack, check=True)
            env = os.environ.copy()
            env["DYLD_LIBRARY_PATH" if target == "darwin" else "LD_LIBRARY_PATH"] = str(unpack / "lib")
            subprocess.run([unpack / "client"], cwd=unpack, env=env, check=True, timeout=30)
        if target == "win32":
            subprocess.run([unpack / "lib/Smoke.exe"], cwd=unpack, check=True, timeout=30)
        archive.replace(out / name)
    print(out / name)


if __name__ == "__main__":
    build("--android" in sys.argv)
