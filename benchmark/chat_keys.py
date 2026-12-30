#!/usr/bin/env python3
"""按原句配对生成无上文简拼、全拼题。只读取公开语料，排除原有通用题库。"""
import argparse
import collections
import csv
import gzip
import hashlib
import json
from pathlib import Path
import random
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.append(str(ROOT / 'data/daily/py'))
import jieba
from pypinyin import Style, lazy_pinyin

jieba.setLogLevel(40)
T9 = str.maketrans('abcdefghijklmnopqrstuvwxyz', '22233344455566677778889999')
HAN = re.compile('[一-鿿]+')


def turns(raw):
    for line in (raw / 'cs-test.txt').read_text(encoding='utf-8').splitlines():
        yield 'casual', '', re.sub('<[^>]*>', '', line.partition(' ')[2])
    with (raw / 'ascend-test.csv').open(encoding='utf-8') as f:
        for row in csv.DictReader(f):
            yield 'casual', '', row['transcription']
    for name in ('film', 'music', 'travel'):
        for dialog in json.loads((raw / f'kd-{name}-test.json').read_text(encoding='utf-8')):
            for msg in dialog['messages']:
                yield 'talk', '', msg['message']
    # Keep the original LCCC validation/test boundary. Never read train.gz here.
    for source, split in (('valid', 'dev'), ('test', 'test')):
        with gzip.open(raw / f'{source}.gz', 'rt', encoding='utf-8') as f:
            for line in f:
                for msg in json.loads(line):
                    yield 'chat', split, msg


def digest(text):
    return hashlib.sha256(('prelude-keys-v1/' + text).encode()).digest()


def write(out, name, rows):
    if not rows:
        raise ValueError(f'{name} 没有可用样本')
    content = ('\n'.join(rows) + '\n').encode()
    (out / f'{name}.tsv').write_bytes(content)
    print(name, len(rows), hashlib.sha256(content).hexdigest())


def mixed(rows):
    # Vary which syllables are omitted without choosing examples by score.
    for row in rows:
        i, source, scheme, context, keys, parts, target = row.split('\t')
        if scheme != 'full':
            continue
        py = parts.split()
        start = hashlib.sha256(target.encode()).digest()[1] % 2
        for kind, pieces in (
            ('t9_tail', py[:-1] + [py[-1][0]]),
            ('t9_blend', [s if j % 2 == start else s[0] for j, s in enumerate(py)]),
        ):
            code = ''.join(pieces).translate(T9)
            if len(target) < len(code) < len(keys):
                yield '\t'.join((kind + i, source, kind, context, code, ' '.join(pieces).translate(T9), target))


def frequent(out, data):
    """Reuse the frequency benchmark's pinned readings and held-out counts."""
    sys.path.insert(0, str(ROOT / 'training'))
    from usage import LEX_SHA, read_checked
    from usage_eval import cases
    samples = list(cases(data / 'daily/out/zh', 'test'))
    wanted = {(word, keys) for (_, _, _, keys, word), _ in samples}
    readings = {}
    for line in read_checked(data / 'lexicon.tsv', LEX_SHA).decode('utf-8').splitlines():
        word, code, _ = line.split('\t')
        key = (word, code.replace(' ', ''))
        if key in wanted:
            readings[key] = code.split()
    full, initials, weights = [], [], []
    for (source, mode, _, letters, word), votes in samples:
        parts = readings[word, letters]
        if len(parts) != len(word):
            raise ValueError(f'词典读音无法逐字对齐 {source}')
        if mode == 'full':
            if len(word) == 1:
                weights.append(f'c{len(initials)}\t{votes}')
                initials.append('\t'.join((f'c{len(initials)}', source, 'initial', '',
                                           letters[0], letters[0], word)))
            scheme = 'full'
        else:
            scheme = 't9_full'
            parts = [s.translate(T9) for s in parts]
        full.append('\t'.join((f'f{len(full)}', source, scheme, '', ''.join(parts), ' '.join(parts), word)))
    write(out, 'frequent', full)
    write(out, 'first-letter', initials)
    write(out, 'first-letter-weights', weights)


