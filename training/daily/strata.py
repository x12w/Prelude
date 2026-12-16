"""Explain held-out Chinese gains on predictable word boundaries and repeated terms.

The predictability split depends solely on the *left* suffix and training
counts, irrespective of which continuation the test author actually chose.
The repeat split is a separate retrospective error analysis using the target.
Neither split affects any model, feature, threshold or evaluation sampling.
"""
import argparse
from collections import Counter
import csv
from itertools import chain
from pathlib import Path

from report import conversation_ids, paired, read

MASK = (1 << 46) - 1


def dominant(counts):
    # count_links.cpp without --inside. The denominator includes OOV answers.
    # At support >=32 and >=50% share, the numerator is always large enough
    # to survive count_links' output thresholds (10 or 16).
    found = set()
    with counts.open() as f:
        for line in f:
            h, word, n, total = map(int, line.split())
            size = h >> 46
            if word >= 16384:
                raise ValueError('use boundary counts, not counts made with --inside')
            if size > 5:
                break
            if size >= 2 and total >= 32 and 2*n >= total:
                found.add(h)
    if not found:
        raise ValueError('no dominant suffixes')
    return found


def predictable(text, ids, groups):
    h = 0
    for size, ch in enumerate(reversed(text[-5:]), 1):
        i = ids.get(ch, 1)
        if i < 2:
            break
        h = (h*16387+i) & MASK
        if (size << 46 | h) in groups:
            return True
    return False


def occurrence(text, gold):
    if len(gold) < 2:
        return None
    if gold not in text[-64:]:
        return 'new'
    return 'recent' if gold in text[-32:] else 'earlier'


def suffix(text):
    return text.replace('，','').replace(' ','')[-12:]


def observed(work, datasets):
    """Find the exact last twelve Han characters anywhere in a training sentence.

    This is stricter than checking whole-message duplicates. Use only the
    visible left context to classify examples and never write a text index.
    """
    pending = set()
    for folder in datasets:
        with (folder/'zh.tsv').open() as src:
            for _,_,part,_,text,_,_ in csv.reader(src,delimiter='\t'):
                if part in ('long','33plus-words'):
                    prefix = suffix(text)
                    if len(prefix)!=12:
                        raise ValueError('short left context in long split')
                    pending.add(prefix)
    seen = set()
    for path in sorted(work.glob('*train.lines')):
        with path.open() as f:
            for line in f:
                text = line.strip().replace(' ','').replace('，','')
                for i in range(len(text)-11):
                    span = text[i:i+12]
                    if span in pending:
                        seen.add(span)
                        pending.remove(span)
    print('distinct 12-Han histories',len(seen),'seen',len(pending),'unseen')
    return seen


def analyze(folder, ids, groups, reference, candidate, seen=None):
    before = read(folder / reference / 'zh.tsv')
    after = read(folder / candidate / 'zh.tsv')
    classes = {}
    with (folder / 'zh.tsv').open() as f:
        for group, i, part, length, text, answer, _ in csv.reader(f, delimiter='\t'):
            if part not in ('long', '33plus-words'):
                continue
            key = ('zh', group, i, part, length, str(len(answer)), 'next')
            if key in classes:
                raise ValueError('duplicate case in '+str(folder))
            bucket = 'dominant' if predictable(text, ids, groups) else 'other'
            classes[key] = [bucket, occurrence(text, answer)]
            if seen is not None:
                classes[key].append('seen12' if suffix(text) in seen else 'unseen12')
    if reference=='unrelated':
        # control.replace swaps only 33+ multi-word trials. A one-item
        # source has no independent donor. Keep the *original* prompts for
        # classifying earlier mentions, and require every eligible trial.
        sizes = Counter(k[1] for k in classes if k[3]=='33plus-words')
        classes = {k:v for k,v in classes.items() if k[3]=='33plus-words' and sizes[k[1]]>1}
        if set(classes) != set(before):
            raise ValueError('unexpected control trials in '+str(folder))
    if not classes:
        raise ValueError('no eligible cases')
    units = conversation_ids(folder).get('zh')
    if (folder / 'interviews.tsv').exists():
        with (folder / 'interviews.tsv').open() as f:
            units = {(name,i):sid for name,i,sid in csv.reader(f,delimiter='\t')}

    def tag(rows):
        return {key[:3]+(key[3]+'-'+name,)+key[4:]: rows[key]
                for key, slices in classes.items() for name in slices if name}
    for r in paired(tag(before),tag(after),clusters=units):
        if r['task']=='next' and not r['slice'].endswith(('-multi','-single')):
            yield {'dataset': folder.name, **r, 'clusters': r.get('clusters','')}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('vocabulary',type=Path)
    parser.add_argument('counts',type=Path)
    parser.add_argument('output',type=Path)
    parser.add_argument('datasets',type=Path,nargs='+')
    parser.add_argument('--before',default='before')
    parser.add_argument('--after',default='after')
    parser.add_argument('--training',type=Path,help='also check exact 12-Han histories in this training folder')
    a = parser.parse_args()
    ids = {w:i for i,w in enumerate(a.vocabulary.read_text().splitlines(),2)}
    groups = dominant(a.counts)
    seen = observed(a.training,a.datasets) if a.training else None
    records = list(chain.from_iterable(analyze(d,ids,groups,a.before,a.after,seen) for d in a.datasets))
    with a.output.open('w',newline='') as out:
        writer=csv.DictWriter(out, delimiter='\t',fieldnames=list(records[0]),lineterminator='\n')
        writer.writeheader()
        writer.writerows(records)


if __name__=='__main__':
    main()
