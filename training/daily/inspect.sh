#!/usr/bin/env bash
# Read left-context prompts on stdin. Compile into a disposable folder only.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
jar=${ORT:-$root/android/jvmtest/onnxruntime-1.20.0.jar}
if [[ ! -r "$jar" ]]; then
    echo 'Set ORT to the local ONNX Runtime desktop 1.20.0 JAR.' >&2
    exit 2
fi
code=${1:-zh}
pack=-
case "$code" in
    zh|t9|en) ;;
    de|es|fr|ja|ko|pt|ru)
        if [[ -n "${2:-}" ]]; then
            pack=$(realpath "$2")
        else
            # Resolve only a local research build. Never install an unsigned pack.
            pack=$(python3 - "${PACKS:-$root/data/daily/packs}" "$code" <<'PY'
import hashlib, json, re, sys
from pathlib import Path
folder = Path(sys.argv[1]).resolve()
manifest = folder/'UNSIGNED.json'
if not manifest.is_file():
    sys.exit('Supply a local V3 .plp as the second argument or set PACKS to its build directory.')
items = [item for item in json.loads(manifest.read_bytes())['packs']
         if item['code'] == sys.argv[2] and item['version'] == 3]
if len(items) != 1 or not re.fullmatch('[0-9a-f]{64}', items[0]['sha256']):
    sys.exit('Expected one V3 language pack in the local manifest.')
entry = items[0]
path = folder/(entry['sha256']+'.plp')
if path.stat().st_size != entry['size'] or hashlib.sha256(path.read_bytes()).hexdigest() != entry['sha256']:
    sys.exit('Local pack size or digest mismatch.')
print(path)
PY
)
        fi
        ;;
    *) echo "Unknown language $code" >&2; exit 2 ;;
esac
jar=$(realpath "$jar")
cd "$root"
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
javac --release 8 -encoding UTF-8 -nowarn -cp "$jar" -d "$classes" -sourcepath android/src \
    android/jvmtest/{PredictionEval,DailyReplay,DailyInspect}.java
java -XX:ActiveProcessorCount=2 -Xmx1g -Dstdout.encoding=UTF-8 -cp "$jar:$classes" \
    com.shurufa.ime.DailyInspect "$code" data "${PREDICTION:-prediction}" "${KEYS:-android/models/keys.onnx}" "$pack"
