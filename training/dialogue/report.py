#!/usr/bin/env python3
"""Pair exact whole-input ranks. Write counts only, never contexts, keys or outputs."""
import argparse
from collections import Counter, defaultdict
import csv
from pathlib import Path
import re

TOP = (1, 3, 5)
BASIC = ('n', 'target_chars', 'before_edits', 'after_edits', 'before_shown', 'after_shown',
         'before_found', 'after_found', 'changed_lists')
FIELDS = BASIC + tuple(f'{key}{k}' for k in TOP for key in ('before', 'after', 'gained', 'lost'))


def rows(path):
    with path.open(encoding='utf-8') as f:
        yield from csv.reader(f, delimiter='\t', quoting=csv.QUOTE_NONE)


def outcome(row):
    if (len(row) != 9 or not re.fullmatch('(?:[0-9a-f]{16}|[0-9a-f]{64})', row[8])
            or row[7] != '-' and not re.fullmatch('[0-9a-f]{64}', row[7])):
        raise ValueError('invalid per-input digest')
    rank, shown, edits, width, found = map(int, row[2:7])
    if (min(rank, shown, edits, width, found) < 0 or shown > 1
            or rank != (found if found <= 5 else 0) or (found and not width)
            or (not shown and width)):
        raise ValueError('invalid per-input outcome')
    return rank, shown, edits, found > 0


def paired(cases, before, after, split_sources=False):
    result = defaultdict(Counter)
    for num, (task, old, new) in enumerate(zip(rows(cases), rows(before), rows(after), strict=True), 1):
        if len(task) != 5 or task[:2] != old[:2] or task[:2] != new[:2] or not task[4]:
            raise ValueError(f'mismatched replay at {cases.name}, row {num}')
        b, sb, eb, fb = outcome(old)
        a, sa, ea, fa = outcome(new)
        if len(old[-1]) != len(new[-1]):
            raise ValueError(f'incompatible profiles at {cases.name}, row {num}')
        values = dict(zip(BASIC, (1, len(task[4]), eb, ea, sb, sa, fb, fa, old[-1] != new[-1]), strict=True))
        for k in TOP:
            hit_b, hit_a = 0 < b <= k, 0 < a <= k
            values[f'before{k}'] = hit_b
            values[f'after{k}'] = hit_a
            values[f'gained{k}'] = hit_a and not hit_b
            values[f'lost{k}'] = hit_b and not hit_a
        result['all', task[1]].update(values)
        if split_sources:
            result[task[0], task[1]].update(values)
    if not result:
        raise ValueError(f'empty replay for {cases.name}')
    for (source, kind), counts in sorted(result.items()):
        yield source, kind, *(counts[name] for name in FIELDS)


def compare(cases, pairs, tasks, sources=False):
    yield ('profile', 'suite', 'source', 'task', *FIELDS)
    for profile, old, new in pairs:
        for suite in tasks:
            for row in paired(cases / (suite + '.tsv'), Path(old.format(task=suite)), Path(new.format(task=suite)),
                              sources or suite in ('coverage', 'contexts')):
                yield profile, suite, *row


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('cases', type=Path)
    cli.add_argument('output', type=Path)
    cli.add_argument('--pair', nargs=3, metavar=('PROFILE', 'OLD-{task}.tsv', 'NEW-{task}.tsv'),
                     required=True, action='append')
    cli.add_argument('--tasks', nargs='+', required=True)
    cli.add_argument('--sources', action='store_true')
    args = cli.parse_args()
    summary = list(compare(args.cases, args.pair, args.tasks, args.sources))
    with args.output.open('w', encoding='utf-8', newline='') as out:
        csv.writer(out, delimiter='\t', lineterminator='\n').writerows(summary)
