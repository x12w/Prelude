"""Summarize paired Java replays without disclosing source text or predictions."""
import argparse
import csv
from collections import defaultdict
import hashlib
from pathlib import Path

import numpy as np


def read(path):
    result = {}
    with path.open() as src:
        for line in src:
            fields = line.rstrip('\n').split('\t')
            key = tuple(fields[:7])
            if key in result or len(fields) < 10:
                raise ValueError(f'{path}: duplicate or malformed row')
            result[key] = tuple(map(int, fields[7:10]))
    return result


def conversation_ids(dataset):
    """Indices are local to the shuffled input file and are never user IDs."""
    result = defaultdict(dict)
    path = dataset / 'clusters.tsv'
    if path.exists():
        with path.open() as f:
            for code,group,row,unit in csv.reader(f,delimiter='\t'):
                if (group,row) in result[code]:
                    raise ValueError('duplicate cluster key')
                result[code][group,row] = unit
    return result


def clustered_means(diff, clusters, seed, scale=1.):
    """Resample whole conversations, including failures and unseen targets."""
    _, index = np.unique(clusters, return_inverse=True)
    lengths = np.bincount(index)
    sums = np.bincount(index, weights=diff)
    n = len(lengths)
    # Identical (length, sum) pairs contribute identically. Collapse them
    # before sampling to avoid allocating a draw per conversation.
    values, weights = np.unique(np.column_stack([lengths, sums]), axis=0, return_counts=True)
    counts = np.random.default_rng(seed).multinomial(n, weights/n, 10000)
    return (counts @ values[:, 1])*scale/(counts @ values[:, 0])


def interval(x, y, seed, clusters=None):
    # Equivalent to paired non-parametric resampling of rows within one
    # non-overlapping slice. A sentence contributes only once to any one row.
    diff = y.astype('i4') - x.astype('i4')
    bins = np.bincount(diff+1, minlength=3)
    if clusters is None:
        counts = np.random.default_rng(seed).multinomial(len(x), bins/len(x), 10000)
        changes = (counts[:, 2]-counts[:, 0])*100./len(x)
    else:
        changes = clustered_means(diff, clusters, seed, scale=100.)
    lo, hi = np.percentile(changes, [2.5,97.5])
    return int(bins[0]), int(bins[2]), round(lo, 3), round(hi, 3)


def paired(before, after, allow_subset=False, clusters=None):
    if not allow_subset and set(before) != set(after):
        raise ValueError('different targets in before and after runs')
    if set(after)-set(before):
        raise ValueError('missing before targets')
    counts = defaultdict(list)
    units = defaultdict(list)
    for key, y in after.items():
        x = before[key]
        code, group, row, partition, length, width, kind = key
        slices = [partition]
        # The 'all' and the oversampled 'long' sets can contain different
        # positions from the same sentence. Never compute short by subtraction.
        if partition == 'all' and int(length) < (12 if code == 'zh' else 8):
            slices.append('short')
        if code == 'zh' and partition != 'keys' and int(width) > 1:
            slices.append(partition + '-multi')
        elif code == 'zh' and kind == 'next' and int(width) == 1:
            # Pair these directly. Subtracting two confidence limits does
            # not recover the uncertainty of the single-character effect.
            slices.append(partition + '-single')
        if partition == 'long' and int(length) >= (20 if code == 'zh' else 12):
            slices.append('deep')
        if partition == 'keys':
            slices.append('first' if int(length)==0 else 'inside')
            if int(length) >= 12:
                slices.append('keys-12plus')
            if int(width):
                slices.append('with-history')
                if int(length)==0:
                    slices.append('first-with-history')
        for part in slices:
            counts[code, group, part, kind].append((x[0],y[0],x[2],y[2]))
            if clusters is not None:
                units[code, group, part, kind].append(clusters.get((group,row), 'row-'+row))
            if code == 'zh' and kind == 'next':
                counts[code, group, part, 'head'].append((x[1],y[1],x[2],y[2]))
                if clusters is not None:
                    units[code, group, part, 'head'].append(clusters.get((group,row), 'row-'+row))
    for (code, group, part, kind), values in sorted(counts.items()):
        a, b, ta, tb = np.asarray(values).T
        record = dict(code=code, corpus=group, slice=part, task=kind, n=len(a))
        ids = units.get((code,group,part,kind))
        for k in (1,3,5):
            x = (a > 0) & (a <= k)
            y = (b > 0) & (b <= k)
            record['before'+str(k)] = int(x.sum())
            record['after'+str(k)] = int(y.sum())
            record['delta'+str(k)] = round((y.mean()-x.mean())*100, 3)
            if k==3:
                seed = int.from_bytes(hashlib.sha256(str((code,group,part,kind)).encode()).digest()[:8],'big')
                lost, won, lo, hi = interval(x, y, seed, ids)
                record.update(lost3=lost, gained3=won, low3=lo, high3=hi)
        for times,name in [(ta,'before'),(tb,'after')]:
            record[name+'50ms'],record[name+'95ms'] = np.round(np.percentile(times,[50,95])*1e-6,3)
        for k in (1,5):
            x = (a > 0) & (a <= k)
            y = (b > 0) & (b <= k)
            record['lost'+str(k)] = int((x & ~y).sum())
            record['gained'+str(k)] = int((y & ~x).sum())
        if ids is not None:
            record['clusters'] = len(set(ids))
        yield record


