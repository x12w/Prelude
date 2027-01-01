#!/usr/bin/env bash
# Build separately with the same local preview key. Does not connect to any device.
set -euo pipefail
if (( $# != 3 )); then echo "Usage: $0 ONNXRUNTIME_1.20.0_JAR {SIGNED_LANGUAGE_DIRECTORY|--builtin} OUTPUT.apk" >&2; exit 2; fi
: "${ANDROID_HOME:?Set ANDROID_HOME}" "${PREVIEW_KEYSTORE:?Set the same preview keystore as build-preview.sh}"
export PREVIEW_PASSWORD=${PREVIEW_PASSWORD:-android}
jar=$(realpath "$1")
packs=$2
if [[ "$packs" != --builtin ]]; then packs=$(realpath "$packs"); fi
if [[ -n "${TEST_SPEECH_PACK:-}" ]]; then TEST_SPEECH_PACK=$(realpath "$TEST_SPEECH_PACK"); fi
out=$(realpath -m "$3")
key=$(realpath "$PREVIEW_KEYSTORE")
printf '%s  %s\n' c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8 "$jar" | sha256sum --quiet -c -
bt="$ANDROID_HOME/build-tools/35.0.0"
sdk="$ANDROID_HOME/platforms/android-35/android.jar"
cd "$(dirname "$0")"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp"/{bin,apk,assets} "$(dirname "$out")"
if [[ "$packs" != --builtin ]]; then cp "$packs/manifest.json" "$packs"/*.plp "$tmp/assets/"; fi
# Optional local decoder fixtures. Never included in the IME APK.
if [[ -n "${TEST_SPEECH_PACK:-}" ]]; then
  mkdir -p "$tmp/assets/speech/samples"
  cp "$TEST_SPEECH_PACK"/{model.json,*.onnx,tokens.txt} "$tmp/assets/speech/"
  cp "$TEST_SPEECH_PACK"/samples/{samples.json,*.wav} "$tmp/assets/speech/samples/"
fi
# Compile against the actual views and service. Only test classes enter the APK.
# Non-final placeholders keep javac from inlining a test server into the probes.
mkdir -p "$tmp/gen"
printf '%s\n' 'package com.shurufa.ime; final class Endpoints { static String BASE,HOST,LANGUAGE_CHANNEL; }' > "$tmp/Endpoints.java"
(cd ../.. && source ./stage-assets.sh && prepare_prelude_autofill "$tmp/autofill.jar")
"$bt/aapt" package -f -m -J "$tmp/gen" -M ../../AndroidManifest.xml -S ../../res -I "$sdk"
javac -source 8 -target 8 -nowarn -encoding UTF-8 -bootclasspath "$sdk" -cp "$jar:$tmp/autofill.jar" \
  -sourcepath "../../src:$tmp/gen" -d "$tmp/bin" "$tmp/Endpoints.java" LanguageBenchmark.java LanguageUiTest.java RecordUiTest.java InputSetupTest.java ChineseAssets.java SwitchUiTest.java EditingUiTest.java InterestUiTest.java WindowUiTest.java KeyboardAccessUiTest.java LookUiTest.java \
  SpeechPackTest.java ../../jvmtest/audit/SpeechTests.java
"$bt/aapt" package -f -M AndroidManifest.xml -I "$sdk" -A "$tmp/assets" -F "$tmp/test.apk"
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --lib "$sdk" \
  --output "$tmp/apk" "$tmp"/bin/com/shurufa/ime/{LanguageBenchmark,LanguageUiTest,RecordUiTest,InputSetupTest,ChineseAssets,SwitchUiTest,EditingUiTest,InterestUiTest,WindowUiTest,KeyboardAccessUiTest,LookUiTest,SpeechPackTest,SpeechTests}*.class
(cd "$tmp/apk" && zip -q ../test.apk classes.dex)
"$bt/zipalign" -f 4 "$tmp/test.apk" "$tmp/aligned.apk"
java -jar "$bt/lib/apksigner.jar" sign --ks "$key" --ks-pass env:PREVIEW_PASSWORD --key-pass env:PREVIEW_PASSWORD \
  --v4-signing-enabled false --out "$out" "$tmp/aligned.apk"
java -jar "$bt/lib/apksigner.jar" verify "$out"
