#!/bin/sh
# Build the two unprivileged engines from pinned source revisions.
set -eu
cd "$(dirname "$0")"
platform=$(go env GOOS)
arch=$(go env GOARCH)
out="$PWD/dist/goydpi-$platform-$arch"
mkdir -p "$out"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
fetch_source(){
 git init -q "$stage/$1"
 git -C "$stage/$1" fetch --quiet --depth=1 "https://github.com/$2.git" "$3"
 git -C "$stage/$1" checkout --quiet --detach FETCH_HEAD
 test "$(git -C "$stage/$1" rev-parse HEAD)" = "$3"
}
fetch_source byedpi hufrea/byedpi 7efde1b1296eaaa187b70e951894dde17527489c
fetch_source zapret bol-van/zapret 5fa754d03113d290e6ce30dc9d0d08aa9d481612
make -C "$stage/byedpi"
if [ "$platform" = darwin ]; then
 make -C "$stage/zapret/tpws" mac
else
 make -C "$stage/zapret/tpws"
fi
cp "$stage/byedpi/ciadpi" "$stage/zapret/tpws/tpws" "$out/"
cp "$stage/byedpi/LICENSE" "$out/LICENSE-ByeDPI.txt"
cp "$stage/zapret/docs/LICENSE.txt" "$out/LICENSE-zapret.txt"