def verify_pool(pool, summary):
    """Confirm that lifting the display limit preserved all top-k counts."""
    with summary.open() as f:
        visible = {}
        for row in csv.DictReader(f, delimiter='\t'):
            if row['code'] == 'zh' and row['task'] == 'next':
                key = row['corpus'], row['slice']
                if key in visible:
                    raise ValueError(f'{summary}: duplicate slice {key}')
                visible[key] = tuple(int(row[k]) for k in ('n','after1','after3','after5'))
    seen = set()
    total = 0
    with pool.open() as f:
        for row in csv.DictReader(f, delimiter='\t'):
            key = row['corpus'], row['slice']
            n, first, third, fifth = actual = tuple(int(row[k]) for k in ('n','top1','top3','top5'))
            if key in seen or visible.get(key) != actual:
                raise ValueError(f'{pool}: displayed ranks disagree for {key}')
            seen.add(key)
            misses = [int(row[k]) for k in ('missing_entry','missing_label','not_recalled','below3')]
            if (min(misses)<0 or sum(misses)+third != n or third+misses[-1] != int(row['pool'])
                    or not 0 <= first <= third <= fifth <= int(row['pool']) <= n):
                raise ValueError(f'{pool}: inconsistent miss counts for {key}')
            if not key[1].endswith('-multi'):
                total += n
    # 'short', 'deep' and '*-single' are additional derived report slices.
    required = {key for key in visible if key[1] not in ('short','deep') and not key[1].endswith('-single')}
    if not total or required-seen:
        raise ValueError(f'{pool}: incomplete candidate counts {required-seen}')
    return total


def report(before, after, output, subset, interviews=None, reference_subset=False):
    results = []
    clusters = None
    if interviews:
        with interviews.open() as f:
            clusters = {(group,row): unit for group,row,unit in csv.reader(f, delimiter='\t')}
    units = conversation_ids(after.parent)
    for path in sorted((before if reference_subset else after).glob('??.tsv')):
        baseline = read(before/path.name)
        rows = read(after/path.name)
        if reference_subset:
            if not baseline or baseline.keys()-rows.keys():
                raise ValueError('reference must be a nonempty subset of the full replay')
            rows = {key:rows[key] for key in baseline}
        if clusters is not None and any((k[1],k[2]) not in clusters for k in rows):
            raise ValueError('missing interview ID')
        ids = clusters if clusters is not None else units[path.stem] if units else None
        results.extend(paired(baseline,rows,subset,ids))
    if not results:
        raise ValueError('empty replays')
    with output.open('w',newline='') as dst:
        writer = csv.DictWriter(dst, delimiter='\t', fieldnames=list(results[0]),lineterminator='\n')
        writer.writeheader()
        writer.writerows(results)
    for r in results:
        if r['slice'] not in ('long','long-multi','keys','all'):
            continue
        if r['task'] not in ('next','key','prefix','full') and not r['task'].startswith('key-'):
            continue
        n = r['n']
        cells = ' '.join('%5.1f→%5.1f' % (r['before'+str(k)]*100/n, r['after'+str(k)]*100/n)
                         for k in (1,3,5))
        print('%s %-9s %-10s %-11s %5d %s' % (r['code'],r['corpus'],r['slice'],r['task'],n,cells))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('before', type=Path)
    parser.add_argument('after', type=Path)
    parser.add_argument('output', type=Path)
    subset = parser.add_mutually_exclusive_group()
    subset.add_argument('--subset', action='store_true', help='after contains a subset of before rows')
    subset.add_argument('--reference-subset', action='store_true', help='before contains a subset of after rows')
    parser.add_argument('--interviews', type=Path, help='use interview-clustered bootstrap for spoken.py')
    a = parser.parse_args()
    report(a.before, a.after, a.output, a.subset, a.interviews, a.reference_subset)
