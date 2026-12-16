"""Follow a word from an empty buffer through every keystroke.

The answer and its reading build the replay only. The engine observes just
the text to the left of the cursor and the keys entered so far.
"""
import argparse
import csv
from collections import defaultdict
from pathlib import Path
import re

import numpy as np
from report import clustered_means, conversation_ids, interval


def examples(work, split):
    from pypinyin import lazy_pinyin

    for directory in (split, 'contacts-'+split, 'overflow-'+split):
        folder = work/directory
        units = conversation_ids(folder).get('zh')
        with (folder/'zh.tsv').open() as stream:
            for name, row, part, count, left, word, spelling in csv.reader(stream, delimiter='\t'):
                if not 2 <= len(word) <= 5:
                    continue
                group = name
                if directory == split:
                    if name not in ('lccc','daily','travel') or part != 'long':
                        continue
                elif directory.startswith('contacts-'):
                    # A small, separately labelled diagnostic, never pooled.
                    group = 'contact-'+name
                else:
                    if part != '33plus-words':
                        continue
                    spelling = ''.join(lazy_pinyin(word))
                if not re.fullmatch('[a-z]{3,12}', spelling):
                    continue
                unit = units[name,row] if units and name != 'daily' else row
                for mode in ('full','t9_full'):
                    yield group, mode, left, spelling, word, unit


def generate(work, split):
    dest = work/split/'continuity.tsv'
    with dest.open('w') as stream, dest.with_suffix('.indices').open('w') as refs:
        for group, mode, left, code, word, unit in examples(work, split):
            print(group, mode, len(code), unit, sep='\t', file=refs)
            for at in range(len(code)+1):
                print(group, mode, left, code[:at], word, sep='\t', file=stream)
    return dest


def saved_keys(ranks, k):
    """Idealized early tap. Full spelling costs its length with no confirmation."""
    size = len(ranks)-1
    visible = (ranks >= 1) & (ranks <= k)
    # Waiting until the last letter to tap cannot save a keystroke. Include
    # every miss in the denominator, including words absent from the lexicon.
    return np.maximum(size-1-np.argmax(visible, axis=0), 0)*visible.any(axis=0)


def saving_report(results, path):
    with path.open('w') as stream:
        print('corpus','mode','top','words','letters','before_saved','after_saved',
              'before_words','after_words','lost','won','delta_per_word','lo95','hi95','clusters',
              sep='\t', file=stream)
        for key, values in sorted(results.items()):
            units, sizes, x, y = zip(*values)
            delta = np.subtract(y, x)
            lo, hi = np.percentile(clustered_means(delta, units, 202612), [2.5, 97.5])
            print(*key,len(x),sum(sizes),sum(x),sum(y),np.count_nonzero(x),np.count_nonzero(y),
                  (delta<0).sum(),(delta>0).sum(),round(delta.mean(),4),round(lo,4),round(hi,4),
                  len(set(units)),sep='\t',file=stream)


def summarize(cases, before, after, report, savings=None):
    results = defaultdict(list)
    saved = defaultdict(list)
    with cases.with_suffix('.indices').open() as refs, before.open() as a, after.open() as b:
        for group, mode, size, unit in csv.reader(refs, delimiter='\t'):
            ranks = []
            for _ in range(int(size)+1):
                pair = []
                for stream in (a,b):
                    name, task, rank, _ = next(stream).strip().split('\t')
                    if (name,task) != (group,mode):
                        raise ValueError('mismatched spelling experiment')
                    pair.append(int(rank))
                ranks.append(pair)
            ranks = np.asarray(ranks)
            hits = (ranks >= 1) & (ranks <= 3)
            if savings:
                for k in (1, 3):
                    x, y = saved_keys(ranks, k)
                    saved[group, mode, k].append((unit, int(size), x, y))
            # "entire" includes empty through penultimate. The exact,
            # complete spelling has its own row. Conditional retention is
            # reported on the same subset of initially correct predictions.
            rows = {'empty': hits[0:1], 'first': hits[1:2], 'partial': hits[1:-1],
                    'entire': hits[:-1].all(axis=0,keepdims=True), 'exact': hits[-1:]}
            if hits[0].all():
                rows['both-started'] = rows['entire']
            for kind, values in rows.items():
                results[group, mode, kind].extend((unit,x,y) for x,y in values)
        if a.readline() or b.readline():
            raise ValueError('extra predictions')
    with report.open('w') as stream:
        print('corpus','mode','stage','n','before3','after3','lost','won','delta_pp',
              'lo95_pp','hi95_pp','clusters',sep='\t',file=stream)
        for key, values in sorted(results.items()):
            units, x, y = map(np.asarray,zip(*values))
            lost, won, lo, hi = interval(x, y, 202612, units)
            print(*key,len(x),sum(map(int,x)),sum(map(int,y)),lost,won,
                  round((won-lost)*100/len(x),3),lo,hi,len(set(units)),sep='\t',file=stream)
    if savings:
        saving_report(saved, savings)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work',type=Path)
    parser.add_argument('split',choices=['test','valid'])
    parser.add_argument('--report',nargs=3,type=Path,metavar=('BEFORE','AFTER','DEST'))
    parser.add_argument('--savings',type=Path)
    args = parser.parse_args()
    if args.report:
        summarize(args.work/args.split/'continuity.tsv',*args.report,savings=args.savings)
    elif args.savings:
        parser.error('--savings requires --report')
    else:
        generate(args.work,args.split)
