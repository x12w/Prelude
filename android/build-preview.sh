#!/usr/bin/env bash
# Standalone Android 26+ preview. Requires platform 35, build-tools 35, JDK 17+.
# ANDROID_HOME=... PREVIEW_KEYSTORE=/.../preview.jks ./build-preview.sh DATA RUNTIME.aar SOURCES.jar OUTPUT.apk
# Always uses a distinct application ID. Never create or replace the legacy signing key here.
set -euo pipefail
if [[ $# != 4 ]]; then echo "Usage: $0 DATA RUNTIME.aar SOURCES.jar OUTPUT.apk" >&2; exit 2; fi
: "${ANDROID_HOME:?Set ANDROID_HOME}" "${PREVIEW_KEYSTORE:?Set PREVIEW_KEYSTORE to a separate test key}"
DATA=$(realpath "$1"); AAR=$(realpath "$2"); SRC=$(realpath "$3"); OUT=$(realpath -m "$4")
KEY=$(realpath "$PREVIEW_KEYSTORE")
PACKS=""
preview_catalog=()
if [[ -n "${PREVIEW_LANGUAGES:-}" ]]; then
  [[ -z "${PREVIEW_ENDPOINTS:-}" ]] || { echo "Bundled previews are offline only." >&2; exit 2; }
  PACKS=$(realpath "$PREVIEW_LANGUAGES")
  if [[ -n "${PREVIEW_CATALOG:-}" ]]; then
    preview_catalog=(--catalog "$(realpath -m "$PREVIEW_CATALOG")")
  fi
fi
export PREVIEW_PASSWORD=${PREVIEW_PASSWORD:-android}
cd "$(dirname "$0")"
source ./stage-assets.sh
check_prelude_runtime "$AAR" "$SRC"
[[ -f $KEY && ! $KEY -ef debug.jks ]] || { echo "A separate preview keystore is required." >&2; exit 2; }
BT=$ANDROID_HOME/build-tools/35.0.0
JAR=$ANDROID_HOME/platforms/android-35/android.jar
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
mkdir -p "$TMP"/{src,ort,gen,classes,apk} "$(dirname "$OUT")"
prepare_prelude_autofill "$TMP/autofill.jar"
generate_prelude_endpoints "$TMP/gen" "${PREVIEW_ENDPOINTS:-}"
stage_prelude_assets "$DATA" "$TMP/assets"
cp -R res "$TMP/res"
sed -i 's/>Prelude</>Prelude 预测版</g' "$TMP/res/values/strings.xml"
sed -e 's/package="com.shurufa.ime"/package="com.shurufa.ime.prediction"/' \
    -e 's/android:name="\./android:name="com.shurufa.ime./g' -e 's/android:versionName="\([^"]*\)"/android:versionName="\1-preview"/' \
    AndroidManifest.xml > "$TMP/AndroidManifest.xml"
if [[ -z "${PREVIEW_ENDPOINTS:-}" ]]; then
  sed -i '/android.permission.INTERNET"/d' "$TMP/AndroidManifest.xml"
fi
exclude=()
if [[ -n "$PACKS" ]]; then
  python3 -B preview/catalog_assets.py "$PACKS" "$TMP" "${PRELUDE_LANGUAGE_CHANNEL:-stable}" "${preview_catalog[@]}"
  exclude=(! -path src/com/shurufa/ime/LanguageSource.java)
fi
if [[ "${PREVIEW_INTERESTS:-}" == fixture ]]; then
  [[ -z "${PREVIEW_ENDPOINTS:-}" ]] || { echo "Interest fixtures require offline preview." >&2; exit 2; }
  python3 -B jvmtest/interests/fixture.py "$TMP" "${PRELUDE_LANGUAGE_CHANNEL:-stable}"
  exclude+=(! -path src/com/shurufa/ime/InterestSource.java)
fi
unzip -oq "$AAR" 'jni/arm64-v8a/*.so' 'jni/x86_64/*.so' -d "$TMP"
mv "$TMP/jni" "$TMP/apk/lib"
bash decoder/build.sh "$TMP/apk/lib" arm64-v8a x86_64
for so in "$TMP"/apk/lib/*/*.so; do
  for al in $(readelf -lW "$so" | awk '/LOAD/ { print $NF }'); do
    [[ $((al)) -ge 16384 ]] || { echo "Alignment $al too small in $so" >&2; exit 1; }
  done
done
unzip -oq "$SRC" -d "$TMP/src"
find "$TMP/src" -name '*.java' -print0 | xargs -0 javac --release 8 -nowarn -encoding UTF-8 -cp "$JAR" -d "$TMP/ort"
jar cf "$TMP/runtime.jar" -C "$TMP/ort" .
"$BT/aapt" package -f -m --custom-package com.shurufa.ime -J "$TMP/gen" -M "$TMP/AndroidManifest.xml" \
  -S "$TMP/res" -A "$TMP/assets" -I "$JAR" -0 onnx -F "$TMP/unsigned.apk"
find src "$TMP/gen" -name '*.java' "${exclude[@]}" -print0 | xargs -0 javac -source 8 -target 8 -nowarn -encoding UTF-8 \
  -bootclasspath "$JAR" -cp "$TMP/runtime.jar:$TMP/autofill.jar" -d "$TMP/classes"
jar cf "$TMP/classes.jar" -C "$TMP/classes" .
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --lib "$JAR" \
  --output "$TMP/apk" "$TMP/classes.jar" "$TMP/runtime.jar" "$TMP/autofill.jar"
pack_prelude_assets "$TMP/assets" "$TMP" "$TMP/unsigned.apk"
(cd "$TMP/apk" && zip -qrD ../unsigned.apk classes.dex lib)
"$BT/zipalign" -P 16 -f 4 "$TMP/unsigned.apk" "$TMP/aligned.apk"
java -jar "$BT/lib/apksigner.jar" sign --ks "$KEY" --ks-pass env:PREVIEW_PASSWORD --key-pass env:PREVIEW_PASSWORD \
  --v4-signing-enabled false --out "$TMP/signed.apk" "$TMP/aligned.apk"
java -jar "$BT/lib/apksigner.jar" verify --print-certs "$TMP/signed.apk" | grep 'SHA-256'
"$BT/zipalign" -c -P 16 4 "$TMP/signed.apk"
"$BT/aapt" dump badging "$TMP/signed.apk" | grep -E '^package:|^native-code:|^uses-permission:'
cp "$TMP/signed.apk" "$OUT"
sha256sum "$OUT"
