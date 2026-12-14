#!/usr/bin/env bash
# Compare the Android recognizers on fixed inputs. Keep messages outside both checkouts.
set -euo pipefail
umask 077
if (( $# < 5 || $# > 6 )) || [[ -n ${6:-} && ${6:-} != --fetch ]]; then
  echo "Usage: $0 BASELINE DATA ORT_JAR CACHE OUT [--fetch]" >&2
  exit 2
fi
here="$(cd "$(dirname "$0")" && pwd)"
root=$(realpath "$here/../..")
base=$(realpath "$1")
data=$(realpath "$2")
ort=$(realpath "$3")
cache=$(realpath -m "$4")
out=$(realpath -m "$5")
for tree in "$base" "$root"; do
  [[ -r "$tree/android/src/com/shurufa/ime/Engine.java" ]] || { echo "Missing Engine in $tree" >&2; exit 2; }
  for dest in "$cache" "$out"; do
    if [[ "$dest/" == "$tree/"* ]]; then
      echo "Keep cached text and results outside the checkouts." >&2
      exit 2
    fi
  done
done
[[ -r "$ort" && -r "$data/lm/model.onnx" && -r "$root/prediction/candidates.onnx" ]]
mkdir -p "$cache" "$out"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export PYTHONDONTWRITEBYTECODE=1
cd "$root"
python3 training/dual_eval.py --cache "$cache" --split test --extra-openings 4800 \
  --out "$tmp/dual.tsv" --nine "$tmp/nine.tsv" --keys "$tmp/keys.tsv" "${@:6}"
python3 training/classic_eval.py --cache "$cache" --lexicon "$data/lexicon.tsv" \
  --out "$tmp/classics.tsv" "${@:6}"
python3 training/initials_eval.py --cache "$cache" --split test --out "$tmp/formal.tsv" "${@:6}"
python3 training/incomplete_inputs.py --data "$data" --out "$tmp/train.tsv"
python3 training/incomplete_inputs.py --data "$data" --held-out "$tmp/train.tsv" --limit 6000 --out "$tmp/held.tsv"
cat "$tmp/held.tsv" >> "$tmp/formal.tsv"
# The first 400 sentence examples were reserved for validation.
awk -F '\t' 'NR>400 {print "cc0-general\tsentence\t"$2"\t"$4"\t"$3}' "$data/open_test.tsv" >> "$tmp/formal.tsv"
(cd "$tmp" && sha256sum dual.tsv nine.tsv keys.tsv classics.tsv formal.tsv) > "$out/dual.sha256"
for group in formal nine classics dual; do
  echo "Checking $group" >&2
  for side in before after; do
    source_tree=$root
    if [[ $side == before ]]; then source_tree=$base; fi
    bash "$here/compare.sh" "$source_tree" "$data" "$ort" "$tmp/$group.tsv" \
      -Ddeferred=true > "$out/$group-$side.tsv"
  done
done
bash "$here/keys.sh" "$data" "$ort" "$tmp/keys.tsv" "$tmp/nine.tsv" > "$out/touch.tsv"
echo "Summaries are in $out"
