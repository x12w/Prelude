#!/usr/bin/env bash
# Execute a reproducible stage in a separate work directory. Never installs or publishes assets.
set -euo pipefail
stage=${1:?stage required}
mkdir -p "${2:?work directory required}"
work=$(realpath "$2")
shift 2
cd "$(dirname "$0")/../.."
D=training/daily
P=${DATA_PY:-python3}
T=${TRAIN_PY:-python3}
G=${GPU_PY:-$T}
device=${DEVICE:-cuda}
raw=$work/raw
out=$work/out
base=$work/original
assets=$work/assets
exp=$work/experiments
zh=$out/zh
en=$out/en
vocab=$zh/pack/vocab.txt
lex=$work/lexical
reports=$work/reports
codes=(ja ko es de pt ru fr)
keybase=-
mkdir -p "$raw" "$out" "$assets" "$exp" "$reports" "$lex"
export PYTHONDONTWRITEBYTECODE=1 OPENBLAS_NUM_THREADS=1 MKL_NUM_THREADS=1 OMP_NUM_THREADS=1
export CUBLAS_WORKSPACE_CONFIG=:4096:8

fit_pack() {
    local code=$1 words keys
    local -a model=(--attention --batch 88 --threads 3 --lr .00225 --checks 10)
    case "$code" in
        ja) words=16500; keys=14000 ;;
        ko) words=16800; keys=25600; model=() ;;
        es|pt) words=22500; keys=22400 ;;
        ru) words=35000; keys=31200 ;;
        de|fr) words=28000; keys=28000 ;;
        *) echo "Unsupported language pack $code" >&2; return 2 ;;
    esac
    "$T" "$D/fit.py" "$out/$code" keys --steps "$keys"
    "$T" "$D/fit.py" "$out/$code" words --steps "$words" "${model[@]}"
}

