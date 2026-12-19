#!/usr/bin/env bash
# Alternate the same two engines without running concurrent benchmarks.
set -euo pipefail
umask 077
if (( $# < 2 || $# > 3 )) || [[ $# == 3 && $3 != --nine-long ]]; then
    echo "Usage: $0 PREVIOUS_TREE GENERATED_CASES [--nine-long]" >&2
    exit 2
fi
baseline=$(realpath "$1")
cases=$(realpath "$2")
root=$(cd "$(dirname "$0")/../.." && pwd)
jar=${ORT:-"$root/android/jvmtest/onnxruntime-1.20.0.jar"}
printf '%s  %s\n' c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$jar" | sha256sum --quiet -c -
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# 200 warmups per task, then 500 measured samples. Use only the validation set.
awk -F '\t' 'BEGIN {OFS=FS}
    $1=="lccc" && n[$2]<700 {
        $1=(++n[$2]<=200 ? "warm" : "measured")
        print
    }' "$cases/valid-chat.tsv" >"$tmp/sample.tsv"
expected=11
if [[ "${3:-}" == --nine-long ]]; then
    # Preserve the length distribution for LCCC. The source file is sorted
    # into length bands, so sample at evenly spaced offsets across all bands.
    awk -F '\t' 'BEGIN {OFS=FS}
        $1 ~ /^lccc-/ && $2=="t9_initial" { rows[n++]=$0 }
        END {
            if (n<700) exit 1
            for (i=0;i<700;i++) {
                # 313 is coprime to 700. Warmup also sees every length band.
                $0=rows[int(((i*313)%700+0.5)*n/700)]
                $1=i<200 ? "warm" : "measured"
                $2="t9_long"
                print
            }
        }' "$cases/valid-long.tsv" >>"$tmp/sample.tsv"
    expected=13
fi
for version in before after; do
    repo=$root
    if [[ "$version" == before ]]; then repo=$baseline; fi
    mkdir "$tmp/$version"
    javac --release 8 -nowarn -encoding UTF-8 -cp "$jar" -sourcepath "$repo/android/src" \
        -d "$tmp/$version" "$root/android/jvmtest/PredictionEval.java"
done
printf 'run\tversion\tphase\ttask\tn\tp50_ms\tp95_ms\n'
run=0
for version in before after after before; do
    run=$((run+1))
    repo=$root
    if [[ "$version" == before ]]; then repo=$baseline; fi
    java -Xmx1600m -cp "$tmp/$version:$jar" -Ddeferred=true -DfirstFrameTiming=true com.shurufa.ime.PredictionEval \
        "$root/data" "$tmp/sample.tsv" "$repo/prediction" >"$tmp/run.tsv"
    awk -F '\t' -v run="$run" -v version="$version" -v expected="$expected" 'BEGIN {OFS=FS}
        $1 ~ /^measured(-first)?$/ && $3==500 {
            print run,version,($1=="measured" ? "total" : "first"),$2,$3,$8,$9
            n++
        }
        END { if(n!=expected) exit 1 }' "$tmp/run.tsv"
done
