#!/bin/sh
set -eu
cd "$(dirname "$0")"
platform=${1:-$(go env GOOS)}
arch=${2:-$(go env GOARCH)}
name=goydpi-$platform-$arch
base=dist/$name
mkdir -p "$base"
if [ ! -x "$base/tpws" ] || [ ! -x "$base/ciadpi" ]; then
  if [ "$platform-$arch" != "$(go env GOHOSTOS)-$(go env GOHOSTARCH)" ]; then
    echo "Missing ciadpi and tpws for $platform-$arch in $base" >&2
    exit 1
  fi
  ./engines.sh
fi
case "$platform" in
darwin)
  folder=$base/GoyDPI.app/Contents/MacOS
  mkdir -p "$folder"
  cp native/Info.plist "$folder/.."
  cpu=$arch; min=12.0
  if [ "$arch" = amd64 ]; then cpu=x86_64; min=14.0; fi
  swiftc -O -target "$cpu-apple-macosx$min" native/main.swift -o "$folder/GoyDPI"
  ;;
linux)
  folder=$base
  cp native/GoyDPI.sh "$folder/"
  ;;
*) exit 1;;
esac
resources=$folder
if [ "$platform" = darwin ]; then
  resources=$base/GoyDPI.app/Contents/Resources
  mkdir -p "$resources"
  rm -f "$folder/icon.png" "$folder/Relay.exe"
fi
mcs -define:GOYDPI_UNIX -warn:0 -out:"$resources/Relay.exe" native/Relay.cs ../windows/src/Telegram.cs ../windows/src/TgBridge.cs
cp assets/icon.png "$resources/"
./licenses.sh > "$base/THIRD-PARTY.txt"
target=$folder/goydpi
if [ "$platform" = darwin ]; then target=$folder/goydpi-core; fi
GOOS=$platform GOARCH=$arch CGO_ENABLED=0 go build -trimpath -o "$target" .
if [ "$platform" = darwin ]; then
  if [ -f "$base/ciadpi" ]; then cp "$base/ciadpi" "$folder/"; fi
  if [ -f "$base/tpws" ]; then cp "$base/tpws" "$folder/"; fi
  codesign --force --deep --sign - "$base/GoyDPI.app"
  set -- "$name/GoyDPI.app" "$name/THIRD-PARTY.txt"
  if [ -f "$base/LICENSE-zapret.txt" ]; then set -- "$@" "$name/LICENSE-zapret.txt"; fi
  if [ -f "$base/LICENSE-ByeDPI.txt" ]; then set -- "$@" "$name/LICENSE-ByeDPI.txt"; fi
else
  set -- "$name"
fi
COPYFILE_DISABLE=1 tar -C dist -czf "dist/$name.tar.gz" "$@"
