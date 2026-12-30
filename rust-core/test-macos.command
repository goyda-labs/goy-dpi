#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
[[ $(uname -s) == Darwin ]] || { echo "Требуется macOS" >&2; exit 1; }
for tool in cargo rustc python3 swiftc; do
  command -v "$tool" >/dev/null || { echo "Не найден $tool" >&2; exit 1; }
done
export CARGO_TARGET_DIR="$PWD/target"
cargo build --release --offline
cargo test --offline
bash ffi/swift/test.sh
python3 ffi/sdk/test_contract.py
python3 ffi/sdk/package.py
python3 tests/strategy_corpus.py --ffi target/release/goydpi-core
python3 feedback.py --binary "$PWD/target/release/goydpi-core" "$@"
