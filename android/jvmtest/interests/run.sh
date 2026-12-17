#!/usr/bin/env bash
# Offline check of the packaged dictionaries against their source and the Chinese decoder.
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
python3 -B - "$project/training/words/domains" "$work" <<'PY'
import sys
from pathlib import Path

sys.path.insert(0, sys.argv[1])
from domain import Lexicons
from stage_android import stage

out = Path(sys.argv[2])
stage(out / 'assets/interests')
lib = Lexicons()
for key in lib.bundles:
    (out / 'reference' / (key + '.tsv')).write_bytes(lib.merge([key]))
PY
javac --release 8 -nowarn -encoding UTF-8 -d "$work/classes" -cp "$sdk:$2" \
    -sourcepath "$official/local:$official/stub:$src" \
    "$official"/local/android/{content/Context,content/res/AssetManager,net/ConnectivityManager,util/AtomicFile}.java \
    "$official"/local/com/shurufa/ime/LocalPlatform.java "$official"/stub/android/util/Base64.java \
    "$src"/com/shurufa/ime/{UpdateChecks,OfficialWords,ModelUpdates,PredictionUpdates,InterestCatalog,InterestSearch}.java \
    "$here/../PredictionEval.java" "$here/InterestTest.java"
java -Xmx768m -cp "$work/classes:$2:$sdk" com.shurufa.ime.InterestTest "$work" "$1" "$project/prediction"
