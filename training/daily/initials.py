"""A backed-off distribution for consecutive pinyin initials, learned without logging any keys.

0 denotes the left edge of the sentence. 1..26 encode a..z. The decoder only
consults these rows when the prefix cannot be an ordinary full syllable.
"""
import argparse
from pathlib import Path
import struct

import numpy as np
from pypinyin import lazy_pinyin

BASE = 27
ORDER = 4
VOWELS = [ord(c)-96 for c in 'aeiouv']


def initial(word):
    if len(word) == 1:
        phones = lazy_pinyin(word)
        if phones and 'a' <= phones[0][0] <= 'z':
            return ord(phones[0][0])-96
    return 0


def counts(work):
    lookup = np.array(list(map(initial, ['', '']+(work/'pack/vocab.txt').read_text().splitlines())),
                      dtype=np.int32)
    ct = np.zeros(BASE**(ORDER+1), dtype='u4')
    for name, weight in [('train',1), ('general.train',5), ('daily.train',32), ('travel.train',28)]:
        data = np.memmap(work/(name+'.words'), mode='r', dtype='<u2')
        for i in range(0, len(data), 1 << 22):
            start = max(i-ORDER, 0)
            codes = lookup[data[start:i+(1 << 22)]]
            index = codes.copy()
            active = codes > 0
            for j in range(1, ORDER+1):
                active[j:] &= codes[:-j] > 0
                index[j:] += (BASE**j)*active[j:]*codes[:-j]
            ct += np.bincount(index[i-start:], minlength=ct.size).astype('u4')*weight
    return ct.reshape(-1, BASE)[:, 1:]


def encode(ct, dest):
    parent = np.ones((1, 26))/26
    rows, probs = [], []
    for length in range(ORDER+1):
        freq = ct.reshape(-1, BASE**length, 26).sum(axis=0)
        n = freq.sum(axis=1, keepdims=True)
        back = np.tile(parent, (BASE if length else 1, 1))
        alpha = 3 + 1.8 * np.sqrt(n)
        post = (freq + back*alpha)/(n+alpha)
        # Spend bytes on histories that materially change the shorter model.
        gain = np.sum(post*np.log((post+1e-10)/(back+1e-10)), axis=1)*n[:,0]
        h = np.arange(len(freq))
        use = np.ones(len(freq), dtype=bool)
        for i in range(length):
            use &= ~np.isin(h//BASE**i % BASE, VOWELS)
        if length > 2:
            use &= gain > 100
            if use.sum() > 10000:
                order = np.argsort(-gain*use, kind='stable')
                use[order[10000:]] = False
        parent = np.where(use[:,None], post, back)
        rows.append(h[use] + BASE**length)
        probs.append(post[use])
    keys = np.concatenate(rows)
    likelihood = np.rint(np.sqrt(np.concatenate(probs))*255).astype('u1')
    with dest.open('wb') as out:
        out.write(struct.pack('>4sI', b'PLI1', len(keys)))
        out.write(keys.astype('>u4').tobytes())
        out.write(likelihood.tobytes())
    print(len(keys), 'initial contexts, bytes', dest.stat().st_size)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('work', type=Path)
    p.add_argument('output', type=Path)
    args = p.parse_args()
    encode(counts(args.work), args.output)
