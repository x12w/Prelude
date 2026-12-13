#!/usr/bin/env bash
# compare.sh <project> <data> <onnxruntime.jar> <tasks.tsv> [JVM arguments ...]
set -euo pipefail
src="$(realpath "$1")/android/src/com/shurufa/ime"
assets="$(realpath "$1")/prediction"
test_dir=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
if [ ! -f "$assets/context.tsv" ]; then assets=-; fi
javac --release 8 -nowarn -encoding UTF-8 -cp "$3" -sourcepath "$src/../../../" -d "$tmp" \
  "$src"/{Engine,UserModel,Neural}.java "$test_dir/PredictionEval.java"
java -Xmx2g -cp "$tmp:$3" "${@:5}" com.shurufa.ime.PredictionEval "$2" "$4" "$assets"
