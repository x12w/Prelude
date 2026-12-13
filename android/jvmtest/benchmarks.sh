#!/usr/bin/env bash
# Reproduce the fixed historical, current, dictionary and consent comparisons.
# CACHE contains public source text. Only aggregates and fingerprints go into OUT.
set -euo pipefail
umask 077
if (( $# < 5 )); then
  echo "Usage: $0 BASE_CHECKOUT DATA ORT_1_20_JAR CACHE OUT [--fetch] [--new-snapshot]" >&2
  exit 2
fi
base=$(realpath "$1")
data=$(realpath "$2")
jar=$(realpath "$3")
mkdir -p "$4" "$5"
cache=$(realpath "$4")
out=$(realpath "$5")
shift 5
for arg in "$@"; do
  case "$arg" in --fetch|--new-snapshot) ;; *) echo "Bad option $arg" >&2; exit 2 ;; esac
done
if [[ -e "$base/prediction/context.tsv" || ! -r "$base/android/src/com/shurufa/ime/Engine.java" ]]; then
  echo "Expected the original source tree (4f79b99) as BASE_CHECKOUT." >&2
  exit 2
fi
printf '%s  %s\n' c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$jar" | sha256sum --quiet -c -
here=$(cd "$(dirname "$0")" && pwd)
cd "$here/../.."
py=${PYTHON:-python3}
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for split in dev test; do
  echo "Preparing the $split prediction and authorization tasks" >&2
  "$py" -B training/prediction_eval.py --data "$data" --cache "$cache" --split "$split" --out "$tmp/$split.tsv" "$@"
  "$py" -B training/learning_eval.py --cache "$cache" --split "$split" --out "$tmp/learn-$split.tsv" "$@"
done
(cd "$tmp" && sha256sum dev.tsv test.tsv learn-dev.tsv learn-test.tsv) > "$out/tasks.sha256"
for split in dev test; do
  echo "Evaluating $split with both engines" >&2
  bash "$here/compare.sh" "$base" "$data" "$jar" "$tmp/$split.tsv" -Doutcomes="$tmp/$split-before.tsv" > "$out/$split-before.tsv"
  bash "$here/compare.sh" . "$data" "$jar" "$tmp/$split.tsv" -Doutcomes="$tmp/$split-after.tsv" > "$out/$split-after.tsv"
  echo "Verifying $split authorization, reload, refresh and revocation" >&2
  bash "$here/learning.sh" "$data" "$jar" "$tmp/learn-$split.tsv" > "$out/learning-$split.tsv"
done
pack=prediction/examples/Prelude.tsv
echo "Measuring the optional 140-term pack on general text and dictionary lookups" >&2
bash "$here/compare.sh" . "$data" "$jar" "$tmp/test.tsv" -Dwordpack="$pack" -Doutcomes="$tmp/test-with-pack.tsv" > "$out/test-with-pack.tsv"
paired() {
  "$py" -B training/paired_predictions.py --dev "$tmp/dev.tsv" --test "$tmp/test.tsv" --data "$data" \
    --before "$tmp/$1.tsv" --after "$tmp/$2.tsv" --out "$out/$3.tsv"
}
paired test-before test-after paired
paired test-after test-with-pack paired-pack
javac --release 8 -nowarn -encoding UTF-8 -cp "$jar" -sourcepath android/src -d "$tmp" "$here/PackEval.java"
java -Xmx2g -cp "$tmp:$jar" com.shurufa.ime.PackEval "$data" prediction "$pack" > "$out/extended.tsv"
echo "Complete. Summary tables are in $out" >&2
