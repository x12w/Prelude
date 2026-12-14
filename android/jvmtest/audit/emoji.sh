#!/usr/bin/env bash
# emoji.sh PROJECT DATA ORT_JAR. Compare two sources using this same harness and CLDR set.
set -euo pipefail
source_tree="$(realpath "$1")/android"
data=$(realpath "$2")
ort=$(realpath "$3")
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work"/{classes,private}
python3 - "$here/../../emoji/emoji.tsv" >"$work/tasks.tsv" <<'PY'
import hashlib, re, sys
from pathlib import Path
from pypinyin import lazy_pinyin
tasks = []
for row in Path(sys.argv[1]).read_text(encoding="utf-8").splitlines():
    if row.startswith("#"):
        continue
    term, glyphs = row.split("\t")
    if not re.fullmatch("[一-鿿]{2,6}", term):
        continue
    code = "".join(lazy_pinyin(term))
    if re.fullmatch("[a-z]{4,}", code):
        tasks.append((hashlib.sha256(term.encode()).digest(), code, glyphs))
for _, code, glyphs in sorted(tasks)[:600]:
    print(code, glyphs, sep="\t")
PY
javac --release 8 -nowarn -encoding UTF-8 -cp "$ort" -d "$work/classes" \
    -sourcepath "$source_tree/jvmtest/audit/stubs:$source_tree/src" \
    "$source_tree/jvmtest/audit/ImeProbe.java" "$here/EmojiCoverage.java"
cd "$work"
java -Xmx2g -cp "$work/classes:$ort" -Ddata="$data" -Dprediction="$source_tree/../prediction" \
    -Dmodels="$source_tree/models" -Demoji="$here/../../emoji" -Dsandbox="$work/private" \
    com.shurufa.ime.EmojiCoverage "$work/tasks.tsv"
