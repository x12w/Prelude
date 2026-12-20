#!/usr/bin/env bash
# Pass a directory containing signed releases. This test never contacts a server.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
export PRELUDE_RELEASES="$(cd "$1" && pwd)"
export PRELUDE_REFERENCE="$(mktemp -d)"
trap 'rm -rf "$PRELUDE_REFERENCE"' EXIT
cd "$root"
javac -encoding UTF-8 -d "$PRELUDE_REFERENCE" android/src/com/shurufa/ime/{LanguageNetwork,DailyCompact,RecurrentNetwork}.java platforms/tests/CheckNetworks.java
java -cp "$PRELUDE_REFERENCE" com.shurufa.ime.CheckNetworks "$PRELUDE_REFERENCE" "$PRELUDE_RELEASES"/languages-{stable-1,beta-6}/*.plp
cargo test --manifest-path platforms/Cargo.toml --release --locked --lib -- --nocapture
