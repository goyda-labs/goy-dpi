#!/usr/bin/env bash
set -euo pipefail
umask 022
cd "$(dirname "$0")/.."
[[ $(uname -sm) == 'Linux x86_64' ]] || { echo "Ubuntu amd64 required"; exit 1; }
cargo build --manifest-path rust-core/Cargo.toml -p goydpi-ffi --locked --release --offline
out="$PWD/ubuntu/dist"
mkdir -p "$out"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
base=$stage/pkg
app=$base/usr/lib/goydpi-test
mkdir -p "$app" "$base/DEBIAN" "$base/usr/bin" "$base/usr/share/applications" "$base/usr/share/pixmaps"
install -m 755 ubuntu/client.py "$app/goydpi-test"
install -m 644 rust-core/target/release/libgoydpi_ffi.so desktop/assets/icon.png ubuntu/README.md "$app/"
ln -s ../lib/goydpi-test/goydpi-test "$base/usr/bin/goydpi-test"
cp "$app/icon.png" "$base/usr/share/pixmaps/goydpi-test.png"
cat > "$base/usr/share/applications/goydpi-test.desktop" <<'DESKTOP'
[Desktop Entry]
Name=GoyDPI Test
Comment=Локальный SOCKS5 на Rust
Type=Application
Exec=/usr/bin/goydpi-test
Icon=goydpi-test
Terminal=false
Categories=Network;Utility;
DESKTOP
cat > "$base/DEBIAN/control" <<'CONTROL'
Package: goydpi-test
Version: 0.2.0-1
Architecture: amd64
Maintainer: GoyDPI <goydpi@users.noreply.github.com>
Depends: python3 (>= 3.9), python3-gi, gir1.2-gtk-4.0, curl, libc6 (>= 2.34), libgcc-s1
Description: GoyDPI GTK test console with embedded Rust SOCKS5 library
CONTROL
"$base/usr/bin/goydpi-test" --self-test
dpkg-deb --root-owner-group -Zxz --build "$base" "$out/goydpi-test_0.2.0-1_amd64.deb"
tar -C "$base/usr/lib" -czf "$out/goydpi-test-linux-amd64.tar.gz" goydpi-test
mkdir "$stage/portable"
tar xzf "$out/goydpi-test-linux-amd64.tar.gz" -C "$stage/portable"
dpkg-deb -x "$out/goydpi-test_0.2.0-1_amd64.deb" "$stage/deb"
for bin in "$stage/portable/goydpi-test/goydpi-test" "$stage/deb/usr/bin/goydpi-test"; do
    "$bin" --self-test
    if [[ ${1:-} == --test-ui ]]; then
        timeout 25 xvfb-run -a "$bin" --test-ui
    fi
done
(cd "$out" && sha256sum goydpi-test_0.2.0-1_amd64.deb goydpi-test-linux-amd64.tar.gz > SHA256SUMS)
