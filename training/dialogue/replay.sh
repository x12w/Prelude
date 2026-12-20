#!/usr/bin/env bash
# One local harness, the same cases in the same order on each tree.
set -euo pipefail
umask 077
if (( $# < 3 )); then
    echo "Usage: $0 PREVIOUS_TREE CASES NEW_RESULTS [android|desktop|mobile|all] [SUITE ...]" >&2
    exit 2
fi
root=$(cd "$(dirname "$0")/../.." && pwd)
old=$(realpath "$1")
cases=$(realpath "$2")
out=$(realpath -m "$3")
mode=${4:-all}
python=${PYTHON:-python3}
jar=${ORT:-"$root/android/jvmtest/onnxruntime-1.20.0.jar"}
data=${DATA:-"$root/data"}
suites=(test-chat test-mix test-varied test-prefix test-ending test-running test-compose
        test-brief test-common test-unseen test-controls test-cold test-long test-blends test-whole checks topics coverage contexts)
if [[ -e "$cases/external.tsv" ]]; then suites+=(external); fi
if (( $# > 4 )); then suites=("${@:5}"); fi
case "$mode" in
    android|desktop|mobile) modes=("$mode") ;;
    all) modes=(android desktop mobile) ;;
    *) echo "Expected android, desktop, mobile or all" >&2; exit 2 ;;
esac
for name in "${suites[@]}"; do
    [[ $name =~ ^[a-zA-Z0-9_-]+$ && -s "$cases/$name.tsv" ]] || {
        echo "Missing or invalid replay suite $name" >&2; exit 2;
    }
done
export PYTHONDONTWRITEBYTECODE=1
if [[ ${DIALOGUE_TRIALS:-0} == 1 ]]; then
    if [[ $mode != all || " ${suites[*]} " != *" coverage "* ]]; then
        echo "The optional trial table needs all profiles and the coverage suite." >&2
        exit 2
    fi
    "$python" -c 'import pypinyin, jieba'
fi
mkdir "$out"
cache=$(mktemp -d)
trap 'rm -rf "$cache"' EXIT
pairs=()
if [[ $mode == all || $mode == android ]]; then
    printf '%s  %s\n' c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$jar" | sha256sum --quiet -c -
fi
for version in before after; do
    tree=$old
    if [[ $version == after ]]; then tree=$root; fi
    classes="$cache/$version/java"
    target="$cache/$version/rust"
    for suite in "${suites[@]}"; do
        sha256sum "$cases/$suite.tsv" >> "$cache/$version.sha256"
    done
    for profile in "${modes[@]}"; do
        resources="$cache/$version/$profile"
        if [[ $profile == android ]]; then
            mkdir -p "$classes"
            javac --release 8 -nowarn -encoding UTF-8 -cp "$jar" -sourcepath "$tree/android/src" \
                -d "$classes" "$root/android/jvmtest/PredictionEval.java"
        else
            if [[ ! -x "$target/release/native-eval" ]]; then
                cargo build --locked --release --no-default-features --bin native-eval \
                    --manifest-path "$tree/engine/Cargo.toml" --target-dir "$target" --jobs 3
            fi
            flags=(--nine)
            width=6
            if [[ $profile == desktop ]]; then
                flags=(--desktop "$data/desktop.bin" --spelling "$data/spelling.bin")
                width=24
            fi
            "$python" "$tree/platforms/prepare.py" "$resources" --data "$data" "${flags[@]}"
        fi
        for suite in "${suites[@]}"; do
            echo "$version $profile $suite"
            ranks="$cache/$profile-$version-$suite.tsv"
            if [[ $profile == android ]]; then
                java -Xmx1250m -XX:+UseSerialGC -XX:ActiveProcessorCount=4 -cp "$classes:$jar" \
                    -Ddeferred=true -DcharacterMetrics=true -DpairedEdits=true -DcheckTaps=true \
                    -DcandidateDigest=true -DfirstFrameTiming=true "-Doutcomes=$ranks" \
                    com.shurufa.ime.PredictionEval "$data" "$cases/$suite.tsv" "$tree/prediction" \
                    > "$out/$profile-$version-$suite.log" 2>&1
            else
                "$target/release/native-eval" "$resources" "$width" --outcomes \
                    < "$cases/$suite.tsv" > "$ranks"
            fi
        done
    done
done
cmp "$cache/before.sha256" "$cache/after.sha256"
for profile in "${modes[@]}"; do
    pairs+=(--pair "$profile" "$cache/$profile-before-{task}.tsv" "$cache/$profile-after-{task}.tsv")
done
"$python" "$root/training/dialogue/report.py" "$cases" "$out/results.tsv" \
    --sources "${pairs[@]}" --tasks "${suites[@]}"
for suite in "${suites[@]}"; do (cd "$cases" && sha256sum "$suite.tsv"); done > "$out/cases.sha256"
if [[ ${DIALOGUE_TRIALS:-0} == 1 ]]; then
    "$python" "$root/training/dialogue/trials.py" "$cases/coverage.tsv" "$cache" "$out/Prelude-Try.tsv"
fi
echo "Saved paired aggregate counts in $out/results.tsv"
