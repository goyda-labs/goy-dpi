#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
out="$PWD/target/swift"
mkdir -p "$out"
swiftc -I ffi/swift -module-name GoyDpiKit -emit-module -emit-module-path "$out/GoyDpiKit.swiftmodule" \
    -parse-as-library -emit-object ffi/swift/GoyDpi.swift -o "$out/GoyDpiKit.o"
swiftc -I ffi/swift -I "$out" -L target/release -lgoydpi_ffi \
    ffi/swift/main.swift "$out/GoyDpiKit.o" -o "$out/smoke"
LD_LIBRARY_PATH="$PWD/target/release" DYLD_LIBRARY_PATH="$PWD/target/release" "$out/smoke"
