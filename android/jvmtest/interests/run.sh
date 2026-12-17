#!/usr/bin/env bash
# Disposable signed feed, opt-in downloads, migration and live decoder tests.
set -euo pipefail
if [[ $# != 2 ]]; then echo "Usage: $0 DATA ORT_DESKTOP.jar" >&2; exit 2; fi
here=$(cd "$(dirname "$0")" && pwd)
project=$(cd "$here/../../.." && pwd)
src="$project/android/src"
official="$here/../official"
sdk=${ANDROID_JAR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}/platforms/android-35/android.jar}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work"/{classes,reference,assets}
cp "$project"/prediction/{official,spellings}.tsv "$work/assets/"
python3 -B "$here/fixture.py" "$work"
javac --release 8 -nowarn -encoding UTF-8 -d "$work/classes" -cp "$sdk:$2" \
    -sourcepath "$official/local:$official/stub:$src" \
    "$official"/local/android/{content/Context,content/res/AssetManager,net/ConnectivityManager,util/AtomicFile}.java \
    "$official"/local/com/shurufa/ime/LocalPlatform.java "$official"/stub/android/util/Base64.java \
    "$src"/com/shurufa/ime/{UpdateChecks,OfficialWords,ModelUpdates,PredictionUpdates,InterestCatalog,InterestSearch}.java \
    "$here/../PredictionEval.java" "$here/InterestTest.java"
java -Xmx768m -cp "$work/classes:$2:$sdk" com.shurufa.ime.InterestTest "$work" "$1" "$project/prediction"
