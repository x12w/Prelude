"""An evaluation-only slice of adjacent sentences in the same real LCCC message.

Both clauses must be members of the same prepared evaluation split. A donor
sentence from a different conversation is a negative control only. The labels
are drawn from the second sentence. Never concatenate separate messages.
"""

import argparse
from collections import Counter, defaultdict
import csv
import gzip
import json
from pathlib import Path
import random

import mandarin as zh
from sources import source

STOPS = '。？！；?!;'


def adjacent(message, allowed):
    raw = message.replace(' ', '')
    if not list(zh.normalize(raw)):
        return
    cuts = [-1] + [m.start() for m in zh.SENTENCE.finditer(raw)] + [len(raw)]
    for start, cut, end in zip(cuts, cuts[1:], cuts[2:]):
        if (
            raw[cut] not in STOPS
            or cut - start < 6
            or end - cut < 5
            or not zh.HAN.fullmatch(raw[cut - 1])
            or not zh.HAN.fullmatch(raw[cut + 1])
        ):
            continue
        before, current = (
            zh.OTHER.sub('，', s).strip('，') for s in (raw[start + 1 : cut], raw[cut + 1 : end])
        )
        if before not in allowed or current not in allowed or before == current:
            continue
        candidates = defaultdict(list)
        text = ''
        for word in allowed[current]:
            n = len(text.replace('，', ''))
            # Count only input visible to the IME. No right context in any model input.
            left = before + raw[cut] + text
            count = sum(map(len, zh.HAN.findall(left[-64:])))
            if word != '，' and 3 <= n and len(text) <= 55 and count >= 12:
                point = (text, word, count)
                candidates['long'].append(point)
                if len(word) > 1:
                    candidates['words'].append(point)
                    if word in left[-64 : -(1 + len(text))] and word not in text:
                        candidates['repeated'].append(point)
            text += word
        if candidates:
            yield before, raw[cut], current, candidates


def collect(cache, folder, split):
    with (folder / (split + '.lines')).open() as f:
        allowed = {line.strip().replace(' ', ''): line.split() for line in f}
    used, records = set(), []
    with gzip.open(source(cache, split + '.gz'), 'rb') as src:
        for group, line in enumerate(src):
            for message in json.loads(line):
                for prior, mark, current, choices in adjacent(message, allowed):
                    if current in used:
                        continue
                    used.add(current)
                    records.append((group, prior, mark, choices))
    return records


def build(records, dest):
    rows, controls, clusters = [], [], []
    choose, replace = random.Random(61076), random.Random(91248)
    for i, (group, prior, mark, options) in enumerate(records):
        # Exclude any case without an independent donor of sufficient length.
        donors = [
            b
            for owner, b, _, _ in records
            if owner != group and len(b) >= len(prior) and not b.endswith(prior)
        ]
        if not donors:
            continue
        other = replace.choice(donors)[-len(prior) :]
        clusters.append(('zh', 'message', i, group))
        for name, items in options.items():
            text, word, count = choose.choice(items)
            for dest_rows, cue in ((rows, prior), (controls, other)):
                dest_rows.append(('message', i, name, count, cue + mark + text, word, ''))
    (dest / 'control').mkdir(parents=True, exist_ok=True)
    for path, data in [('clusters.tsv', clusters), ('zh.tsv', rows), ('control/zh.tsv', controls)]:
        with (dest / path).open('w') as f:
            csv.writer(f, delimiter='\t', lineterminator='\n').writerows(data)
    print(
        dest.name,
        len(clusters),
        'sentence pairs',
        len({r[-1] for r in clusters}),
        'conversations',
        dict(Counter(r[2] for r in rows)),
    )


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for name in ('cache', 'folder', 'dest'):
        p.add_argument(name, type=Path)
    p.add_argument('--split', choices=('valid', 'test'), default='test')
    a = p.parse_args()
    build(collect(a.cache, a.folder, a.split), a.dest)
