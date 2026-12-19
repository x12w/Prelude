#!/usr/bin/env bash
# Keep transcripts and individual outcomes in a private, local output folder.
set -euo pipefail
umask 077
if (( $# != 3 )); then
    echo "Usage: $0 PREVIOUS_TREE GENERATED_CASES NEW_OUTPUT" >&2
    exit 2
fi
baseline=$(realpath "$1")
cases=$(realpath "$2")
mkdir "$3"
out=$(realpath "$3")
root=$(cd "$(dirname "$0")/../.." && pwd)
jar=${ORT:-"$root/android/jvmtest/onnxruntime-1.20.0.jar"}
jar=$(realpath "$jar")
printf '%s  %s\n' c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$jar" | sha256sum --quiet -c -
python=${PYTHON:-python3}
for version in before after; do
    repo=$root
    if [[ "$version" == before ]]; then repo=$baseline; fi
    classes="$out/$version"
    mkdir "$classes"
    # Identical harness, vocabulary, runtime and test order. Load each tree's own models.
    javac --release 8 -nowarn -encoding UTF-8 -cp "$jar" -sourcepath "$repo/android/src" \
        -d "$classes" "$root"/android/jvmtest/{PredictionEval,EnglishChatReplay}.java
    runtime=(java -Xmx1600m -cp "$classes:$jar")
    for name in test-chat checks formal topics; do
        echo "Replaying $name ($version)"
        file=$name
        extra=()
        if [[ "$name" == formal ]]; then
            file=checks
            extra+=(-Dformal=true)
        fi
        "${runtime[@]}" -Ddeferred=true -DcharacterMetrics=true -DpairedEdits=true -DcheckTaps=true \
            "${extra[@]}" -Doutcomes="$out/$name-$version.tsv" com.shurufa.ime.PredictionEval \
            "$root/data" "$cases/$file.tsv" "$repo/prediction" >"$out/$name-$version.log" 2>&1
    done
    echo "Replaying English ($version)"
    java -Xmx640m -cp "$classes:$jar" com.shurufa.ime.EnglishChatReplay "$root/data" "$repo/prediction" \
        "$root/training/spoken/english-checks.txt" daily.valid daily.test diabla.test test general.test \
        >"$out/english-$version.tsv"
done
report() {
    local name=$1
    shift
    "$python" -B "$root/training/spoken/report.py" "$cases/$name.tsv" \
        "$out/$name-before.tsv" "$out/$name-after.tsv" "$@"
}
report test-chat | tee "$out/results.tsv"
report test-chat --distinct >"$out/distinct.tsv"
report test-chat --by-source >"$out/sources.tsv"
report checks --by-source >"$out/authored.tsv"
report topics --by-source >"$out/topics.tsv"
cmp "$out/formal-before.tsv" "$out/formal-after.tsv"
echo "Chat preference disabled: unchanged. See $out for details."
