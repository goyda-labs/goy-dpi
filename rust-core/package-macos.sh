#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
export CARGO_TARGET_DIR="$PWD/target"
for arch in aarch64 x86_64; do
  cargo build --release --offline --locked --target "$arch-apple-darwin"
done
mkdir -p dist
package=$(mktemp -d "$PWD/target/package.XXXXXXXX")
trap 'rm -rf "$package"' EXIT
bin="$package/goydpi-core"
lipo -create target/{aarch64,x86_64}-apple-darwin/release/goydpi-core -output "$bin"
lipo -archs "$bin"
for arch in arm64 x86_64; do
  lipo "$bin" -verify_arch "$arch"
done
codesign --force --sign - "$bin"
codesign --verify --all-architectures "$bin"
mkdir "$package/tests"
cp README.md rules.txt examples.txt catalog.py feedback.py "$package/"
cp tests/*.py "$package/tests/"
python3 -B "$package/feedback.py" --output dist/universal-report.json
COPYFILE_DISABLE=1 tar -czf dist/goydpi-macos-universal.tar.gz -C "$package" .
