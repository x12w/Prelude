#!/usr/bin/env bash
# Standalone dependency check. No Android SDK, test stubs, data or model runtime.
set -euo pipefail
src=$(cd "$(dirname "$0")/../../src/com/shurufa/ime" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Only the named layers are visible. Disable implicit source lookup so a
# reference to a neighbour (even an inlined constant) fails at compile time.
compile_layer() {
    local output="$work/$1" classpath="$2"
    shift 2
    mkdir "$output"
    javac --release 8 -nowarn -Xlint:-options -encoding UTF-8 -proc:none \
        -sourcepath "" -cp "$classpath" -d "$output" "$@"
}

compile_layer contracts "$work/contracts" \
    "$src"/{ExactWords,LearningPolicy,LearningRules,SpellingMatcher,KeyGeometry,TypingRules,PredictionSpec}.java
compile_layer backends "$work/contracts" "$src"/{JavaSpelling,JavaLearning,JavaWords,RustDecoder}.java
compile_layer entry "$work/contracts:$work/backends" "$src/DecoderBackend.java"

# Consumers see the entry point but cannot instantiate a concrete backend.
# History and word packs are independent. The archive validates both formats.
api="$work/contracts:$work/entry"
compile_layer packs "$api" "$src"/{WordPack,SpellingRules}.java
compile_layer history "$api" "$src/ReviewHistory.java"
compile_layer archive "$api:$work/history:$work/packs" "$src/RecordArchive.java"
compile_layer profile "$api:$work/history:$work/archive" "$src/UserModel.java"

modules=$(jdeps --print-module-deps "$work"/*)
[[ $modules == java.base ]] || { echo "Unexpected Java decoder dependencies: $modules" >&2; exit 1; }
echo "Decoder layers compiled with $modules"
