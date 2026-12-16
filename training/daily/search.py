"""Re-estimate the existing WX01 pinyin search prior from *clean* training rows.

The previous index was fitted before space-normalized dialogue deduplication.
Use the same backoff formula, vocabulary and thresholds on every release. A
comma, unknown character or sentence marker interrupts both n-gram histories.
"""
import argparse
from pathlib import Path
import sys

import numpy as np

from builtin import ROOT, VOCAB, verify

sys.path.insert(0, str(ROOT/'training'))
from sentence_prior import alphabet, export


def count(work, vocab, request_weight):
    size = len(vocab)+1
    codes = {chr(ch):i for i,ch in enumerate(vocab,1)}
    words = (work/'pack/vocab.txt').read_text().splitlines()
    table = np.array([0,0]+[codes.get(w,0) for w in words],dtype='u2')
    if len(table)!=16384:
        raise ValueError('unmatched vocabulary')
    pairs = np.zeros(size*size,dtype='i8')
    chunks = []
    for group,weight in [('train',1), ('general.train',2),
                         ('daily.train',request_weight), ('travel.train',request_weight)]:
        ids = np.memmap(work/(group+'.words'),mode='r',dtype='<u2')
        if ids[0]!=0 or ids.max()>=len(table):
            raise ValueError('bad character training stream')
        for start in range(0,len(ids),8_000_000):
            # Overlap by two characters for the last pair/triple in a chunk.
            x = table[ids[start:start+8_000_002]].astype('i8')
            b = x[:-1]*size+x[1:]
            pairs += weight*np.bincount(b[:8_000_000],minlength=len(pairs))
            t = b[:-1]*size+x[2:]
            keep = (x[:-2]!=0) & (x[1:-1]!=0) & (x[2:]!=0)
            keys,count = np.unique(t[keep],return_counts=True)
            chunks.append((keys,count*weight))
        print(group, len(ids), weight, flush=True)
    k,c = (np.concatenate(items) for items in zip(*chunks))
    del chunks
    order = k.argsort()
    k,c = k[order],c[order]
    starts = np.r_[0,np.flatnonzero(k[1:]!=k[:-1])+1]
    k,c = k[starts],np.add.reduceat(c,starts)
    keep = c>=40
    if (pairs>=28).sum()>500000 or keep.sum()>800000:
        raise ValueError('WX01 row limit')
    return pairs.reshape(size,size), k[keep], c[keep]


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('work', type=Path)
    p.add_argument('out', type=Path)
    p.add_argument('--requests',type=int,default=6,choices=range(1,9))
    a = p.parse_args()
    path = ROOT/'data/lm/vocab.txt'
    verify(path,VOCAB)
    chars = alphabet(path)
    export(a.out,chars,*count(a.work,chars,a.requests))
