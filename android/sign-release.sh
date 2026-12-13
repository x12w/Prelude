#!/usr/bin/env bash
# 在发布者电脑上用正式密钥签名（密钥只在这台电脑上，不进仓库、不上传、不给任何人）。
# 用法：android/sign-release.sh <未签名对齐包 aligned.apk> <输出 apk>
# 首次运行会在 <项目>/release-signing/ 生成 prelude-release.jks 和随机口令文件 password（权限 600）。
# 请把整个 release-signing 目录另外备份（例如加密 U 盘）：丢失后已安装的用户都无法覆盖升级。
# 需要：JDK 11+（keytool、java）；apksigner 用 <项目>/signing-tools/ 里的 apksigner.jar + apksig.jar（Apache-2.0）。
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
IN=$1; OUT=$2
KEYDIR=$ROOT/release-signing; KS=$KEYDIR/prelude-release.jks; PW=$KEYDIR/password
TOOLS=$ROOT/signing-tools
[ -f "$TOOLS/apksigner.jar" ] && [ -f "$TOOLS/apksig.jar" ] || { echo "缺少 $TOOLS/apksigner.jar 或 apksig.jar" >&2; exit 1; }
SIGNER="java -cp $TOOLS/apksigner.jar:$TOOLS/apksig.jar com.android.apksigner.ApkSignerTool"
if [ ! -f "$KS" ]; then
  mkdir -p "$KEYDIR"; chmod 700 "$KEYDIR"
  ( umask 077; openssl rand -base64 24 | tr -d '\n' > "$PW" )
  keytool -genkeypair -keystore "$KS" -storetype PKCS12 -alias prelude -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA \
    -validity 10000 -dname "CN=Prelude, O=Prelude" -storepass:file "$PW" -keypass:file "$PW" >/dev/null 2>&1 \
    || keytool -genkeypair -keystore "$KS" -storetype PKCS12 -alias prelude -keyalg RSA -keysize 3072 \
       -validity 10000 -dname "CN=Prelude, O=Prelude" -storepass:file "$PW" -keypass:file "$PW" >/dev/null
  chmod 600 "$KS"
  echo "已生成正式签名密钥：$KS（请立即备份 release-signing 目录）"
fi
# 只给 --ks-pass：同一文件再给 --key-pass 时 apksigner 会读第二行而报错；PKCS12 的密钥口令与库口令相同
$SIGNER sign --ks "$KS" --ks-key-alias prelude --ks-pass file:"$PW" --out "$OUT" "$IN"
$SIGNER verify "$OUT"
echo "apk sha256: $(sha256sum "$OUT" | cut -d' ' -f1)"
$SIGNER verify --print-certs "$OUT" | grep -i 'SHA-256'