case "$stage" in
    fetch)
        "$P" "$D/sources.py" "$raw" --fetch "$@"
        ;;
    original)
        # Tatoeba and Unicode snapshots already pinned by training/languages.
        for code in "${codes[@]}"; do
            "$P" training/languages/prepare.py data/languages/v1/raw "$base/v1" "$code"
        done
        "$P" training/languages/korean.py data/languages/v2/raw "$base/v1/ko" "$base/v2"
        ;;
    projection)
        stock=${1:?pass the e639cd7 checkout as the third argument}
        "$T" "$D/project.py" "$stock/prediction/candidates.onnx" "$assets/candidates.onnx"
        ;;
    prepare)
        "$P" "$D/sources.py" "$raw"
        "$P" "$D/mandarin.py" "$raw" "$out" --workers "${WORKERS:-4}"
        "$P" "$D/english.py" "$raw" "$out"
        for code in "${codes[@]}"; do
            orig=$base/v1/$code
            if [[ "$code" == ko ]]; then orig=$base/v2/out/ko; fi
            "$P" "$D/extend.py" "$raw" "$orig" "$out" "$code"
        done
        "$P" "$D/independent.py" "$raw" "$out"
        "$T" "$D/builtin.py" "$zh"
        "$T" "$D/builtin.py" "$en"
        "$P" "$D/english_lengths.py" "$raw" "$work" --supplement
        "$T" "$D/inside.py" "$zh"
        ;;
    audit-data)
        "$P" "$D/integrity.py" "$raw" "$out" "$reports"
        ;;
    cases)
        for split in valid test; do
            mkdir -p "$work/legacy-$split"
            "$P" training/chat_eval.py --cache "$raw" --split "$split" --out "$work/legacy-$split/typed.tsv"
            n=1750
            typed=500
            if [[ "$split" == test ]]; then n=6000; typed=1600; fi
            "$P" "$D/cases.py" "$out" "$work/$split" "$split" --limit "$n"
            "$P" "$D/preedit.py" "$work" "$split"
            "$P" "$D/inside.py" "$zh" --split "$split" --dest "$work/inside-$split"
            "$P" "$D/inside.py" "$zh" --split "$split" --dest "$work/closing-$split" --last \
                --limit "$([[ "$split" == valid ]] && echo 3000 || echo 6000)"
            "$P" "$D/spellings.py" "$zh" "$work/$split/typed.tsv" --split "$split" --limit "$typed"
            "$P" "$D/spellings.py" "$zh" "$work/$split/sentence.tsv" --split "$split" --sentence --limit "$typed"
        done
        "$P" "$D/long_cases.py" "$raw" "$zh" "$work/lengths"
        "$P" "$D/overflow.py" "$raw" "$zh" "$work"
        for split in valid test; do
            "$P" "$D/preedit.py" "$work" "$split" --extended
        done
        "$P" "$D/quantities.py" "$raw" "$zh" "$work"
        "$P" "$D/spoken.py" "$raw" "$zh" "$work/spoken"
        "$P" "$D/smoltalk.py" "$raw" "$zh" "$work/smoltalk"
        "$P" "$D/transcript.py" "$raw" "$zh" "$work/transcript"
        "$P" "$D/cloze.py" "$raw" "$out" "$work/cloze"
        "$P" "$D/risa.py" "$raw" "$zh" "$work/risa"
        "$P" "$D/kdconv.py" "$raw" "$zh" "$work/kdconv"
        "$P" "$D/insertion.py" "$raw" "$zh" "$work/ascend"
        "$P" "$D/insertion.py" "$raw" "$zh" "$work/insertion-valid" --validation
        for split in valid test; do
            "$P" "$D/adjacent.py" "$raw" "$zh" "$work/message-$split" --split "$split"
            "$T" "$D/key_switch.py" "$zh" "$work/key-switch-$split" --split "$split"
        done
        "$P" "$D/japanese.py" "$raw" "$out/ja" "$work/japanese"
        "$P" "$D/clusters.py" "$raw" "$out" "$work/test"
        "$P" "$D/english_lengths.py" "$raw" "$work"
        "$P" "$D/clusters.py" "$raw" "$out" "$work/lengths" --task lengths
        "$P" "$D/clusters.py" "$raw" "$out" "$work/inside-test" --task inside
        "$P" "$D/clusters.py" "$raw" "$out" "$work/closing-test" --task inside
        "$P" "$D/control.py" "$work/overflow-valid" "$work/overflow-test" "$work/spoken" "$work/lengths" "$work/smoltalk" "$work/transcript"
        "$P" "$D/contrast.py" "$work/contrast"
        "$P" "$D/diagnostics.py" "$work/diagnostics"
        "$P" "$D/diagnostics.py" "$work/scenarios" --extra
        ;;
    fit-pack)
        fit_pack "${1:?language code required}"
        ;;
    packs)
        for code in "${codes[@]}"; do fit_pack "$code"; done
        "$T" training/languages/package.py "$out" "$work/packs" --version 3 --serial 3 --min-app 59
        ;;
    lexical)
        # A counter never receives a test or validation filename.
        for name in links topics endings suffixes; do
            "${CXX:-g++}" -std=c++17 -O3 "$D/count_$name.cpp" -o "$lex/count_$name"
        done
        "$lex/count_links" "$zh" > "$lex/boundaries.tsv"
        "$lex/count_links" "$zh" --inside > "$lex/expanded.tsv"
        "$T" "$D/links.py" "$lex/expanded.tsv" "$vocab" "$lex/core.bin"
        "$lex/count_topics" "$zh" "$lex/topics.bin"
        "$T" "$D/pretrained.py" "$work/teachers" "$vocab" "$lex/bge.npz" --fetch
        "$T" "$D/topics.py" "$lex/topics.bin" "$vocab" "$lex/core.bin" "$lex/bge.npz" "$lex/semantic.bin"
        "$T" "$D/endings.py" prepare "$zh" "$lex/extra.ids"
        "$lex/count_endings" "$zh" "$lex/extra.ids" > "$lex/extra.tsv"
        "$lex/count_suffixes" "$zh" > "$lex/suffixes.tsv"
        "$T" "$D/backoff.py" "$zh" "$raw" "$lex/suffixes.tsv" "$lex/direct.tsv" "$work"
        "$T" "$D/search.py" "$zh" "$assets/sentence.bin"
        "$T" "$D/initials.py" "$zh" "$assets/daily-initials.bin"
        ;;
    gru)
        # Optional intermediate comparators. Use separate directories so a
        # comparison cannot replace the selected model or the shipped assets.
        for name in gru32same gru64same; do
            folder="$exp/$name/zh"
            mkdir -p "$folder/pack"
            cp "$vocab" "$folder/pack/"
            if [[ "$name" == gru32same ]]; then
                schedule=(--steps 100000 --checks 20 --lr .0026)
            else
                schedule=(--initial "$exp/gru32same/zh/words.pt" --inside .85 --multi-only
                          --long-ratio .14 --window 64 --lr .00125 --steps 24000 --checks 12)
            fi
            "$G" "$D/fit.py" "$zh" words --output "$folder" --batch 144 \
                --device "$device" --duty "${DUTY:-.4}" "${schedule[@]}"
            "$T" "$D/builtin.py" "$folder" --pack "$exp/$name/daily-zh.bin"
        done
        ;;
    zh-base)
        folder="$exp/zh-base/zh"
        mkdir -p "$folder/pack"
        cp "$vocab" "$folder/pack/"
        "$G" "$D/fit.py" "$zh" words --attention --paths --lexical --window 64 --layers 6 \
            --width 192 --steps 207000 --checks 23 --batch 104 --long-ratio .135 --inside .85 \
            --multi-only --closing .12 --seed 841521 --threads 3 --lr .00125 --device "$device" \
            --duty "${DUTY:-.45}" --output "$folder"
        ;;
    teacher)
        # Only train.lines is tokenized. Shard boundaries are fixed. Restart
        # after interruption with the same command to finish missing shards.
        args=("$D/teacher.py" "$zh" "$work/teachers" "$exp/labels17" --teacher Qwen3-1.7B-Base --batch 24)
        "$T" "${args[@]}" --fetch --device cpu --threads 6 --stop 10
        "$G" "${args[@]}" --device "$device" --threads 2 --start 10 --duty "${DUTY:-.63}"
        ;;
    zh)
        # Preserve the original decay schedule when reproducing the selected
        # validation checkpoint. --steps 84000 alone changes every warmup rate.
        "$G" "$D/fit.py" "$zh" words --attention --paths --lexical --window 64 --layers 6 \
            --width 192 --integer-output --steps 108000 --until 84000 --checks 18 --batch 96 --long-ratio .085 \
            --inside .85 --multi-only --closing .066 --initial "$exp/zh-base/zh/words.pt" \
            --seed 857416 --threads 3 --lr .00054 --device "$device" --duty "${DUTY:-.53}" \
            --alpha .19 --share .17 --boost .031 --long-boost .12 --soft "$exp/labels17"
        "$T" "$D/builtin.py" "$zh" --pack "$assets/daily-zh.bin"
        ;;
    en)
        initial="$exp/enatt/en"
        "$G" "$D/fit.py" "$en" words --attention --window 32 --steps 76000 --batch 144 --checks 19 \
            --lr .0017 --long-ratio .06 --device "$device" --threads 3 --duty "${DUTY:-.45}" --output "$initial"
        "$G" "$D/fit.py" "$en" words --attention --window 32 --steps 18000 --batch 144 --checks 6 \
            --lr .00050 --long-ratio .04 --device "$device" --threads 3 --duty "${DUTY:-.40}" \
            --supplement .11 --seed 871328 --initial "$initial/words.pt"
        "$T" "$D/builtin.py" "$en" --pack "$assets/daily-en.bin"
        ;;
    reuse)
        "$T" "$D/reuse.py" "$zh" "$lex/topics.bin" "$zh/words.pt" "$lex/features.npz" \
            "$lex/reuse.bin" --threads 4 --lexical --long --local 32 --limit 720000 --vectors "$zh/reuse.vectors"
        "$T" "$D/endings.py" pack "$vocab" "$lex/semantic.bin" "$lex/reuse.bin" \
            "$lex/extra.ids" "$lex/extra.tsv" "$assets/daily-zh-links.bin" --direct "$lex/direct.tsv" --following "$zh"
        ;;
    keys)
        "$T" "$D/keymore.py" "$out" "$exp/key-rows.u8"
        "$G" "$D/rotkey.py" "$out" "$exp/key-rows.u8" "$exp/rotkey" \
            --steps 120000 --interval 4000 --batch 256 --width 128 --depth 5 --lr .0018 \
            --device "$device" --duty "${DUTY:-.46}"
        "$T" "$D/key_switch.py" "$zh" "$exp/switched.u8" --base "$exp/key-rows.u8"
        "$G" "$D/rotkey.py" "$out" "$exp/switched.u8" "$exp/rotmix" \
            --steps 36000 --interval 3000 --batch 256 --width 128 --depth 5 --lr .00048 \
            --device "$device" --duty "${DUTY:-.42}" --initial "$exp/rotkey/full.pt"
        "$T" "$D/rotkey.py" "$out" "$exp/switched.u8" "$exp/keys" --check \
            --initial "$exp/rotkey/full.pt" --transition "$exp/rotmix/full.pt" --share .90
        "$T" training/check_prediction_onnx.py --keys-only --keys "$exp/keys"
        cp "$exp/keys/keys.onnx" "$assets/keys.onnx"
        ;;
    keys-comparison)
        "$T" "$D/keys.py" "$out" "$keybase" "$exp/balanced" --prepare --balanced
        "$T" "$D/keys.py" "$out" "$keybase" "$exp/adapt" --prepare --adapt
        "$G" "$D/keys.py" "$out" "$keybase" "$exp/wide" --wide --batch 192 --lr .0017 \
            --rows "$exp/balanced/train.u8" --steps 62000 --until 46000 --device "$device" --duty "${DUTY:-.16}"
        for phase in balanced adapt; do
            rate=.00042
            if [[ "$phase" == adapt ]]; then rate=.00048; fi
            "$G" "$D/keys.py" "$out" "$keybase" "$exp/$phase" "--$phase" --wide --batch 192 \
                --lr "$rate" --rows "$exp/$phase/train.u8" --steps 18000 --initial "$exp/wide/keys.pt" \
                --device "$device" --duty "${DUTY:-.23}"
        done
        "$T" "$D/keys.py" "$out" "$keybase" "$exp/combined" --combine "$exp/balanced/keys.pt" "$exp/adapt/keys.pt"
        "$T" "$D/key_rows.py" "$out" "$exp/focus.u8"
        "$G" "$D/keys.py" "$out" "$keybase" "$exp/key-focus" --adapt --rows "$exp/focus.u8" \
            --initial "$exp/combined/keys.pt" --wide --batch 192 --steps 14000 --device "$device" \
            --duty "${DUTY:-.16}" --lr .00036
        "$T" training/check_prediction_onnx.py --keys-only --keys "$exp/key-focus"
        ;;
    *) echo "Unknown daily stage $stage" >&2; exit 2 ;;
esac
