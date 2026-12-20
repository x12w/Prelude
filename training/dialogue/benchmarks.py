#!/usr/bin/env python3
"""Create local evaluation files. No cases, answers or ranks are read by fit.py or refine.py."""
import argparse
from collections import Counter
import csv
from hashlib import sha256
from pathlib import Path
import re
import sys

from pypinyin import lazy_pinyin

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / 'daily'))
from sources import verify
from mandarin import NOISE, PRIVATE

CHAT = {'valid': '53fa3bd03e2753a9cdb0cd70fe5c537cad14d2f4cd2b624bf23d9baa6983f8da',
        'test': 'aecfb27481d6e68193f5f912b9f9dfbdc3c0b2bd508ba7236ae4aab76ad24696'}
BLOCK = re.compile((ROOT / 'prediction/exclusions.txt').read_text().strip())


def write(dest, rows):
    counts = Counter()
    with dest.open('w', encoding='utf-8', newline='\n') as f:
        for name, kind, ctx, code, target in rows:
            if not target or not re.fullmatch('[a-z]*', code):
                raise ValueError('unexpected target or spelling')
            print(name, kind, ctx, code, target, sep='\t', file=f)
            counts[kind] += 1
    print(dest.name, dict(counts), sha256(dest.read_bytes()).hexdigest())


def mixed(py):
    # Unlike last-initial tests, start with an initial, spell the next
    # syllable completely, abbreviate the third, and so on.
    return ''.join(s if i % 2 else s[0] for i, s in enumerate(py))


def alternating(path):
    with path.open(encoding='utf-8') as f:
        for name, kind, _, _, word in csv.reader(f, delimiter='\t', quoting=csv.QUOTE_NONE):
            if kind == 'full':
                code = mixed(lazy_pinyin(word))
                yield name, 'alternating', '', code, word
                yield name, 't9_alternating', '', code, word


def common(streams, split):
    """Preserve the common character and word controls, also try their usual initials."""
    sys.path.insert(0, str(HERE.parent))
    from usage import LEXICON, LEX_SHA, read_checked
    from usage_eval import cases
    primary = {}
    for row in read_checked(LEXICON, LEX_SHA).decode('utf-8').splitlines():
        word, code, count = row.split('\t')
        if len(word) >= 2 and (word not in primary or primary[word][0] < int(count)):
            primary[word] = int(count), code
    for row, _ in cases(streams, split):
        yield row
        name, task, left, _, word = row
        if task == 'full' and name.endswith('-word'):
            initials = ''.join(s[0] for s in primary[word][1].split())
            yield name, 'initial', left, initials, word
            yield name, 't9_initial', left, initials, word


def short_replies(raw, streams, split):
    """Two Han characters, including common acknowledgements and follow-ups."""
    from cold_cases import utterances
    for name, msg in utterances(raw, streams, split):
        if PRIVATE.search(msg) or NOISE.search(msg) or BLOCK.search(msg) or '名字叫' in msg:
            continue
        word = re.split(r'[，。？、；,.;？！!?…]', msg, maxsplit=1)[0]
        if not re.fullmatch('[一-鿿]{2}', word):
            continue
        py = lazy_pinyin(word)
        if len(py) != 2 or not all(re.fullmatch('[a-z]+', s) for s in py):
            continue
        for kind, code in [('full', ''.join(py)), ('initial', py[0][0]+py[1][0]),
                           ('mixed', py[0]+py[1][0]), ('t9', ''.join(py)),
                           ('t9_initial', py[0][0]+py[1][0])]:
            yield name, kind, '', code, word


def unseen(path):
    """Unique short test targets absent even as substrings of the four training streams."""
    sys.path.insert(0, str(HERE.parent / 'spoken'))
    from nine_cases import variants
    verify(path, 'c34f9142d772fad903b7154373a727dd3c415728362d77f3761d5274566b2e6d')
    with path.open(encoding='utf-8') as f:
        for name, task, _, _, text in csv.reader(f, delimiter='\t', quoting=csv.QUOTE_NONE):
            if task != 't9_initial':
                raise ValueError('unexpected short test group')
            for row in variants(text):
                yield name, *row
            code = mixed(lazy_pinyin(text))
            yield name, 'alternating', '', code, text
            yield name, 't9_alternating', '', code, text


