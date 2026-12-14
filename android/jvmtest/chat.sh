#!/usr/bin/env bash
# Use the current harness for both source trees. Never copy dialog text to result files.
set -euo pipefail
umask 077
if [[ $# -lt 5 || $# -gt 6 || ${6:-} != "" && ${6:-} != --fetch ]]; then
  echo "Usage: $0 BASELINE DATA ORT_JAR CACHE OUT [--fetch]" >&2
  exit 2
fi
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
old=$(realpath "$1")
data=$(realpath "$2")
ort=$(realpath "$3")
cache=$(realpath -m "$4")
out=$(realpath -m "$5")
for tree in "$root" "$old"; do
  [[ -f "$tree/android/src/com/shurufa/ime/Engine.java" ]] || { echo "Missing Engine in $tree" >&2; exit 2; }
  for dir in "$cache" "$out"; do
    if [[ "$dir/" == "$tree/"* ]]; then
      echo "Choose cache and output paths outside the source trees." >&2
      exit 2
    fi
  done
done
[[ -f "$ort" && -f "$data/lm/model.onnx" && -f "$root/prediction/chat.tsv" ]]
mkdir -p "$out" "$cache"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export PYTHONDONTWRITEBYTECODE=1
for split in valid test; do
  python3 "$root/training/chat_eval.py" --cache "$cache" --split "$split" \
    --out "$work/$split.tsv" "${@:6}"
done
for label in before after; do
  tree=$root
  if [[ "$label" == before ]]; then tree=$old; fi
  bash "$here/compare.sh" "$tree" "$data" "$ort" "$work/test.tsv" \
    -Ddeferred=true "-Doutcomes=$work/$label.ranks" >"$work/$label.tsv"
done
python3 "$root/training/chat_report.py" --tasks "$work/test.tsv" --valid "$work/valid.tsv" \
  --before "$work/before.ranks" --after "$work/after.ranks" >"$work/paired.tsv"
src="$root/android/src"
javac --release 8 -nowarn -encoding UTF-8 -cp "$ort" -sourcepath "$src" -d "$work" \
  "$src"/com/shurufa/ime/{Engine,UserModel,Neural}.java "$here"/{PredictionEval,ChoiceEval}.java
java -Xmx2g -cp "$work:$ort" com.shurufa.ime.ChoiceEval \
  "$data" "$work/test.tsv" "$root/prediction" >"$work/learning.tsv"
for label in before after; do
  tree=$root
  if [[ "$label" == before ]]; then tree=$old; fi
  bash "$here/audit/emoji.sh" "$tree" "$data" "$ort" >"$work/emoji-$label.tsv"
done
for label in before after paired learning emoji-before emoji-after; do
  cp "$work/$label.tsv" "$out/$label.tsv"
done
echo "Aggregate results in $out"
cat "$out/paired.tsv"
