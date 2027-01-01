#!/usr/bin/env bash
# 不依赖 Gradle。可用 NDK 和 Rust 时打包公共解码器，PRELUDE_DECODER=rust 强制要求。
# 需要 Android SDK Platform 35、Build Tools 35.0.0、JDK 17+、readelf。
# 使用新版平台编译下载前台服务，设备最低仍为 Android 8。保留 Ubuntu 的旧版 dx 工具路径。
# 用法：./build.sh [data 目录] [onnxruntime-android-1.22.0.aar] [onnxruntime-android-1.22.0-sources.jar]
#
# ONNX Runtime 用 1.22.0：两份原生库都满足 16 KB 页面对齐（1.20 的 JNI 库只有 4 KB）。
# 1.22 官方 classes.jar 是 Java 17 字节码，build-tools 29 的 dx 处理不了，所以用同版本的 sources.jar
# 以 Java 8 字节码重新编译（同一版本的 Java 层与 JNI 库，接口一致）。
# 签名：正式包由发布者电脑上的 sign-release.sh 签名（UNSIGNED=1 ./build.sh 只出未签名包）；
# 旧测试包用 android/debug.jks（不在仓库里，丢失时脚本报错而不是悄悄换新密钥，否则无法覆盖安装）。
set -euo pipefail
cd "$(dirname "$0")"
DATA=${1:-../data}
AAR=${2:-/tmp/dl/ort/o1.22.0.aar}
SRCJAR=$(realpath "${3:-/tmp/dl/ort/onnxruntime-android-1.22.0-sources.jar}")
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}
JAR=$SDK/platforms/android-35/android.jar
[[ -f "$JAR" ]] || { echo "错误：缺少 $JAR，请安装 SDK Platform 35 并设置 ANDROID_HOME。" >&2; exit 1; }
D8=$SDK/build-tools/35.0.0/lib/d8.jar
if [[ -f "$D8" ]]; then
  BT=$SDK/build-tools/35.0.0
  ALIGN=(-P 16)
  SIGNER=(java -jar "$BT/lib/apksigner.jar")
elif [[ -x "$SDK/build-tools/29.0.3/dx" ]]; then
  BT=$SDK/build-tools/29.0.3
  ALIGN=(-p)
  SIGNER=("$BT/apksigner")
else
  echo "错误：请在 $SDK 安装 Build Tools 35.0.0。" >&2; exit 1
fi

# 固定输入：版本和散列不对就停（换版本时同时改这里）
source ./stage-assets.sh
check_prelude_runtime "$AAR" "$SRCJAR"
# UNSIGNED=1：只生成对齐好的未签名包 build/aligned.apk，交给发布者电脑上的 sign-release.sh 用正式密钥签名
UNSIGNED=${UNSIGNED:-0}
[ "$UNSIGNED" = 1 ] || [ -f debug.jks ] || { echo "错误：缺少 android/debug.jks（测试签名）。不会自动生成新密钥，否则新包无法覆盖安装旧包。" >&2; exit 1; }

# 每次从干净目录开始：assets 只放下面列出的文件（白名单），不会混进旧文件或用户数据
rm -rf build assets && mkdir -p build/{gen,obj,ort,ortjava,apk/lib/arm64-v8a} assets
generate_prelude_endpoints build/gen endpoints.properties
stage_prelude_assets "$DATA" assets

unzip -oq "$AAR" -d build/ort
cp build/ort/jni/arm64-v8a/*.so build/apk/lib/arm64-v8a/
bash decoder/build.sh build/apk/lib arm64-v8a
# 16 KB 页面：每个 LOAD 段对齐至少 0x4000
for so in build/apk/lib/arm64-v8a/*.so; do
  for al in $(readelf -lW "$so" | awk '/LOAD/ { print $NF }'); do
    [ $((al)) -ge 16384 ] || { echo "错误：$so 的 LOAD 段对齐 $al 小于 0x4000" >&2; exit 1; }
  done
done

# ORT Java 层：同版本源码编译成 Java 8 字节码
mkdir -p build/ortsrc && (cd build/ortsrc && unzip -oq "$SRCJAR")
javac -nowarn --release 8 -cp "$JAR" -d build/ortjava $(find build/ortsrc -name '*.java')
(cd build/ortjava && jar cf ../ort-java8.jar .)

"$BT/aapt" package -f -m -J build/gen -M AndroidManifest.xml -S res -A assets -I "$JAR" \
  -0 onnx -F build/res.apk
# 编译失败立即退出（不再用 "|| true" 吞掉错误）
prepare_prelude_autofill build/autofill.jar
javac -nowarn -Xlint:-options -source 8 -target 8 -encoding UTF-8 -bootclasspath "$JAR" -cp build/ort-java8.jar:build/autofill.jar \
  -d build/obj $(find build/gen src -name '*.java')
if [[ -f "$D8" ]]; then
  jar cf build/classes.jar -C build/obj .
  java -cp "$D8" com.android.tools.r8.D8 --min-api 26 --lib "$JAR" \
    --output build/apk build/classes.jar build/ort-java8.jar build/autofill.jar
else
  "$BT/dx" --dex --min-sdk-version=26 --output=build/apk/classes.dex build/obj build/ort-java8.jar build/autofill.jar
fi

cp build/res.apk build/unsigned.apk
# Older updaters accept at most 64 MiB. These models are read as streams,
# so deflate them even when aapt would store them for their low savings.
zip -9qD build/unsigned.apk assets/{hwcnn,keys,dialogue-split}.onnx \
  assets/{aligned-zh,nine-initials,semantic-zh}.bin
pack_prelude_assets assets build build/unsigned.apk
(cd build/apk && zip -qrD ../unsigned.apk classes.dex lib)
"$BT/zipalign" "${ALIGN[@]}" -f 4 build/unsigned.apk build/aligned.apk
if (( $(stat -c%s build/aligned.apk) > 64 * 1024 * 1024 )); then
  echo "安装包超出 64 MiB，旧版本无法通过应用内更新安装。" >&2
  exit 1
fi
if [ "$UNSIGNED" = 1 ]; then
  { echo "commit: $(git rev-parse HEAD 2>/dev/null || echo unknown)$(git diff --quiet 2>/dev/null || echo ' (有未提交改动)')"
    echo "unsigned: $(sha256sum build/aligned.apk | cut -d' ' -f1)"; } > build/build-info.txt
  ls -lh build/aligned.apk
  exit 0
fi
"${SIGNER[@]}" sign --ks debug.jks --ks-pass pass:android --key-pass pass:android \
  --out build/shurufa-test.apk build/aligned.apk
"${SIGNER[@]}" verify build/shurufa-test.apk
"$BT/zipalign" -c "${ALIGN[@]}" 4 build/shurufa-test.apk
# 构建记录：源码提交、输入散列、证书指纹
{
  echo "commit: $(git rev-parse HEAD 2>/dev/null || echo unknown)$(git diff --quiet 2>/dev/null || echo ' (有未提交改动)')"
  echo "apk: $(sha256sum build/shurufa-test.apk | cut -d' ' -f1)"
  echo "ort aar: $(sha256sum "$AAR" | cut -d" " -f1)"
  echo "ort sources: $(sha256sum "$SRCJAR" | cut -d" " -f1)"
  for f in assets/* assets/licenses/*; do
    [[ -f "$f" ]] || continue
    echo "asset ${f#assets/}: $(sha256sum "$f" | cut -d' ' -f1)"
  done
  "${SIGNER[@]}" verify --print-certs build/shurufa-test.apk | grep -i 'SHA-256'
} > build/build-info.txt
ls -lh build/shurufa-test.apk
