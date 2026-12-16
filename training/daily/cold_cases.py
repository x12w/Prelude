#!/usr/bin/env python3
"""Initials with neither left context nor history. One first clause per turn.

The files below contain source text and are local evaluation inputs only.
Run with the same training streams as training/desktop/initials.py.
"""
import argparse
from collections import Counter
import csv
import hashlib
from pathlib import Path
import re
import subprocess
import tempfile

from pypinyin import lazy_pinyin

import mandarin
from sources import HERE, ROOT, source


def utterances(raw, work, split):
    with (work / (split + '.lines')).open() as f:
        for row in f:
            yield 'lccc', row.strip().replace(' ', '')
    for corpus in ('cs', 'ascend'):
        if corpus == 'cs':
            part = 'dev' if split == 'valid' else 'test'
            with source(raw, f'cs-{part}.txt').open() as f:
                for row in f:
                    fields = row.split(maxsplit=1)
                    if len(fields) == 2:
                        yield 'cs-dialogue', fields[1].strip().replace(' ', '')
        else:
            part = 'validation' if split == 'valid' else 'test'
            with source(raw, f'ascend-{part}.csv').open() as f:
                for row in csv.DictReader(f):
                    yield 'ascend', row['transcription'].strip().replace(' ', '')


def generate(raw, work, output):
    cases = {}
    for split in ('valid', 'test'):
        for name, msg in utterances(raw, work, split):
            if (mandarin.PRIVATE.search(msg) or mandarin.NOISE.search(msg)
                    or re.search('我叫|名字叫|手机号|身份证号', msg)):
                continue
            word = re.split(r'[，。？、；,.;？！!?…]', msg, maxsplit=1)[0]
            if not re.fullmatch('[一-鿿]{7,24}', word):
                continue
            size = '07-10' if len(word) <= 10 else '11-16' if len(word) <= 16 else '17-24'
            cases.setdefault(word, (split, name + '-' + size))
    paths = [work / (prefix + 'train.lines') for prefix in ('', 'general.', 'daily.', 'travel.')]
    with tempfile.TemporaryDirectory() as tmp:
        exe = Path(tmp) / 'overlap'
        subprocess.run(['rustc', '-O', '--edition=2021', HERE / 'overlap.rs', '-o', exe], check=True)
        found = subprocess.check_output([exe, *paths], input='\n'.join(cases), encoding='utf-8')
    exclude = set(map(int, found.splitlines()))
    print('distinct', len(cases), 'inside training clauses', len(exclude))
    output.mkdir(parents=True, exist_ok=True)
    for part in ('valid', 'test'):
        dest = output / (part + '-cold.tsv')
        counts = Counter()
        with dest.open('w', encoding='utf-8') as f:
            for i, (word, (split, group)) in enumerate(cases.items()):
                if split != part or i in exclude:
                    continue
                keys = ''.join(p[0] for p in lazy_pinyin(word))
                if len(keys) != len(word) or not re.fullmatch('[a-z]+', keys):
                    continue
                print(group, 'initial', '', keys, word, sep='\t', file=f)
                counts[group] += 1
        print(part, dict(counts), hashlib.sha256(dest.read_bytes()).hexdigest())


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('output', type=Path)
    p.add_argument('--raw', type=Path, default=ROOT / 'data/daily/raw')
    p.add_argument('--work', type=Path, default=ROOT / 'data/daily/out/zh')
    args = p.parse_args()
    generate(args.raw, args.work, args.output)