def complete_messages(source, data, out):
    """Use training/spoken/nine_cases.py output. Keep repetitions inside a split."""
    excluded = set()
    for split in ('dev', 'test'):
        for folder, bank in ((data / 'benchmark/cases', split), (out, f'chat-{split}')):
            with (folder / f'{bank}.tsv').open(encoding='utf-8') as f:
                excluded.update(line.rstrip().split('\t')[-1] for line in f)
    for split in ('valid', 'test'):
        rows = []
        with (source / f'{split}-whole.tsv').open(encoding='utf-8') as f:
            for i, line in enumerate(f):
                group, scheme, context, code, target = line.rstrip('\n').split('\t')
                if target in excluded:
                    continue
                digits = code.translate(T9)
                rows.append('\t'.join((f'm{i}', group, scheme, context, digits, ' '.join(digits), target)))
        write(out, f'{split}-whole', rows)
        excluded.update(row.split('\t')[-1] for row in rows)
        if split == 'valid' and len(rows) >= 4200:
            write(out, 'valid-mini', random.Random(3771).sample(rows, 4200))


def eligible(text, seen, blocked, limit):
    return (3 <= len(text) <= limit and HAN.fullmatch(text) and text not in seen
            and len(set(text)) > 1 and not any(b and b in text for b in blocked)
            and not re.search('我叫|名字叫|身份证|手机号|电话号码|地址是|微信号', text))


def spell(text, syllables):
    py = [s.replace('ü', 'v') for s in lazy_pinyin(jieba.lcut(text), style=Style.NORMAL)]
    return py if len(py) == len(text) and all(s in syllables for s in py) else None


def topic_turns(raw):
    for dialog in json.loads((raw / 'risa-test.json').read_text(encoding='utf-8')):
        for turn in dialog['dialogue']:
            yield 'service', turn['user_utterance']
    for name in ('film', 'music', 'travel'):
        for dialog in json.loads((raw / f'kd-{name}-test.json').read_text(encoding='utf-8')):
            for msg in dialog['messages']:
                yield name, msg['message']


def prior_targets(data, out):
    seen = set()
    for base, banks in ((data / 'benchmark/cases', ['dev', 'test', 'fields-dev', 'fields-test']),
                        (out, ['chat-dev', 'chat-test', 'valid-whole', 'test-whole', 'frequent'])):
        for bank in banks:
            with (base / f'{bank}.tsv').open(encoding='utf-8') as f:
                seen.update(line.rstrip('\n').split('\t')[-1] for line in f)
    return seen


def topics(data, out):
    """An additional cross-domain check. No sliding windows or clause clipping."""
    seen = prior_targets(data, out)
    syllables = set((ROOT / 'prediction/syllables.txt').read_text().split())
    blocked = (ROOT / 'prediction/exclusions.txt').read_text().strip().split('|')
    rows = []
    for source, turn in topic_turns(data / 'daily/raw'):
        text = turn.replace(' ', '').strip().rstrip('，。！？；：…,.!?;:~')
        if not eligible(text, seen, blocked, 24):
            continue
        py = spell(text, syllables)
        if not py:
            continue
        seen.add(text)
        keys = ''.join(s[0] for s in py).translate(T9)
        rows.append('\t'.join((f'topic-{len(rows)}', source, 't9_initial', '', keys, ' '.join(keys), text)))
    write(out, 'test-topics', rows)


def drama(source, data, out):
    """Hold out a reproducible, length-balanced sample of complete CPED turns."""
    seen = prior_targets(data, out)
    with (out / 'test-topics.tsv').open(encoding='utf-8') as f:
        seen.update(line.rstrip('\n').split('\t')[-1] for line in f)
    groups = [[], [], []]
    raw = source.read_bytes()
    # The generator checks the original CSV. Pin the converted turns as well.
    if hashlib.sha256(raw).hexdigest() != 'c5bd0038d9f878af82da6b97b411c62baa464c0dcc42ae1f393692043ebc93e0':
        raise ValueError('需要用 nine_cases.py 从指定的 CPED 测试分区生成整条对白')
    for line in raw.decode('utf-8').splitlines():
        _, _, _, code, text = line.split('\t')
        if text not in seen:
            seen.add(text)
            group = 0 if len(text) <= 6 else 1 if len(text) <= 10 else 2
            groups[group].append((digest(text), text, code.translate(T9)))
    # Keep the original length-balanced benchmark byte for byte.
    # The rest is a separate evaluation at the observed length distribution.
    balanced, remaining = [], []
    for group in groups:
        if len(group) < 1000:
            raise ValueError('去重后的 CPED 样本不足')
        for i, (_, text, keys) in enumerate(sorted(group)):
            rows, prefix = (balanced, 'cped') if i < 1000 else (remaining, 'cped-rest')
            rows.append('\t'.join((f'{prefix}-{len(rows)}', 'cped', 't9_initial', '', keys, ' '.join(keys), text)))
    write(out, 'test-cped', balanced)
    if remaining:
        write(out, 'test-cped-rest', remaining)


