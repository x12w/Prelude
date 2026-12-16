"""Compare editor predictions for local examples. Neither decoder receives the answers."""
import argparse
from hashlib import sha256
import gzip
import os
from pathlib import Path
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import unicodedata

ROOT = Path(__file__).resolve().parents[2]
REFERENCE = 'e639cd7be8eff0020c649a80fb4157d334eabbf7'
EXTRA = ('ja', 'ko', 'de', 'es', 'fr', 'pt', 'ru')


def previous_pack(code, folder):
    if code not in EXTRA:
        return '-', 0
    version = 2 if code == 'ko' else 1
    matches = []
    for path in folder.glob('*.plp'):
        with gzip.open(path, 'rb') as f:
            magic, number, size = struct.unpack('>4sIB', f.read(9))
            language = f.read(size).decode('ascii')
        if language == code:
            if (magic != b'PLP1' or number != version or size != 2 or
                    sha256(path.read_bytes()).hexdigest() != path.stem):
                raise ValueError(f'Invalid reference pack for {code}')
            matches.append(path)
    if len(matches) != 1:
        raise ValueError(f'Expected one reference pack for {code} in {folder}')
    return matches[0], version


def normalize(value):
    return unicodedata.normalize('NFC', value).lower()


def examples(stream):
    # Format: left text [tab accepted words separated by | [tab first key]].
    # Keep labels in this process only. Do not put the text in argv or in a file.
    prompts, labels = [], []
    for i, line in enumerate(stream, 1):
        fields = line.rstrip('\r\n').split('\t')
        if len(fields) > 3 or not fields[0].strip():
            raise ValueError(f'Line {i} needs left text and at most two optional labels')
        left, words, key = (fields + ['', ''])[:3]
        words = {normalize(x.strip()) for x in words.split('|') if x.strip()}
        key = normalize(key.strip())
        if key and (len(key) != 1 or key == '-'):
            raise ValueError(f'Line {i} needs a single key')
        prompts.append(left)
        labels.append((words, key))
    if not prompts:
        raise ValueError('Supply a prefix on each line of standard input')
    return '\n'.join(prompts) + '\n', labels


def decode(command, prompts, size):
    result = subprocess.run(command, input=prompts, encoding='utf-8', stdout=subprocess.PIPE,
                            check=True).stdout
    rows = [[] for _ in range(size)]
    for line in result.splitlines()[1:]:
        row, length, words, keys = line.split('\t')
        i = int(row) - 1
        if i < 0 or i >= size or (rows[i] and int(length) <= rows[i][-1][0]):
            raise ValueError('Unexpected inspector row')
        rows[i].append((int(length), words, keys))
    if any(not r for r in rows):
        raise ValueError('Missing inspector row')
    return rows


def rank(options, targets):
    if not targets:
        return None
    return next((i for i, value in enumerate(options, 1) if normalize(value) in targets), 0)


def report(old, new, labels):
    print('行号', '版本', '可见长度', '前五候选', '前三首键', '词排名', '键排名', sep='\t')
    totals = {name: [[], []] for name in ('原版', '新版')}
    for i, (previous, current, (expected, key)) in enumerate(zip(old, new, labels, strict=True), 1):
        if len(previous) != 1:
            raise ValueError('Expected one reference result')
        rows = [('原版', previous[0])]
        rows.extend(('新版截短', trial) for trial in current[:-1])
        rows.append(('新版', current[-1]))
        for name, (length, words, keys) in rows:
            wr = rank(words.split('  '), expected)
            kr = rank(keys, {key} if key else set())
            print(i, name, length, words, keys, *('—' if r is None else r or '未中'
                                                for r in (wr, kr)), sep='\t')
            if name in totals:
                for group, value in zip(totals[name], (wr, kr)):
                    if value is not None:
                        group.append(value)
    for j, what in enumerate(('整词', '首键')):
        n = len(totals['原版'][j])
        if n:
            for k in ((1, 3, 5) if j == 0 else (1, 3)):
                before, after = (sum(0 < r <= k for r in v[j]) for v in totals.values())
                cutoff = {1: '首选', 3: '前三', 5: '前五'}[k]
                print(f'{what}{cutoff}命中 {before}/{n} → {after}/{n}', file=sys.stderr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('code', choices=('zh', 't9', 'en', *EXTRA))
    parser.add_argument('--base', type=Path, default=ROOT/'data/daily/base/code')
    parser.add_argument('--previous-packs', type=Path, default=ROOT/'server/words/releases/languages-beta-2')
    args = parser.parse_args()
    base = args.base.resolve()
    jar = Path(os.environ.get('ORT', ROOT/'android/jvmtest/onnxruntime-1.20.0.jar')).resolve()
    if not jar.is_file():
        parser.error('Set ORT to a desktop ONNX Runtime JAR')
    if not base.is_dir():
        parser.error('Use --base with the reference checkout at '+REFERENCE)
    git = ['git', '-C', base]
    revision = subprocess.check_output([*git, 'rev-parse', 'HEAD'], text=True).strip()
    if (revision != REFERENCE or subprocess.check_output([*git, 'status', '--porcelain', '--',
            'android/src', 'android/models/keys.onnx', 'prediction'])):
        parser.error('Use a clean reference checkout at '+REFERENCE)
    pack, version = previous_pack(args.code, args.previous_packs)
    prompts, labels = examples(sys.stdin)
    with TemporaryDirectory() as classes:
        subprocess.run(['javac', '--release', '8', '-encoding', 'UTF-8', '-nowarn',
                        '-cp', jar, '-sourcepath', base/'android/src', '-d', classes,
                        *(ROOT/'android/jvmtest'/(s+'.java') for s in
                          ('PredictionEval', 'DailyReplay', 'DailyReference'))], check=True)
        old = decode(['java', '-XX:ActiveProcessorCount=2', '-Xmx1g', '-Dprevious=true',
                      '-Dstdout.encoding=UTF-8', '-cp', classes+os.pathsep+str(jar),
                      'com.shurufa.ime.DailyReference', args.code, ROOT/'data', base/'prediction',
                      base/'android/models/keys.onnx', pack, str(version)], prompts, len(labels))
    new = decode(['bash', ROOT/'training/daily/inspect.sh', args.code], prompts, len(labels))
    report(old, new, labels)


if __name__ == '__main__':
    try:
        main()
    except ValueError as error:
        sys.exit(str(error))
