#!/usr/bin/env bash
# 不依赖 Gradle/NDK 的手工打包脚本（测试版）。需要：Ubuntu 包 android-sdk android-sdk-platform-23
# aapt zipalign apksigner dalvik-exchange；JDK 17+；ONNX Runtime Android 1.20.0 AAR。
# 用法：./build.sh <data 目录> <onnxruntime-android-1.20.0.aar>
set -euo pipefail
cd "$(dirname "$0")"
DATA=${1:-../data}
AAR=${2:-/tmp/dl/ort/o1.20.0.aar}
SDK=/usr/lib/android-sdk
BT=$SDK/build-tools/29.0.3
JAR=$SDK/platforms/android-23/android.jar
rm -rf build && mkdir -p build/{gen,obj,ort,apk/lib/arm64-v8a} assets

cp "$DATA/lexicon.tsv" "$DATA/bigram.tsv" "$DATA/lm/model.onnx" "$DATA/lm/vocab.txt" "$DATA/wubi.tsv" "$DATA/hw.bin" "$DATA/en_words.tsv" "$DATA/en_bigram.tsv" assets/
unzip -oq "$AAR" -d build/ort
cp build/ort/jni/arm64-v8a/*.so build/apk/lib/arm64-v8a/

$BT/aapt package -f -m -J build/gen -M AndroidManifest.xml -S res -A assets -I "$JAR" \
  -0 onnx -F build/res.apk
javac -nowarn -source 8 -target 8 -bootclasspath "$JAR" -cp build/ort/classes.jar \
  -d build/obj $(find build/gen src -name '*.java') 2>&1 | grep -v 'warning' || true
$BT/dx --dex --min-sdk-version=26 --output=build/apk/classes.dex build/obj build/ort/classes.jar

cp build/res.apk build/unsigned.apk
(cd build/apk && zip -qr ../unsigned.apk classes.dex lib)
$BT/zipalign -p -f 4 build/unsigned.apk build/aligned.apk
[ -f debug.jks ] || keytool -genkeypair -keystore debug.jks -storepass android -keypass android \
  -alias test -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=shurufa test" >/dev/null 2>&1
$BT/apksigner sign --ks debug.jks --ks-pass pass:android --key-pass pass:android \
  --out build/shurufa-test.apk build/aligned.apk
$BT/apksigner verify build/shurufa-test.apk && ls -lh build/shurufa-test.apk
