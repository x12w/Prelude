#!/usr/bin/env bash
# 用本地预览密钥生成测试宿主，不安装、不连接设备。
set -euo pipefail
if (( $# != 1 )); then echo "Usage: $0 OUTPUT.apk" >&2; exit 2; fi
: "${ANDROID_HOME:?Set ANDROID_HOME}" "${PREVIEW_KEYSTORE:?Set local test key}"
export PREVIEW_PASSWORD=${PREVIEW_PASSWORD:-android}
out=$(realpath -m "$1")
key=$(realpath "$PREVIEW_KEYSTORE")
bt="$ANDROID_HOME/build-tools/35.0.0"
sdk="$ANDROID_HOME/platforms/android-35/android.jar"
cd "$(dirname "$0")"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp"/{bin,apk} "$(dirname "$out")"
javac -source 8 -target 8 -nowarn -encoding UTF-8 -bootclasspath "$sdk" -d "$tmp/bin" Fixture.java
"$bt/aapt" package -f -M AndroidManifest.xml -I "$sdk" -F "$tmp/test.apk"
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --lib "$sdk" \
  --output "$tmp/apk" "$tmp/bin/org/prelude/imefixture/"*.class
(cd "$tmp/apk" && zip -q ../test.apk classes.dex)
"$bt/zipalign" -f 4 "$tmp/test.apk" "$tmp/aligned.apk"
java -jar "$bt/lib/apksigner.jar" sign --ks "$key" --ks-pass env:PREVIEW_PASSWORD --key-pass env:PREVIEW_PASSWORD \
  --v4-signing-enabled false --out "$out" "$tmp/aligned.apk"
java -jar "$bt/lib/apksigner.jar" verify "$out"
