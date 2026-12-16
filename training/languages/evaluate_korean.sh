#!/usr/bin/env bash
# Replay a hash-named Korean PLP with the app engine of the specified source checkout.
set -euo pipefail
if (( $# != 5 )); then
    echo "Usage: bash evaluate_korean.sh APP_SOURCE SHA.plp VERSION V2_OUT/ko valid|test" >&2
    exit 2
fi
src=$1/android/src/com/shurufa/ime
tests=$(cd "$(dirname "$0")/../../android/jvmtest/languages" && pwd)
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
javac --release 8 -nowarn -encoding UTF-8 -d "$build" -sourcepath "$1/android/src" \
    "$src"/{LanguageEngine,LanguageArchive,LanguageNetwork,LanguageProfile,ScriptInput}.java \
    "$tests"/{LanguageTest,LanguageEval,KoreanEval}.java
java -Xmx768m -cp "$build" com.shurufa.ime.KoreanEval "$2" "$3" "$4" "$5"
