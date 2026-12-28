#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
[[ $(uname -s) == Darwin ]] || { echo "Требуется macOS" >&2; exit 1; }
for tool in cargo rustc python3; do
  command -v "$tool" >/dev/null || { echo "Не найден $tool" >&2; exit 1; }
done
export CARGO_TARGET_DIR="$PWD/target"
cargo build --release --offline
cargo test --offline
python3 feedback.py --binary "$PWD/target/release/goydpi-core" "$@"
