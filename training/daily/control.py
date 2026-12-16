"""Negative control for the first 32 positions of a 64-unit Chinese input.

Only for evaluation, never feed this directory into training. Keep the last
32 code units identical. Replace earlier characters by the end of a different
sentence of the same source and length stratum. No right-hand context is used.
"""
import argparse
import csv
from collections import defaultdict
from pathlib import Path
import random

from report import conversation_ids


def replace(rows, groups):
    bins = defaultdict(list)
    for row in rows:
        if row[2]=='33plus-words':
            bins[row[0]].append(row)
    for source,subset in sorted(bins.items()):
        if len(subset)<2:
            continue  # No donor available for a singleton stratum.
        rng = random.Random('earlier/64607/'+source)
        for original in subset:
            prefix = original[4][-64:]
            if len(prefix)<=32:
                raise ValueError('expected over 32 Han characters')
            width = len(prefix)-32
            for attempt in range(500):
                donor = rng.choice(subset)
                if groups.get((source,donor[1]),donor[1])==groups.get((source,original[1]),original[1]):
                    continue
                other = donor[4][-width:]
                if other!=prefix[:-32] and len(other)==width:
                    break
            else:
                raise ValueError('no independent donor')
            result = original.copy()
            result[4] = other + prefix[-32:]
            # Keep all row keys, partitions and lengths indexed by the
            # original context, exactly as in the clipped evaluation.
            yield result


def build(dataset):
    groups = conversation_ids(dataset).get('zh',{})
    if (dataset/'interviews.tsv').exists():
        with (dataset/'interviews.tsv').open() as f:
            groups = {(s,i):g for s,i,g in csv.reader(f,delimiter='\t')}
    dest = dataset/'control'
    dest.mkdir(exist_ok=True)
    with (dataset/'zh.tsv').open() as src, (dest/'zh.tsv').open('w') as out:
        rows = csv.reader(src,delimiter='\t')
        csv.writer(out,delimiter='\t',lineterminator='\n').writerows(replace(rows,groups))


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('datasets',type=Path,nargs='+')
    a = parser.parse_args()
    for dataset in a.datasets:
        build(dataset)
