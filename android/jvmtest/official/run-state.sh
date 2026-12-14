#!/usr/bin/env bash
# 模拟 HTTPS、磁盘状态与两条真实的更新路径，测试数据全在临时目录，不连接服务器。
# ANDROID_JAR=/.../android.jar bash android/jvmtest/official/run-state.sh DATA ORT_DESKTOP.jar
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
SRC=$HERE/../../src
AJ=${ANDROID_JAR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}/platforms/android-35/android.jar}
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir "$W/classes"
javac --release 8 -nowarn -encoding UTF-8 -d "$W/classes" -cp "$AJ:$2" \
  -sourcepath "$HERE/local:$HERE/stub:$SRC" "$HERE"/local/android/{content/Context,content/res/AssetManager,net/ConnectivityManager,util/AtomicFile}.java \
  "$HERE"/local/com/shurufa/ime/LocalPlatform.java "$HERE"/stub/android/util/Base64.java \
  "$SRC"/com/shurufa/ime/{UpdateChecks,OfficialWords,ModelUpdates,PredictionUpdates}.java "$HERE/UpdateProbe.java"
java -Xmx768m -cp "$W/classes:$2:$AJ" com.shurufa.ime.UpdateProbe "$W" "$1" "$HERE/../../../prediction"
