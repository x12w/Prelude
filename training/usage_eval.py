#!/usr/bin/env python3
"""Cold-start homophone replay for PredictionEval and native-eval.

Generate cases from the checked, held-out Chinese streams, or summarize two
--outcomes files in that order. Only dictionary words appear in the local
case file. Do not feed the evaluation counts back into training.
"""
import argparse
from collections import defaultdict
from pathlib import Path

from usage import LEXICON, LEX_SHA, ROOT, counts, read_checked


def cases(work, split):
    primary = {}
    for line in read_checked(LEXICON, LEX_SHA).decode('utf-8').splitlines():
        w, spelling, raw = line.split('\t')
        if w not in primary or int(raw) > primary[w][0]:
            primary[w] = int(raw), spelling.replace(' ', '')
    for source, file in [('lccc', split), ('general', 'general.test')]:
        if source == 'general' and split == 'valid':
            continue  # There is no general.valid on the pinned manifest.
        terms, chars = counts(work / (file + '.lines'), primary, None)
        for kind, values in [('char', chars), ('word', terms)]:
            group = source + '-' + kind
            items = [(n, w) for w, n in values.items() if n >= 2 and (kind == 'char' or 2 <= len(w) <= 4)]
            for n, w in sorted(items, key=lambda x: (-x[0], x[1]))[:1000]:
                spelling = primary[w][1]
                if len(spelling) >= 2:
                    for mode in ['full', 't9']:
                        yield (group, mode, '', spelling, w), n


def summary(rows, files):
    print('source\tmode\tn\tversion\ttop1\ttop3\ttop5\tweighted1\tweighted3\tweighted5')
    for name, path in zip(('before', 'after'), files):
        result = path.read_text(encoding='utf-8').splitlines()
        if len(result) != len(rows):
            raise ValueError(f'{path}: number of cases changed')
        totals = defaultdict(lambda: [0] * 8)
        for ((source, mode, *_), votes), line in zip(rows, result):
            fields = line.split('\t')
            if len(fields) < 4 or fields[:2] != [source, mode] or not 0 <= int(fields[2]) <= 5:
                raise ValueError(f'{path}: wrong ordering or rank')
            rank = int(fields[2])
            values = totals[source, mode]
            values[0] += 1
            values[1] += votes
            for i, limit in enumerate([1, 3, 5]):
                if 0 < rank <= limit:
                    values[2 + i] += 1
                    values[5 + i] += votes
        for (source, mode), (size, mass, *hits) in totals.items():
            pct = [f'{100 * n / (size if i < 3 else mass):.2f}' for i, n in enumerate(hits)]
            print(source, mode, size, name, *pct, sep='\t')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--work', type=Path, default=ROOT / 'data/daily/out/zh')
    parser.add_argument('--split', choices=['valid', 'test'], default='test')
    parser.add_argument('--compare', type=Path, nargs=2, metavar=('BEFORE', 'AFTER'))
    args = parser.parse_args()
    rows = list(cases(args.work, args.split))
    if args.compare:
        summary(rows, args.compare)
    else:
        for fields, _ in rows:
            print(*fields, sep='\t')
