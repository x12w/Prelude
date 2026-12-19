#!/usr/bin/env bash
# Same evaluation code on both engines. Keep utterances, identifiers and traces private.
set -euo pipefail
umask 077
if (( $# < 3 )); then
    echo "Usage: $0 PREVIOUS_TREE GENERATED_CASES NEW_OUTPUT [android|ios|all] [SET ...]" >&2
    exit 2
fi
base=$(realpath "$1")
cases=$(realpath "$2")
target=${4:-all}
root=$(cd "$(dirname "$0")/../.." && pwd)
python=${PYTHON:-python3}
sets=(checks test-chat test-novel test-long test-cold test-controls test-whole)
if [[ -f "$cases/test-cped.tsv" ]]; then sets+=(test-cped); fi
sets+=(test-blends)
if [[ -f "$cases/test-replies.tsv" ]]; then sets+=(test-replies); fi
if (( $# > 4 )); then sets=("${@:5}"); fi
[[ "$target" =~ ^(android|ios|all)$ ]] || exit 2
for set in "${sets[@]}"; do
    [[ "$set" =~ ^[a-z-]+$ && -s "$cases/$set.tsv" ]] || { echo "Invalid or missing set $set" >&2; exit 2; }
done
mkdir "$3"
out=$(realpath "$3")
if [[ "$target" != ios ]]; then
    jar=$(realpath "${ORT:-$root/android/jvmtest/onnxruntime-1.20.0.jar}")
    printf '%s  %s\n' c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$jar" | sha256sum --quiet -c -
    for version in before after; do
        repo=$root
        if [[ "$version" == before ]]; then repo=$base; fi
        classes="$out/android-$version"
        mkdir "$classes"
        javac --release 8 -nowarn -encoding UTF-8 -cp "$jar" -sourcepath "$repo/android/src" \
            -d "$classes" "$root/android/jvmtest/PredictionEval.java"
        if [[ "$version" == after ]]; then
            javac --release 8 -nowarn -encoding UTF-8 -cp "$classes:$jar" -d "$classes" \
                "$root/android/jvmtest/NineInitialsTest.java"
            java -Xmx1900m -cp "$classes:$jar" com.shurufa.ime.NineInitialsTest "$root/data" "$repo/prediction"
        fi
        for name in "${sets[@]}" formal; do
            args=()
            file=$name
            if [[ "$name" == formal ]]; then
                file=checks
                args=(-Dformal=true)
            fi
            log="$out/$version-$name"
            echo "Android $version $name"
            java -Xmx1900m -cp "$classes:$jar" -Ddeferred=true -DcharacterMetrics=true -DpairedEdits=true \
                -DfirstFrameTiming=true -DcandidateDigest=true -DcheckTaps=true -Doutcomes="$log.tsv" "${args[@]}" \
                com.shurufa.ime.PredictionEval "$root/data" "$cases/$file.tsv" "$repo/prediction" >"$log.log" 2>&1
        done
    done
    cmp "$out/before-formal.tsv" "$out/after-formal.tsv"
    "$python" -B "$root/training/spoken/nine_report.py" "$cases" "$out" before after "${sets[@]}" >"$out/android.tsv"
fi
if [[ "$target" != android ]]; then
    for version in before after; do
        repo=$root
        args=(--nine)
        if [[ "$version" == before ]]; then repo=$base; args=(); fi
        build="$out/build-$version"
        assets="$out/ios-$version"
        "$python" -B "$repo/platforms/prepare.py" "$assets" --data "$root/data" "${args[@]}"
        cargo build --release --lib --locked --no-default-features --target-dir "$build" \
            --manifest-path "$repo/engine/Cargo.toml"
        # In particular, apply the same numeric conversion for t9_initial on both versions.
        rustc --edition=2021 -O "$root/engine/src/bin/native-eval.rs" \
            --extern shurufa_engine="$build/release/libshurufa_engine.rlib" \
            -L "dependency=$build/release/deps" -o "$build/replay"
        for name in "${sets[@]}"; do
            echo "Native core (iOS data) $version $name"
            "$build/replay" "$assets" 6 --outcomes <"$cases/$name.tsv" \
                >"$out/ios-$version-$name.tsv" 2>"$out/ios-$version-$name.log"
        done
    done
    "$python" -B "$root/training/spoken/nine_report.py" "$cases" "$out" ios-before ios-after "${sets[@]}" >"$out/ios.tsv"
fi
