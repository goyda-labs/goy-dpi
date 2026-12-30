"""Inspect archived ELF headers and (in CI) dynamic exports for every Android ABI."""
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

ARCH = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86": (1, 3), "x86_64": (2, 62)}
JNI = {"Java_org_goydpi_core_GoyDpi_" + method for method in
       "abiVersion metadata applyProfile stopNative stateNative port readNative".split()}


def check_aar(path, nm=None, exports=None):
    with ZipFile(path) as aar, TemporaryDirectory() as tmp:
        if aar.testzip() or len(set(aar.namelist())) != len(aar.namelist()):
            raise ValueError("invalid or duplicate AAR entries")
        for entry in ("AndroidManifest.xml", "classes.jar", "proguard.txt"):
            if not aar.getinfo(entry).file_size:
                raise ValueError("empty " + entry)
        for abi, (bits, machine) in ARCH.items():
            for library, required in (("ffi", exports), ("jni", JNI)):
                name = f"jni/{abi}/libgoydpi_{library}.so"
                data = aar.read(name)
                if (data[:6] != b"\x7fELF" + bytes([bits, 1]) or
                        int.from_bytes(data[18:20], "little") != machine):
                    raise ValueError("wrong architecture: " + name)
                if nm:
                    file = Path(tmp) / "library.so"
                    file.write_bytes(data)
                    output = subprocess.check_output([nm, "-D", "--defined-only", file], text=True)
                    missing = required - set(output.split())
                    if missing:
                        raise ValueError(f"{name} missing {sorted(missing)}")
                print("PASS", name)
