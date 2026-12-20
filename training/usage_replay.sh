#!/usr/bin/env bash
# Compare only the dictionary prior. Reuse the same Android code and cases.
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/.." && pwd)
if (( $# != 1 )); then
    echo "Usage: $0 NEW_RESULT_DIRECTORY" >&2
    exit 2
fi
mkdir -p "$(dirname "$1")"
mkdir "$1"
out=$(cd "$1" && pwd)
cd "$root"
jar=${ORT:-"$root/android/jvmtest/onnxruntime-1.20.0.jar"}
printf '%s  %s\n' c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$jar" | sha256sum --quiet -c -
test -s prediction/frequency-zh.bin
grep '  frequency-zh.bin$' android/models/prediction.sha256 | (cd prediction && sha256sum --quiet -c -)
python3 -B training/usage_eval.py >"$out/cases.tsv"
mkdir "$out/classes"
javac --release 8 -nowarn -encoding UTF-8 -sourcepath android/src -cp "$jar" \
    -d "$out/classes" android/jvmtest/PredictionEval.java
for mode in before after; do
    options=()
    if [[ $mode == before ]]; then options+=(-DnoFrequency=true); fi
    java -Xmx1600m -cp "$out/classes:$jar" -Ddeferred=true -DfirstFrameTiming=true \
        "${options[@]}" -Doutcomes="$out/$mode.ranks" com.shurufa.ime.PredictionEval \
        data "$out/cases.tsv" prediction >"$out/$mode.log"
done
python3 -B training/usage_eval.py --compare "$out/before.ranks" "$out/after.ranks" | tee "$out/comparison.tsv"
