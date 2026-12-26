#!/usr/bin/env bash
# 在独立快照内构建本项目的桌面、iOS 和 Android 回放程序。
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd); HERE=$ROOT/benchmark; DATA=${DATA:-$ROOT/data}
DATA=$(realpath "$DATA"); OUT=$DATA/benchmark/build; mkdir -p "$OUT"; renice -n 19 $$ >/dev/null
if [[ $# -gt 1 || ${1:-ours} != ours ]]; then echo "Usage: benchmark/build.sh [ours]" >&2; exit 2; fi
exec 9<"$OUT"; flock 9
# 把编译和预处理都放在同一份快照内，失败时保留仍在使用的旧构建。
SNAP=$(mktemp -d "$OUT/ours.new.XXXXXXXX")
trap 'rm -rf -- "$SNAP"' EXIT
digest=$(python3 -B "$HERE/snapshot.py" "$SNAP" "$DATA")
state=无未提交改动
if [[ -n $(git -C "$ROOT" status --porcelain -- engine/src android/src android/models android/jvmtest prediction platforms benchmark) ]]; then
  state=含未提交改动
fi
echo "$(git -C "$ROOT" rev-parse --short HEAD) $state $digest" > "$SNAP/version"

CARGO=${CARGO_BIN:-$(dirname "$(command -v cargo)")}; RUSTC=${RUSTC_BIN:-$(dirname "$(command -v rustc)")}
(cd "$SNAP/shurufa" && PATH=$CARGO:$RUSTC:$PATH CARGO_BUILD_JOBS=2 CARGO_TARGET_DIR=$OUT/cargo cargo build --release --offline -q)
cp "$OUT/cargo/release/shurufa-bench" "$SNAP/"
python3 -B "$SNAP/platforms/prepare.py" "$SNAP/res/desktop" --data "$SNAP/data" --desktop "$SNAP/data/desktop.bin" --spelling "$SNAP/data/spelling.bin" --utilities & P=$!
python3 -B "$SNAP/platforms/prepare.py" "$SNAP/res/phone" --data "$SNAP/data" --nine --phone --spelling "$SNAP/data/spelling.bin" || { wait "$P" || true; exit 1; }; wait "$P"

JDK=${JAVA_HOME:-$(dirname "$(dirname "$(command -v javac)")")}; J="$SNAP/onnxruntime.jar"
mkdir "$SNAP/classes"
"$JDK/bin/javac" -Xlint:-options -nowarn -encoding UTF-8 -cp "$J" -sourcepath "$SNAP/java/src:$SNAP/java/stubs" \
  -d "$SNAP/classes" "$SNAP/java/PredictionEval.java" "$SNAP/java/AndroidBench.java"
archive=
if [[ -d "$OUT/ours" ]]; then
  mkdir -p "$DATA/benchmark/snapshots"
  archive=$(mktemp -d "$DATA/benchmark/snapshots/$(date +%Y%m%d-%H%M%S).XXXXXXXX")
  mv "$OUT/ours" "$archive/ours"
  echo "已保留旧构建 $archive"
fi
if ! mv "$SNAP" "$OUT/ours"; then
  if [[ -n "$archive" ]]; then mv "$archive/ours" "$OUT/ours"; fi
  exit 1
fi
trap - EXIT
echo "本项目快照 $(cat "$OUT/ours/version")"
