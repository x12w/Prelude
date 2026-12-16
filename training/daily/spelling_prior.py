"""Closed-vocabulary chat spelling priors for nine keys and one key bounce.

Only existing dictionary entries are allowed. For compounds outside the
main dictionary we write their verified single-character IDs, never strings.
Frequencies are quantized, with at most one vote per normalized message.
"""
import argparse
from collections import Counter
import hashlib
import math
from pathlib import Path
import re
import struct

import jieba
from pypinyin import lazy_pinyin

from sources import ROOT, verify


def lexicon():
    main = ROOT / 'data/lexicon.tsv'
    verify(main, 'bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c')
    other = Path(jieba.__file__).parent / 'dict.txt'
    verify(other, '7197c3211ddd98962b036cdf40324d1ea2bfaa12bd028e68faa70111a88e12a8')
    words, parts, allowed = {}, {}, set()
    with main.open(encoding='utf-8') as f:
        for i, row in enumerate(f):
            word, syllables, _ = row.split('\t')
            if len(word) == 1:
                parts[word, syllables] = i
            elif 2 <= len(word) <= 5:
                words.setdefault(word, i)
    with other.open(encoding='utf-8') as f:
        for row in f:
            word, _, pos = row.split()
            if not pos.startswith(('nr', 'nt', 'nz')) and re.fullmatch('[一-鿿]{2,5}', word):
                allowed.add(word)
    return i + 1, words, parts, allowed


def collect(stream):
    hashes = dict(reversed(row.split()) for row in
                  (ROOT / 'docs/daily-prediction/streams.sha256').read_text().splitlines())
    verify(stream, hashes['zh/train.lines'])
    counts, heads = Counter(), Counter()
    with stream.open(encoding='utf-8') as f:
        for row in f:
            terms = row.split()
            counts.update({term for term in terms if 2 <= len(term) <= 5})
            if terms and 2 <= len(terms[0]) <= 5:
                heads[terms[0]] += 1
    return counts, heads


def encode(counts, heads, dest):
    total, words, parts, allowed = lexicon()
    def bucket(n):
        return round(math.log1p(n) * 16)
    rows = []
    for word, n in sorted(counts.items(), key=lambda t: (-t[1], t[0])):
        if n < 16 or len(rows) == 65535:
            break
        if word in words:
            ids = [words[word]]
        elif word in allowed:
            sounds = lazy_pinyin(word)
            if len(sounds) != len(word):
                continue
            ids = [parts.get(pair) for pair in zip(word, sounds)]
            if None in ids:
                continue
        else:
            continue
        rows.append(struct.pack('>BBB' + 'I'*len(ids), bucket(n), bucket(heads[word]), len(ids), *ids))
    data = struct.pack('>4sII', b'PCS1', total, len(rows)) + b''.join(rows)
    dest.write_bytes(data)
    print(len(rows), 'spellings', len(data), 'bytes', hashlib.sha256(data).hexdigest())


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('output', type=Path)
    cli.add_argument('--stream', type=Path, default=ROOT / 'data/daily/out/zh/train.lines')
    args = cli.parse_args()
    encode(*collect(args.stream), args.output)
