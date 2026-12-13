#!/usr/bin/env bash
# learning.sh <data> <onnxruntime.jar> <tasks from training/learning_eval.py> [JVM args ...]
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
javac --release 8 -nowarn -encoding UTF-8 -cp "$2" -sourcepath "$here/../src" \
  -d "$tmp" "$here/LearningEval.java"
java -Xmx2g -cp "$tmp:$2" "${@:4}" com.shurufa.ime.LearningEval \
  "$1" "$here/../../prediction" "$3" "$tmp"
