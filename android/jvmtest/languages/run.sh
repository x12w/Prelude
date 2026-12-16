#!/usr/bin/env bash
# bash android/jvmtest/languages/run.sh <work containing out, pack.log, v1/> <desktop ort.jar>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$HERE/../../src
S=$ROOT/com/shurufa/ime
STUB=$HERE/../official
AJ=${ANDROID_JAR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}/platforms/android-35/android.jar}
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/classes"
CP=$W/classes:$2:$AJ
javac --release 8 -nowarn -encoding UTF-8 -d "$W/classes" -cp "$AJ:$2" \
  -sourcepath "$STUB/local:$STUB/stub:$ROOT" "$STUB"/local/android/{content/Context,content/res/AssetManager,net/ConnectivityManager,util/AtomicFile}.java \
  "$STUB"/local/com/shurufa/ime/LocalPlatform.java "$STUB"/stub/android/util/Base64.java "$STUB/UpdateProbe.java" \
  "$S"/{UpdateChecks,OfficialWords,ModelUpdates,PredictionUpdates,LanguageProfile,LanguageArchive,LanguageEngine,LanguageNetwork,RecurrentNetwork,DailyCompact,DailyWords,DailyAttention,DailyPaths,DailyLinks,DailyReuse,DailyTails,DailyLetters,WordContext,ScriptInput,LanguagePacks}.java "$HERE"/*.java
java -cp "$CP" com.shurufa.ime.NetworkTest "$1"/out/{ja,ko,es,fr,de,pt,ru}
java -cp "$CP" com.shurufa.ime.ScriptTest
java -cp "$CP" com.shurufa.ime.LanguageTest "$1"
for channel in beta stable; do
  echo "Language install suite ($channel)"
  java -Dprelude.channel="$channel" -cp "$CP" com.shurufa.ime.InstallTest "$1/v1" "$W/$channel" ${KOREAN_V2:+"$KOREAN_V2"}
done
if [[ ${EVAL_SPLIT:-} ]]; then java -cp "$CP" com.shurufa.ime.LanguageEval "$1" "$EVAL_SPLIT"; fi
