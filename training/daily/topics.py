"""Train discounted lexical associations and grammar at the cursor on training IDs."""
import argparse
import hashlib
from pathlib import Path
import struct

import numpy as np

from pretrained import tags

SIZE = 16384


def importance(words, frequency):
    pos = tags()

    def weight(word):
        tag = pos.get(word)
        if tag in ('n','nz','vn','ng','s','ns','nt','nl'):
            return 1.
        if tag in ('v','vi','a','l','i','vd','vg','z','b'):
            return .76
        if tag in ('nr','nrt','nrfg'):
            return .35
        return .4

    return np.array(list(map(weight, words))) * np.clip(1.-.23*np.log((frequency+1)/14000), .18, 1)


def write_pairs(file, src, dst, score, limit):
    if not 0 < len(src) <= limit or not np.isfinite(score).all():
        raise ValueError('invalid topic size or score')
    order = np.lexsort((dst, src))
    src, dst = src[order], dst[order]
    counts = np.bincount(src, minlength=SIZE)
    if (counts.max() > 1024 or counts[:2].any() or dst.min() < 2 or dst.max() >= SIZE
            or np.any((np.diff(src) == 0) & (np.diff(dst) == 0))):
        raise ValueError('duplicate or invalid topic entries')
    file.write(struct.pack('>I', len(src)))
    file.write(counts.astype('>u2').tobytes())
    file.write(dst.astype('>u2').tobytes())
    file.write(np.rint(np.clip(score[order]*32, 1, 255)).astype('u1').tobytes())
    print(len(src), 'sources', np.count_nonzero(counts), 'max', int(counts.max()))


def build(counts, vocab, base, embedding, output):
    labels = ['', ''] + vocab.read_text().splitlines()
    data = base.read_bytes()
    if (len(labels) != SIZE or data[:4] != b'PLS1'
            or hashlib.sha256(vocab.read_bytes()).digest() != data[4:36]):
        raise ValueError('unmatched link table')
    widths = np.array(list(map(len, labels)))
    with counts.open('rb') as src:
        n = np.fromfile(src, dtype='<u4', count=1).item()
        freq = np.fromfile(src, dtype='<u4', count=SIZE).astype('f8')
        source, target, shared, adjacent = np.fromfile(src, dtype='<u4').reshape(-1, 4).T
    with np.load(embedding, allow_pickle=False) as model:
        enc = model['vectors']
        if list(model['terms']) != labels or enc.shape != (SIZE, 512) or not np.isfinite(enc).all():
            raise ValueError('unmatched lexical vectors')
    enc -= enc[2:].mean(0)
    enc /= np.linalg.norm(enc, axis=1)[:, None]
    # Both words must occur together in training. Similarity can reweight
    # observed pairs, but cannot introduce terms outside the fixed dictionary.
    wt = importance(labels, freq)
    eligible = (widths[source]>=2) & (shared>=10) & (wt[source]>.3) & (wt[target]>.20)
    idx = np.flatnonzero(eligible)
    sim = np.zeros(len(source), dtype='f4')
    for t in range(0, len(idx), 16384):
        pick = idx[t:t+16384]
        sim[pick] = (enc[source[pick]] * enc[target[pick]]).sum(axis=1)
    pmi = np.log((shared+1.)*n/(freq[source]+20)/(freq[target]+20)) * (shared/(shared+15.))
    relevance = (.75*pmi + 4.1*np.maximum(0, sim-.2)) * np.sqrt(wt[source]*wt[target])
    keep = np.flatnonzero(eligible & (relevance>=1.4))
    keep = keep[np.argsort(-relevance[keep], kind='stable')[:120000]]
    # A topic can also be mentioned twice. Only allow repeatable content words.
    repeat = np.flatnonzero((widths>1) & (wt>.8))
    total = np.bincount(source, weights=adjacent, minlength=SIZE)
    lift = np.log((adjacent+1.)*n/(total[source]+100)/(freq[target]+20))
    local = lift * (adjacent/(adjacent+12.))
    grammar = np.flatnonzero((widths[source]==1) & (adjacent>=10) & (local>.55))
    weight = local[grammar] * np.power(adjacent[grammar]+.1, .15)
    grammar = grammar[np.argsort(-weight, kind='stable')[:96000]]
    with output.open('wb') as f:
        f.write(b'PLS2'+data[4:])
        write_pairs(f, np.r_[source[keep], repeat], np.r_[target[keep], repeat],
                    np.r_[relevance[keep], 3.8*wt[repeat]], 128000)
        write_pairs(f, source[grammar], target[grammar], local[grammar], 96000)
    print('bytes', output.stat().st_size)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('counts','vocab','base','embedding','output'):
        parser.add_argument(name, type=Path)
    a = parser.parse_args()
    build(a.counts, a.vocab, a.base, a.embedding, a.output)
