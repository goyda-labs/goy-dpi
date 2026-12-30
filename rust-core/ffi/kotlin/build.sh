#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
src=ffi/kotlin
out=$PWD/target/kotlin
mkdir -p "$out"
flags=(-std=c11 -Wall -Wextra -Werror -fPIC -shared -Iffi/include -Wl,-z,defs)
# Match the Android client's Kotlin baseline even when the runner upgrades kotlinc.
kotlinc "$src/GoyDpi.kt" -language-version 2.2 -api-version 2.2 -jvm-target 1.8 -d "$out/classes.jar"
javap -v -classpath "$out/classes.jar" org.goydpi.core.GoyDpi > "$out/metadata.txt"
grep -E 'mv=\[2, *2, *[0-9]+\]' "$out/metadata.txt"
kotlinc "$src/Smoke.kt" -jvm-target 1.8 -classpath "$out/classes.jar" -include-runtime -d "$out/test.jar"
cargo build --release --locked -p goydpi-ffi
cc "${flags[@]}" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" "$src/bridge.c" \
    -Ltarget/release -lgoydpi_ffi -o "$out/libgoydpi_jni.so"
LD_LIBRARY_PATH="$PWD/target/release:$out" java -Xcheck:jni -cp "$out/classes.jar:$out/test.jar" org.goydpi.core.SmokeKt
if [[ ${1:-} == host ]]; then exit 0; fi

bin="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
cp "$out/classes.jar" "$stage"
echo '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.goydpi.core"><uses-sdk android:minSdkVersion="28"/><uses-permission android:name="android.permission.INTERNET"/></manifest>' >"$stage/AndroidManifest.xml"
echo '-keep class org.goydpi.core.GoyDpi { *; }' >"$stage/proguard.txt"
touch "$stage/R.txt"
build_abi() {
    local abi=$1 target=$2 clang=$3
    local dir="$stage/jni/$abi" cc="$bin/${clang}28-clang"
    mkdir -p "$dir"
    rustup target add "$target"
    RUSTFLAGS="-C linker=$cc -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-soname,libgoydpi_ffi.so" \
        cargo build --locked --release -p goydpi-ffi --target "$target"
    cp "target/$target/release/libgoydpi_ffi.so" "$dir/"
    "$cc" "${flags[@]}" "$src/bridge.c" -L"$dir" -lgoydpi_ffi \
        -Wl,-z,max-page-size=16384 -Wl,-soname,libgoydpi_jni.so -o "$dir/libgoydpi_jni.so"
    "$bin/llvm-readelf" -d "$dir/libgoydpi_jni.so" | grep -F '[libgoydpi_ffi.so]'
    "$bin/llvm-nm" -D --defined-only "$dir/libgoydpi_jni.so" | grep 'Java_org_goydpi_core_GoyDpi_'
}
build_abi arm64-v8a aarch64-linux-android aarch64-linux-android
build_abi armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi
build_abi x86_64 x86_64-linux-android x86_64-linux-android
build_abi x86 i686-linux-android i686-linux-android
(cd "$stage" && zip -qr "$out/goydpi-core.aar" .)
unzip -t "$out/goydpi-core.aar"