def build(data, out, per):
    syllables = set((ROOT / 'prediction/syllables.txt').read_text().split())
    blocked = (ROOT / 'prediction/exclusions.txt').read_text().strip().split('|')
    seen = set()
    for part in ('dev', 'test'):
        with (data / 'benchmark/cases' / f'{part}.tsv').open(encoding='utf-8') as f:
            seen.update(line.rstrip().split('\t')[-1] for line in f)
    bins = collections.defaultdict(list)
    for domain, part, turn in turns(data / 'daily/raw'):
        # Only the opening clause, never a sliding window or joined turns.
        text = re.split('[，。！？；：…,.!?;:~]', turn.strip().replace(' ', ''), maxsplit=1)[0]
        if not eligible(text, seen, blocked, 14):
            continue
        seen.add(text)
        split = part or ('dev' if digest(text)[0] & 1 else 'test')
        size = 'short' if len(text) <= 5 else 'medium' if len(text) <= 9 else 'long'
        bins[split, domain, size].append(text)

    out.mkdir(parents=True, exist_ok=True)
    for split in ('dev', 'test'):
        rows = []
        counts = collections.Counter()
        for (part, source, size), items in sorted(bins.items()):
            if part != split:
                continue
            for text in sorted(items, key=digest):
                py = spell(text, syllables)
                if not py:
                    continue
                first = [s[0] for s in py]
                for scheme, pieces in (('initial', first), ('t9_initial', first),
                                       ('full', py), ('t9_full', py)):
                    keys = [s.translate(T9) for s in pieces] if scheme.startswith('t9') else pieces
                    rows.append('\t'.join((f'{split}-chat-{len(rows)}', source, scheme, '',
                                           ''.join(keys), ' '.join(keys), text)))
                counts[source, size] += 1
                if counts[source, size] >= per:
                    break
        if len(counts) != 9 or any(n != per for n in counts.values()):
            raise ValueError(f'{split} 语料不足，每个来源和长度组合需有 {per} 条有效样本，实际数为 {dict(counts)}')
        print(split, dict(counts))
        write(out, f'chat-{split}', rows)
        write(out, f'{split}-blends', list(mixed(rows)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--data', type=Path, default=ROOT / 'data')
    parser.add_argument('--out', type=Path, default=ROOT / 'data/benchmark/cases')
    parser.add_argument('--per', type=int, default=200)
    parser.add_argument('--whole', type=Path, help='从 nine_cases.py 的原始整条消息中另外构建不重叠的题库')
    parser.add_argument('--common', action='store_true', help='同时生成常用字词全拼与单声母对照题')
    parser.add_argument('--topics', action='store_true', help='另测未出现过的主题与生活服务完整对话轮次')
    parser.add_argument('--cped', type=Path, help='可选的 CPED 整条对白文件，配合 --topics 使用')
    args = parser.parse_args()
    if args.cped and not args.topics:
        parser.error('--cped 需要 --topics 以排除其他题库中的目标')
    if args.topics and not (args.common and args.whole):
        parser.error('--topics 需要 --whole 与 --common 来排除其他题库中的目标')
    if args.whole and args.whole.resolve() == args.out.resolve():
        parser.error('整条消息的原始目录和输出目录需要分开')
    if args.per < 1:
        parser.error('--per must be positive')
    build(args.data, args.out, args.per)
    if args.common:
        frequent(args.out, args.data)
    if args.whole:
        complete_messages(args.whole, args.data, args.out)
    if args.topics:
        topics(args.data, args.out)
    if args.cped:
        drama(args.cped, args.data, args.out)
