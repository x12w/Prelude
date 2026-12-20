#!/usr/bin/env bash
# Arg: local onnxruntime Java JAR matching android/build-preview.sh.
set -euo pipefail
jar="$(realpath "$1")"
cd "$(dirname "$0")/../.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
javac -cp "$jar" -encoding UTF-8 -d "$work" android/src/com/shurufa/ime/HwCnn.java platforms/tests/CheckInk.java
java -cp "$work:$jar" com.shurufa.ime.CheckInk "$work/reference"
PYTHONPATH=platforms python3 -c 'from pathlib import Path; from ink import build; import sys; build(Path("android/models"), Path(sys.argv[1]))' "$work/ink.bin"
cp prediction/hand-readings.tsv "$work/"
PRELUDE_INK_TEST="$work" cargo test --manifest-path engine/Cargo.toml --lib --no-default-features --locked --release ink::tests::mobile_graph -- --nocapture --ignored
