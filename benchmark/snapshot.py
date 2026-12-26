"""冻结编译、预处理和 Android 运行时用到的文件，检查默认快照是否过期。"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys

ROOT = Path(__file__).resolve().parents[1]
INPUTS = (
    'engine/src', 'engine/Cargo.toml', 'engine/Cargo.lock', 'prediction',
    'android/src', 'android/models', 'android/emoji', 'android/jvmtest/audit/stubs',
    'android/jvmtest/PredictionEval.java', 'platforms/prepare.py', 'platforms/words.py',
    'platforms/assist.py', 'platforms/ink.py', 'training/languages/english_pack.py',
    'LICENSE', 'licenses', 'THIRD_PARTY_NOTICES.md', 'benchmark/build.sh',
    'benchmark/snapshot.py', 'benchmark/adapters/AndroidBench.java',
    'benchmark/adapters/shurufa/Cargo.toml', 'benchmark/adapters/shurufa/src',
)
DATA_FILES = ('lexicon.tsv', 'bigram.tsv', 'en_bigram.tsv', 'en_words.tsv', 'wubi.tsv',
              'spelling.bin', 'desktop.bin', 'lm/model.onnx', 'lm/vocab.txt')


def inputs(root, data):
    for name in INPUTS:
        path = root / name
        for p in sorted(path.rglob('*')) if path.is_dir() else [path]:
            if not p.is_dir() and '__pycache__' not in p.parts:
                yield str(p.relative_to(root)), p
    for name in DATA_FILES:
        yield 'data/' + name, data / name
    yield 'onnxruntime.jar', Path(os.environ.get('ORT_JAR', root / 'android/jvmtest/onnxruntime-1.20.0.jar'))


def manifest(root, data, dest=None):
    files = {}
    for name, path in inputs(root, data):
        if dest:
            output = dest / name
            output.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, output)
            path = output
        files[name] = hashlib.sha256(path.read_bytes()).hexdigest()
    return files


def check(build):
    path = build / 'ours/inputs.json'
    if not path.is_file():
        raise ValueError('缺少新版快照，请先运行 bash benchmark/build.sh ours')
    expected = json.loads(path.read_text(encoding='utf-8'))
    actual = manifest(ROOT, build.parents[1])
    if expected != actual:
        changed = sorted(k for k in expected.keys() | actual.keys() if expected.get(k) != actual.get(k))
        raise ValueError(f'默认快照已过期（{changed[0]} 等 {len(changed)} 个文件），'
                         '请运行 bash benchmark/build.sh ours，复测历史版本请显式传入构建目录')


def capture(dest, data):
    files = manifest(ROOT, data, dest)
    raw = json.dumps(files, sort_keys=True, indent=2).encode() + b'\n'
    (dest / 'inputs.json').write_bytes(raw)
    # Rust 适配器的相对依赖指向 ../engine。保留旧工具使用的 java/src 等路径。
    shutil.copytree(dest / 'benchmark/adapters/shurufa', dest / 'shurufa')
    (dest / 'java').mkdir()
    for name, path in [('src', 'android/src'), ('stubs', 'android/jvmtest/audit/stubs'),
                       ('PredictionEval.java', 'android/jvmtest/PredictionEval.java'),
                       ('AndroidBench.java', 'benchmark/adapters/AndroidBench.java')]:
        (dest / 'java' / name).symlink_to('../' + path)
    print(hashlib.sha256(raw).hexdigest()[:12])


if __name__ == '__main__':
    capture(Path(sys.argv[1]), Path(sys.argv[2]))