def external(path):
    """One replay per distinct short, complete utterance of the CPED test split."""
    sys.path.insert(0, str(HERE.parent / 'spoken'))
    from nine_cases import cped, complete_turn, variants
    seen = set()
    for name, turn in cped(path):
        text = complete_turn(turn)
        if not text or len(text) > 6 or text in seen or BLOCK.search(text):
            continue
        seen.add(text)
        for row in variants(text):
            yield name, *row
        code = mixed(lazy_pinyin(text))
        yield name, 'alternating', '', code, text
        yield name, 't9_alternating', '', code, text


def prefix(path):
    """Stop exactly one or two characters before the full reply."""
    with path.open(encoding='utf-8') as f:
        for name, kind, _, _, target in csv.reader(f, delimiter='\t', quoting=csv.QUOTE_NONE):
            if kind != 'full':
                continue
            py = lazy_pinyin(target)
            for n in (1, 2):
                if len(py) >= n + 3:
                    yield name, f'prefix{n}', '', ''.join(py[:-n]), target
                    yield name, f't9_prefix{n}', '', ''.join(py[:-n]), target
                if len(py) >= n + 4:
                    yield name, f'short{n}', '', ''.join(s[0] for s in py[:-n]), target
                    yield name, f't9_short{n}', '', ''.join(s[0] for s in py[:-n]), target


def varied(path):
    # One reproducible non-final abbreviation pattern per message. Only
    # omit an actual final, and retain at least one complete long syllable.
    with path.open(encoding='utf-8') as f:
        for name, kind, _, _, word in csv.reader(f, delimiter='\t', quoting=csv.QUOTE_NONE):
            if kind != 'full':
                continue
            py = lazy_pinyin(word)
            long = [i for i, s in enumerate(py) if len(s) > 1]
            if len(long) < 2:
                continue
            masks = [m for m in range(1, (1 << len(long)) - 1)
                     if any(m >> j & 1 and i < len(py)-1 for j, i in enumerate(long))]
            h = int.from_bytes(sha256(('typing:' + word).encode()).digest()[:4], 'big')
            mask = masks[h % len(masks)]
            for j, i in enumerate(long):
                if mask >> j & 1:
                    py[i] = py[i][0]
            code = ''.join(py)
            yield name, 'varied', '', code, word
            yield name, 't9_varied', '', code, word


def held_out(folder, split):
    pins = {name: sha for sha, name in (line.split() for line in
            (ROOT / 'docs/daily-prediction/streams.sha256').read_text().splitlines())}
    for name, prefix in [('lccc', ''), ('general', 'general.'), ('daily', 'daily.'), ('travel', 'travel.')]:
        if split == 'valid' and name == 'general':  # No development partition.
            continue
        path = folder / f'{prefix}{split}.lines'
        verify(path, pins['zh/' + path.name])
        yield name, path


def fragments(folder, split):
    """Two to six final initials typed at a word boundary, after committing at least two characters."""
    for name, path in held_out(folder, split):
        pairs = set()
        with path.open(encoding='utf-8') as f:
            for line in f:
                tokens = line.split('，', 1)[0].split()
                msg = ''.join(tokens)
                if (not re.fullmatch('[一-鿿]{4,32}', msg) or PRIVATE.search(msg)
                        or NOISE.search(msg) or BLOCK.search(msg) or '名字叫' in msg):
                    continue
                word = ''
                for token in reversed(tokens):
                    word = token + word
                    if len(word) > 6 or len(msg) - len(word) < 2:
                        break
                    if len(word) >= 2:
                        pairs.add((msg[:-len(word)], word))
        for left, word in sorted(pairs, key=lambda p: sha256(('compose:' + '\t'.join(p)).encode()).digest())[:2000]:
            yield name, 'initial', left, ''.join(s[0] for s in lazy_pinyin(word)), word


