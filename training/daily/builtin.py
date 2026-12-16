"""Encode the two built-in next-word models. Only training partitions define the vocabulary."""
import argparse
from contextlib import nullcontext
from collections import Counter
from functools import lru_cache
import itertools
from pathlib import Path
import re
import struct

import numpy as np

from sources import ROOT, verify

LEXICON = 'bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c'
ENGLISH = '82d314e7b1d23c6705e654e037a5b9a9f40944af388e482751c2c0fe63aa15e3'
VOCAB = 'e8bc2e04a66617224e91fc0e2a2880addbe5855b9dc4c877bc6dfef8ef83150a'
EXCLUDED = re.compile((ROOT / 'prediction/exclusions.txt').read_text().strip()
                      + r'|傻逼|傻比|卧槽|妈的|他妈|去死|操你|尼玛|滚蛋|艹|屌|鸡巴|婊子|支付宝|法轮')
BAD_EN = re.compile(r"^(?:passwords?|fuck.*|shit.*|bitches?|cunts?|nigg.*|dicks?|assholes?|bastard.*|fag.*|porn.*|kill|suicide|rapes?|slut.*|xxx)$")


def vocabulary(work, zh):
    words = Counter()
    groups = {'train': 1, 'general.train': 10, 'daily.train': 36, 'travel.train': 15} if zh else (
        {'train': 1, 'general.train': 3, 'daily.train': 18})
    for name, weight in groups.items():
        group = Counter()
        with (work/(name+'.lines')).open() as f:
            for line in f:
                group.update(line.split())
        for word, n in group.items():
            if n >= (16 if name == 'train' else 3):
                words[word] += n * weight
        print('tokens', name, sum(group.values()), flush=True)
    if zh:
        lexicon, alphabet = ROOT/'data/lexicon.tsv', ROOT/'data/lm/vocab.txt'
        verify(lexicon, LEXICON)
        verify(alphabet, VOCAB)
        allowed = {s.split('\t')[0] for s in lexicon.read_text().splitlines()}
        allowed = {w for w in allowed if re.fullmatch(r'[一-鿿]{1,5}', w) and not EXCLUDED.search(w)}
        for ch in alphabet.read_text().splitlines()[3:]:
            if ch in allowed:
                words[ch] += 500
        size = 16384
    else:
        lexicon = ROOT/'data/en_words.tsv'
        verify(lexicon, ENGLISH)
        allowed = {s.split('\t')[0] for s in lexicon.read_text().splitlines()}
        allowed = {w for w in allowed if re.fullmatch("[a-z]+(?:'[a-z]+)?", w) and not BAD_EN.fullmatch(w)}
        size = 12288
    items = sorted((w for w in words if w in allowed), key=lambda w: (-words[w], w))[:size - 2]
    if len(items) != size - 2:
        raise ValueError('insufficient training vocabulary')
    print('word labels', len(items), 'multi', sum(len(w)>1 for w in items), 'minimum weight', words[items[-1]])
    (work/'pack/vocab.txt').write_text(''.join(w + '\n' for w in items))
    return {word: i for i, word in enumerate(items, 2)}


def encode(work):
    zh = work.name == 'zh'
    (work / 'pack').mkdir(exist_ok=True)
    ids = vocabulary(work, zh)

    @lru_cache(maxsize=150000)
    def token(s):
        # At the start of a word the target is its *entire* word ID.
        # Other positions carry input characters but do not contribute a word loss.
        if s == '，':
            return (1,), (0,)
        return tuple(ids.get(c, 1) for c in s), (ids.get(s, 1),) + (0,)*(len(s)-1)

    # Never open the test files to prepare a fit.
    for path in sorted(work.glob('*.lines')):
        name = path.stem
        if name.split('.')[-1] not in {'train', 'valid'}:
            continue
        total = 0
        with path.open() as stream, (work/(name+'.words')).open('wb') as x, (
                work/(name+'.labels')).open('wb') if zh else nullcontext() as y:
            while block := list(itertools.islice(stream, 20000)):
                values, labels = [], []
                total += len(block)
                for line in block:
                    values.append(0)
                    if zh:
                        labels.append(0)
                        for s in line.split():
                            a, b = token(s)
                            values.extend(a)
                            labels.extend(b)
                    else:
                        values.extend(ids.get(w, 1) for w in line.split())
                x.write(np.asarray(values, dtype='<u2').tobytes())
                if zh:
                    y.write(np.asarray(labels, dtype='<u2').tobytes())
        print(name, total, flush=True)


def pack(work, output):
    """Keep a single ordered list of public dictionary words inseparable from its weights."""
    words = (work / 'pack/vocab.txt').read_bytes()
    net = (work / 'pack/words.bin').read_bytes()
    size, = struct.unpack('>I', net[4:8])
    if (len(words.splitlines()) != size-2 or net[:4] not in (b'PLG1',b'PLQ1',b'PLQ2',b'PLQ3')
            or net[:4] in (b'PLQ2',b'PLQ3') and work.name!='zh'
            or size != {'zh':16384,'en':12288}.get(work.name)):
        raise ValueError('incompatible model')
    output.write_bytes(struct.pack('>4s2sI', b'PLW1', work.name.encode(), len(words)) + words + net)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('work', type=Path)
    p.add_argument('--pack', type=Path, help='export an already fitted network instead')
    a = p.parse_args()
    if a.pack:
        pack(a.work, a.pack)
    else:
        encode(a.work)
