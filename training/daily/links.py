"""Select a bounded backoff table. No sentences, names outside the dictionary, or counts in the asset."""
import argparse
import hashlib
import math
from pathlib import Path
import struct

import numpy as np


def build(counts, vocab, output):
    # Keep a small stratum at each order so short frequent suffixes and
    # colloquial single characters cannot exhaust the index.
    budgets = (6500, 21500, 31000, 22000, 9000, 35500, 36000)
    multi = np.asarray([False, False] + [len(x)>1 for x in vocab.read_text().splitlines()])
    if len(multi)!=16384:
        raise ValueError('misaligned dictionary')
    rows = np.loadtxt(counts, delimiter='\t', dtype=np.int64)
    labels, n, total = rows[:,1:].T
    group = rows[:,0] >> 46
    # Bit 14 marks a complete dictionary word whose unfinished suffix is
    # displayed. The suffix itself does not need an independent output ID.
    partial = labels>=len(multi)
    lexical = partial | multi[labels % len(multi)]
    freq = np.bincount(labels[group==1], weights=n[group==1], minlength=2*len(multi))
    freq = (freq + 30)/(freq.sum()+30*len(multi))
    p = (n-2.5)/(total+20.)
    # Select reliable and distinctive continuations by discounted confidence,
    # support and lift over the corpus unigram. Never inspect validation text.
    lift = np.minimum(120.,p/freq[labels])
    merit = p * np.power(n,.30) * np.power(lift,.32) * np.where(lexical,1.7,1.)
    kept = []
    for order, budget in enumerate(budgets,1):
        ix = np.flatnonzero((group==order) & (lift>1.25) & (p>.007))
        ix = ix[np.argsort(-merit[ix],kind='stable')]
        # Many common two-character words yield an almost deterministic
        # one-character suffix. Keep room for longer, useful continuations.
        take = np.concatenate([ix[~lexical[ix]][:int(.4*budget)],
                               ix[lexical[ix] & ~partial[ix]][:int(.5*budget)],
                               ix[partial[ix]][:int(.33*budget)]])
        ix = take[np.argsort(-merit[take],kind='stable')[:budget]]
        kept.extend(ix)
        print(order, len(ix), round(float(p[ix].mean()),3),round(float(lexical[ix].mean()),3),int(partial[ix].sum()))
    kept.sort()
    with output.open('wb') as f:
        f.write(struct.pack('>4s32sI', b'PLS1', hashlib.sha256(vocab.read_bytes()).digest(),len(kept)))
        for i in kept:
            level = max(1,min(255,round(math.sqrt(p[i])*255)))
            f.write(struct.pack('>QHB', rows[i,0], labels[i], level))
    print('retained',len(kept),'bytes',output.stat().st_size)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('counts',type=Path)
    p.add_argument('vocab',type=Path)
    p.add_argument('output',type=Path)
    args = p.parse_args()
    build(args.counts,args.vocab,args.output)