def word_endings(folder, split):
    for name, path in held_out(folder, split):
        pairs = set()
        with path.open(encoding='utf-8') as f:
            for line in f:
                words = line.split('，', 1)[0].split()
                if len(words) < 2 or len(words[-1]) > 4:
                    continue
                msg = ''.join(words)
                if (not re.fullmatch('[一-鿿]{3,24}', msg) or PRIVATE.search(msg)
                        or NOISE.search(msg) or BLOCK.search(msg) or '名字叫' in msg):
                    continue
                left = ''.join(words[:-1])
                if len(left) >= 2:
                    pairs.add((left, words[-1]))
        for left, last in sorted(pairs, key=lambda p: sha256('\t'.join(p).encode()).digest())[:1000]:
            yield name, 'last_word', left, '', last


def running_words(folder, split):
    """Mid-clause next words and inside-word completions with no typed keys."""
    for name, path in held_out(folder, split):
        middle, inside = set(), set()
        with path.open(encoding='utf-8') as f:
            for line in f:
                words = line.split('，', 1)[0].split()
                msg = ''.join(words)
                if (not re.fullmatch('[一-鿿]{4,32}', msg) or PRIVATE.search(msg)
                        or NOISE.search(msg) or BLOCK.search(msg) or '名字叫' in msg):
                    continue
                left = ''
                for i, word in enumerate(words):
                    if len(left) >= 2 and len(word) <= 4 and i+1 < len(words):
                        middle.add((left, word))
                    if left and 2 <= len(word) <= 5:
                        inside.add((left+word[0], word[1:]))
                    left += word
        for kind, pool in [('mid_word', middle), ('inside', inside)]:
            for left, word in sorted(pool, key=lambda p: sha256('\t'.join(p).encode()).digest())[:1000]:
                yield name, kind, left, '', word


def review(name):
    with (HERE.parent / 'words/zh_dialogue' / (name + '.tsv')).open(encoding='utf-8') as f:
        yield from csv.DictReader(f, delimiter='\t', quoting=csv.QUOTE_NONE)


def contexts():
    for r in review('homophones'):
        yield 'choices', r['模式'], r['本人前文'], r['输入码'], r['目标']
    for r in review('continuations'):
        yield 'continuations', 'next', r['本人前文'], '', r['续写']


def coverage():
    # This is deliberately an in-inventory diagnostic, never a test split.
    fixes = {r['写法']: r['首选键序'].split() for r in review('readings')}
    for line in (HERE / 'phrases.txt').read_text(encoding='utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        group, *items = line.split()
        for item in items:
            py = fixes.get(item) or lazy_pinyin(item)
            full, short = ''.join(py), ''.join(s[0] for s in py)
            yield group, 'full', '', full, item
            yield group, 't9', '', full, item
            if len(item) >= 3:
                yield group, 'initial', '', short, item
                yield group, 't9_initial', '', short, item
                yield group, 'alternating', '', mixed(py), item
                yield group, 't9_alternating', '', mixed(py), item
            if len(item) >= 4:
                yield group, 'next', item[:-2], '', item[-2:]
            if len(item) >= 5:
                yield group, 'after_prefix', item[:2], short[2:], item[2:]


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('work', type=Path, help='local output of training/spoken/nine_cases.py')
    cli.add_argument('--streams', type=Path, default=ROOT / 'data/daily/out/zh')
    cli.add_argument('--raw', type=Path, default=ROOT / 'data/daily/raw')
    cli.add_argument('--cped', type=Path, help='optional pinned test_split.csv, used only for replay')
    args = cli.parse_args()
    if args.cped:
        write(args.work / 'external.tsv', external(args.cped))
    write(args.work / 'test-unseen.tsv', unseen(args.work / 'test-novel.tsv'))
    for split, digest in CHAT.items():
        src = args.work / (split + '-chat.tsv')
        verify(src, digest)
        write(args.work / (split + '-brief.tsv'), short_replies(args.raw, args.streams, split))
        write(args.work / (split + '-common.tsv'), common(args.streams, split))
        write(args.work / (split + '-prefix.tsv'), prefix(src))
        write(args.work / (split + '-mix.tsv'), alternating(src))
        write(args.work / (split + '-varied.tsv'), varied(src))
        write(args.work / (split + '-ending.tsv'), word_endings(args.streams, split))
        write(args.work / (split + '-running.tsv'), running_words(args.streams, split))
        write(args.work / (split + '-compose.tsv'), fragments(args.streams, split))
    write(args.work / 'contexts.tsv', contexts())
    write(args.work / 'coverage.tsv', coverage())
