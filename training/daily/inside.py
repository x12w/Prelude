"""Teach word-internal continuations and reserve a separate cursor-split evaluation.

The first fit predicts complete tokens. The second adds examples where the
cursor is inside a word, e.g. 生日|快乐. No vocabulary is consulted to select
evaluation positions. Both tasks count out-of-vocabulary targets as misses.
"""
import argparse
from functools import lru_cache
import itertools
from pathlib import Path
import random

import numpy as np


def labels(work):
    ids = {w:i for i,w in enumerate((work/'pack/vocab.txt').read_text().splitlines(),2)}

    @lru_cache(maxsize=100000)
    def suffixes(s):
        return (0,) + tuple(ids.get(s[i:],1) for i in range(1,len(s)))

    for f in sorted(work.glob('*.labels')):
        if f.stem.split('.')[-1] not in ('train','valid'):
            continue
        target = f.with_suffix('.tails')
        n = outside = 0
        with f.with_suffix('.lines').open() as src, target.open('wb') as out:
            while block := list(itertools.islice(src,20000)):
                data = []
                for line in block:
                    data.append(0)
                    for token in line.split():
                        data.extend(suffixes(token))
                values = np.asarray(data,dtype='<u2')
                n += np.count_nonzero(values)
                outside += np.count_nonzero(values==1)
                out.write(values.tobytes())
        if f.stat().st_size!=target.stat().st_size:
            raise ValueError('misaligned character positions')
        print(f.stem,n,outside,flush=True)


def cases(work, split, dest, limit, last=False):
    from pypinyin import lazy_pinyin

    part = 'closing' if last else 'inside'
    dest.mkdir(exist_ok=True,parents=True)
    (dest/'first').mkdir(exist_ok=True)
    with (dest/'zh.tsv').open('w',encoding='utf-8') as out, \
            (dest/'first/zh.tsv').open('w',encoding='utf-8') as keys:
        for f in sorted(work.glob('*'+split+'.lines')):
            if f.stem.split('.')[-1]!=split:
                continue
            name = f.stem.split('.')[0] if '.' in f.stem else 'lccc'
            rng = random.Random('887410/'+f.stem)
            pool = f.read_text().splitlines()
            rng.shuffle(pool)
            quota = {part:limit, part+'-long':limit}
            for i,line in enumerate(pool):
                if not any(quota.values()):
                    break
                left, options = '', []
                for token in line.split():
                    if len(token)>=(2 if last else 3):
                        # Midpoint leaves two or more characters. Report the
                        # one-character remainder separately, even for OOVs.
                        cut = len(token)-1 if last else len(token)//2
                        prefix = left+token[:cut]
                        options.append((len(prefix.replace('，','')),prefix,token[cut:],token))
                    left += token
                for group, minimum in [(part,1),(part+'-long',12)]:
                    group_options = [o for o in options if o[0]>=minimum]
                    if group_options and quota[group]:
                        n, prefix, target, token = rng.choice(group_options)
                        print(name,i,group,n,prefix,target,'',sep='\t',file=out)
                        # Derive the *label* from the full word ("银行" ends
                        # in hang). Only the left prefix goes to the decoder.
                        syllables = lazy_pinyin(token)
                        reading = ''.join(syllables[-len(target):]) if len(syllables)==len(token) else ''
                        if reading.isascii() and reading.isalpha():
                            print(name,i,group,n,prefix,target,reading,sep='\t',file=keys)
                        quota[group] -= 1
            print(name,{k:limit-v for k,v in quota.items()},flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('work',type=Path)
    p.add_argument('--split',choices=['valid','test'])
    p.add_argument('--dest',type=Path)
    p.add_argument('--last',action='store_true',help='evaluate the last character of a word')
    p.add_argument('--limit',type=int,default=6000)
    args = p.parse_args()
    if args.split:
        if args.dest is None:
            p.error('evaluation requires --dest')
        cases(args.work,args.split,args.dest,args.limit,args.last)
    else:
        if args.last:
            p.error('--last requires an evaluation split')
        labels(args.work)
