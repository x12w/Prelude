"""Build common held-out inputs for both versions of the live Java decoder.

No vocabulary filtering. Within each slice, sample one position per sentence.
Short and long slices overlap. Do not sum them into a purported sample size.
"""
import argparse
from pathlib import Path
import random
import re
from pypinyin import lazy_pinyin

from sources import LOCALES

SEED = 310992
LETTERS = re.compile('[a-z]+')
T9 = str.maketrans(
    'abcdefghijklmnopqrstuvwxyz', (Path(__file__).resolve().parents[2] / 'prediction/t9.txt').read_text('ascii').strip()
)


def positions(code, row, rng):
    han = code == 'zh'
    words = [s.partition(':')[0] for s in row]
    n = 0
    options, long = [], []
    for j, word in enumerate(words):
        if n and word != '，':
            options.append((j, n))
            if n >= (12 if han else 8):
                long.append((j, n))
        if word != '，':
            n += len(word) if han else 1
    for group, choices in [('all', options), ('long', long)]:
        if not choices:
            continue
        j, n = rng.choice(choices)
        before = ('' if han else ' ').join(words[:j])
        gold = words[j]
        if han:
            reading = ''.join(lazy_pinyin(gold))
            if not LETTERS.fullmatch(reading):
                reading = ''
        elif code == 'en':
            reading = gold
        else:
            reading = row[j].split(':')[1]
        yield group, n, before, gold, reading


def key_cases(code, text, rng):
    if code == 'en':
        row = text.replace("'", '').split()
        j = rng.randrange(len(row))
        old = row[j-1][-12:] if j and rng.random() < .55 else ''
        spans = [('english', old, row[j])]
    else:
        parts = [s for s in text.replace(' ', '').split('，') if len(s) >= 2]
        if not parts:
            return
        sounds = lazy_pinyin(rng.choice(parts))
        if not all(LETTERS.fullmatch(s) for s in sounds):
            return
        k = rng.randint(1, min(len(sounds)-1, 5)) if rng.random() < .55 else 0
        full = ''.join(sounds)
        spans = []
        for mode, seq in [('full', sounds), ('initial', [s[0] for s in sounds]),
                          ('mixed', [s[0] if rng.random()<.42 else s for s in sounds])]:
            if mode == 'mixed' and (''.join(seq) == full or len(''.join(seq)) == len(sounds)):
                continue
            old, now = ''.join(seq[:k])[-12:], ''.join(seq[k:])
            spans.append((mode, old, now))
            if mode == 'full':
                spans.append(('t9', old.translate(T9), now.translate(T9)))
    for mode, old, now in spans:
        j = rng.randrange(len(now))
        yield mode, old, now[:j], now[j]


def build(out, directory, code, split, limit):
    work = out / code
    directory.mkdir(exist_ok=True, parents=True)
    with (directory/(code+'.tsv')).open('w', encoding='utf-8') as stream, (
            directory/(code+'.keys.tsv')).open('w', encoding='utf-8') as keys:
        for f in sorted(work.glob('*'+split+'.lines')):
            if f.stem.split('.')[-1] != split:
                continue
            group = f.stem.split('.')[0] if '.' in f.stem else {'zh':'lccc', 'en':'soda'}.get(code,'general')
            rng = random.Random(f'{SEED}/{code}/{f.stem}')
            key_rng = random.Random(f'{SEED}/key/{code}/{f.stem}')
            pool = f.read_text().splitlines()
            rng.shuffle(pool)
            quota = {'all': limit, 'long': limit}
            for i, text in enumerate(pool):
                if not any(quota.values()) and i>=limit*2:
                    break
                if code in ('zh','en') and i < limit*2:
                    for item in key_cases(code, text, key_rng):
                        print(group, i, *item, sep='\t', file=keys)
                if not any(quota.values()):
                    continue
                for case in positions(code, text.split(), rng):
                    if quota[case[0]]:
                        quota[case[0]] -= 1
                        print(group, i, *case, sep='\t', file=stream)
            print(code, group, *(f'{k}={limit-n}' for k,n in quota.items()), flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('out', type=Path)
    p.add_argument('cases', type=Path)
    p.add_argument('split', choices=['valid','test'])
    p.add_argument('--code', choices=LOCALES, action='append')
    p.add_argument('--limit', type=int, default=5000)
    args = p.parse_args()
    for code in args.code or LOCALES:
        build(args.out, args.cases, code, args.split, args.limit)
