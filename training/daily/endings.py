"""Fit the supplemental component of the Mandarin dictionary.

Only frequent full terms in a public dictionary are eligible. No phrase is
mined from raw characters. Export only ID sequences of dictionary entries,
with independent evidence for a prefix from the training streams.
"""
import argparse
from collections import Counter
import hashlib
from pathlib import Path
import re
import struct

import numpy as np

from builtin import EXCLUDED, LEXICON, ROOT, verify
from pretrained import tags

ROW = [('h','>u8'), ('id','>u2'), ('s','u1')]


def prepare(work, output):
    lexicon = ROOT/'data/lexicon.tsv'
    verify(lexicon,LEXICON)
    known = {s.split()[0] for s in lexicon.read_text().splitlines() if len(s.split())>=3}
    pos = tags()
    vocab = {w:i for i,w in enumerate((work/'pack/vocab.txt').read_text().splitlines(),2)}
    count = Counter()
    for group in ('train','general.train','daily.train','travel.train'):
        with (work/(group+'.lines')).open() as f:
            for line in f:
                count.update(line.split())
    total = 0
    with output.open('w') as f:
        for word,n in sorted(count.items(),key=lambda x:(-x[1],x[0])):
            if n<5:
                break
            if (word in vocab or not re.fullmatch('[一-鿿]{3,6}',word)
                    or word not in known and word not in pos or pos.get(word) in ('nr','nrfg','nrt')
                    or EXCLUDED.search(word) or not all(x in vocab for x in word)):
                continue
            total += 1
            print(total,len(word),*(vocab[x] for x in word),file=f)
            if total==32767:
                break
    print('public terms',total)


def continuations(vocab, terms, direct, threshold):
    from backoff import dictionary
    base = {w:i for i,w in enumerate(vocab.read_text().splitlines(),2)}
    allowed = dictionary(base)
    letters = {i for w,i in base.items() if len(w)==1}
    lookup = {tuple(t):i for i,t in enumerate(terms)}
    rows = []
    if not .005<=threshold<1:
        raise ValueError('invalid backoff settings')
    with direct.open() as f:
        for line in f:
            k,w,c,n = line.split()
            k,c,n = map(int,(k,c,n))
            x = k
            if not 1<<14<=x<1<<56 or w not in allowed or not 6<=c<=n:
                raise ValueError('invalid dictionary continuation')
            while x:
                if x & 16383 not in letters:
                    raise ValueError('invalid prefix')
                x >>= 14
            q = (c-1.5)/(n+16)
            if q<threshold:
                continue
            ids = tuple(base[ch] for ch in w)
            if ids not in lookup:
                lookup[ids] = len(terms)
                terms.append(ids)
            if len(terms)>32768:
                raise ValueError('dictionary too large')
            level = round(255*q**.5)
            rows.append(((1<<56)|k,32768+lookup[ids],max(1,level)))
    return np.asarray(rows,dtype=ROW)


def combine(vocab, base, reuse, words, counts, path, threshold, weight,
            direct=None, minimum=.035, following=None):
    data, repeat = base.read_bytes(), reuse.read_bytes()
    signature = hashlib.sha256(vocab.read_bytes()).digest()
    if (data[:36]!=b'PLS2'+signature or repeat[:36]!=b'PLR1'+signature
            or len(repeat)!=36+16384+4*(16384+2048+31*24+24+24+1)):
        raise ValueError('mismatched model, repeat scorer or vocabulary')
    with words.open() as f:
        terms = [[]]
        for line in f:
            i,n,*ids = map(int,line.split())
            if i!=len(terms) or len(ids)!=n or not 3<=n<=6 or not all(2<=c<16384 for c in ids):
                raise ValueError('malformed term')
            terms.append(ids)
    groups,terms_id,c,n = np.loadtxt(counts,dtype='i8',ndmin=2).T
    if n.min()<=0 or (c>n).any() or terms_id.min()<=0 or terms_id.max()>=len(terms):
        raise ValueError('invalid frequencies')
    q = (c-1.5)/(n+20.)
    candidates = np.flatnonzero((c>=6) & (q>=threshold))
    order = np.argsort(-(q[candidates]*np.sqrt(c[candidates])),kind='stable')
    keep = candidates[order[:31000]]
    total, = struct.unpack('>I',data[36:40])
    prior = np.frombuffer(data,offset=40,count=total,dtype=ROW)
    fill = np.zeros(len(keep),dtype=ROW)
    fill['h'] = groups[keep]
    ids,lookup = np.unique(terms_id[keep],return_inverse=True)
    fill['id'] = 32768+lookup
    fill['s'] = np.clip(np.rint(255*np.sqrt(q[keep]*weight)),1,255)
    extra = [terms[i] for i in ids]
    parts = [prior,fill]
    if direct is not None:
        parts.append(continuations(vocab,extra,direct,minimum))
    both = np.sort(np.concatenate(parts),order=('h','id'))
    if (len(both)>210000 or len(extra)>32768 or not np.isfinite(weight) or weight<=0
            or np.any(both['h'][128:]==both['h'][:-128])
            or np.any((np.diff(both['h'])==0) & (np.diff(both['id'])==0))):
        raise ValueError('invalid link table')
    magic = b'PLS4' if direct is None else b'PLS5'
    table = b''
    if following is not None:
        import onsets
        if direct is None:
            raise ValueError('PLS6 requires dictionary continuations')
        table = onsets.build(following, vocab)
        magic = b'PLS6'
    with path.open('wb') as f:
        f.write(magic+signature+struct.pack('>I',len(both)))
        f.write(both.astype(ROW).tobytes())
        f.write(data[40+11*total:])
        f.write(repeat)
        f.write(struct.pack('>I',len(extra)))
        for t in extra:
            f.write(struct.pack('>B'+'H'*len(t),len(t),*t))
        f.write(table)
    print('extra terms',len(extra),'total links',len(both),'bytes',path.stat().st_size)


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    commands = p.add_subparsers(dest='command',required=True)
    make = commands.add_parser('prepare')
    make.add_argument('work',type=Path)
    make.add_argument('words',type=Path)
    pack = commands.add_parser('pack')
    for key in ('vocab','base','reuse','words','counts','output'):
        pack.add_argument(key,type=Path)
    pack.add_argument('--threshold',type=float,default=.06)
    pack.add_argument('--weight',type=float,default=.75)
    pack.add_argument('--direct',type=Path)
    pack.add_argument('--following',type=Path)
    pack.add_argument('--minimum',type=float,default=.035)
    a = p.parse_args()
    if a.command=='prepare':
        prepare(a.work,a.words)
    else:
        combine(a.vocab,a.base,a.reuse,a.words,a.counts,a.output,a.threshold,a.weight,
                a.direct,a.minimum,a.following)
