#!/bin/sh
set -eu
# Run after build.sh on Linux with dpkg-deb installed.
src=${1:-dist/goydpi-linux-amd64}
out=${2:-dist}
version=${3:-1.4.2-1}
case "$version" in ""|*[!0-9a-z.~+-]*) exit 2;; esac
test -x "$src/goydpi"
test -x "$src/GoyDPI.sh"
mkdir -p "$out"
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
chmod 755 "$d"
mkdir -p "$d/DEBIAN" "$d/opt/goydpi" "$d/usr/bin" "$d/usr/share/applications"
cp -R "$src/." "$d/opt/goydpi/"
cat >"$d/DEBIAN/control" <<DESC
Package: goydpi
Version: $version
Architecture: amd64
Maintainer: GoyDPI local build <automation@goydpi.invalid>
Depends: python3, python3-gi, gir1.2-gtk-3.0, gir1.2-webkit2-4.1, ca-certificates, xdg-utils, iputils-ping, mono-runtime, mono-libraries | libmono-system-core4.0-cil, iproute2, pkexec, nftables
Suggests: goydpi-awg
Description: GoyDPI desktop client for Linux
DESC
cat >"$d/usr/bin/goydpi" <<'RUN'
#!/bin/sh
export MONO_ENV_OPTIONS="${MONO_ENV_OPTIONS:---interp}"
exec /opt/goydpi/GoyDPI.sh "$@"
RUN
chmod 755 "$d/usr/bin/goydpi"
cat >"$d/usr/share/applications/goydpi.desktop" <<'ENTRY'
[Desktop Entry]
Type=Application
Name=GoyDPI
StartupWMClass=goydpi
Icon=/opt/goydpi/icon.png
Exec=/usr/bin/goydpi
Terminal=false
Categories=Network;
ENTRY
dpkg-deb --root-owner-group -Zgzip -z3 --build "$d" "$out/goydpi_${version}_amd64.deb"
