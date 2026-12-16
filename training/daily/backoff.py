"""Estimate local continuations missing from the fixed Mandarin output matrix.

Only complete *public dictionary* entries can be labels. Character suffixes
must already occur in the regular filtered training streams at least 8 times.
An isolated count for a few dictionary forms needs special handling below.
No sentence or spelling is added to the neural training set.
"""
import argparse
from collections import Counter
import gzip
import json
from pathlib import Path
import re

import numpy as np

from builtin import EXCLUDED, LEXICON, ROOT, verify
from mandarin import PRIVATE, NOISE, SENTENCE, OTHER, fingerprint, mandarin_test
from pretrained import tags
from sources import source

# Keep prediction/exclusions.txt, personal history and the main corpus filters
# unchanged. Count a closed set of ordinary dictionary forms, never a value,
# name, ID, unbounded continuation, or user input. Require one marker, no
# numbers/letters/handles and no other excluded phrase anywhere in the turn.
PUBLIC = {'电话', '打电话', '接电话', '电子邮箱', '邮箱'}
MARKER = re.compile('电话|邮箱')
REJECT = re.compile(r'号码|姓名|联系我|座机|区号|[零〇一二三四五六七八九十幺两]{2}|(?:电话|邮箱)[号是为]'
                    r'|[+_@＠\-:：]|\d|[^一-鿿\s，。！；、？,.;!?…~～“”‘’（）()]')
STREAMS = ('daily.train', 'travel.train', 'general.train', 'train')


def dictionary(base):
    lexicon = ROOT/'data/lexicon.tsv'
    verify(lexicon, LEXICON)
    pos = tags()
    entries = {}
    for line in lexicon.read_text().splitlines():
        word, _, freq = line.split('\t')
        if (word in base or word in entries or not re.fullmatch('[一-鿿]{2,5}', word)
                or any(c not in base for c in word)):
            continue
        if (EXCLUDED.search(word) and word not in PUBLIC
                or pos.get(word) in ('nr', 'nrfg', 'nrt', 'ns', 'j', 'nz', 'm', 't')
                or word not in PUBLIC and not pos.get(word) and int(freq) < 66):
            continue
        entries[word] = len(entries)
    return entries


def groups(prefix, base, totals):
    group = 0
    for i, c in enumerate(reversed(prefix[-4:])):
        letter = base.get(c)
        if letter is None:
            break
        group |= letter << (14*i)
        if i and group in totals:
            yield group


def count_terms(work, base, entries, totals):
    counts = Counter()
    for name in STREAMS:
        with (work/(name+'.lines')).open() as inp:
            for line in inp:
                tokens = line.split()
                for j, word in enumerate(tokens):
                    if not j or word not in entries:
                        continue
                    prefix = ''.join(tokens[max(0, j-4):j])
                    for group in groups(prefix, base, totals):
                        counts[group, entries[word]] += 1
    return counts


def isolated(turn):
    text = turn.replace(' ', '')
    if (not 4 <= len(text) <= 96 or NOISE.search(text) or REJECT.search(text)
            or len(MARKER.findall(text)) != 1 or PRIVATE.search(MARKER.sub('', text))):
        return
    for fragment in SENTENCE.split(text):
        phrase = OTHER.sub('，', fragment).strip('，')
        m = MARKER.search(phrase)
        if m and m.start() >= 2 and len(phrase) <= 64 and phrase.count('，') <= 5:
            yield fingerprint(phrase), phrase[:m.start()], m.group(0)


def instances(cache, split):
    if split == 'general':
        for text in mandarin_test(cache):
            yield -1, text
        return
    with gzip.open(source(cache, split+'.gz'), 'rb') as stream:
        for i, line in enumerate(stream):
            flat = line.replace(b' ', b'')
            if b'\\u' in flat or '电话'.encode() in flat or '邮箱'.encode() in flat:
                for turn in json.loads(line):
                    yield i, turn


def public_counts(cache, base, entries, totals, counts, out):
    # Reserve LCCC splits before collecting counts. Filter *evaluation*
    # duplicates by the exact visible prefix across all sources, even when
    # the right context changes. Tatoeba never contributes to fitting.
    seen, previous, training = set(), set(), set()
    reserved = []
    for split in ('test', 'valid', 'train', 'general'):
        for index, turn in instances(cache, split):
            for h, left, target in isolated(turn):
                key = fingerprint(left)
                if split == 'train' and index < 1500000:
                    previous.add(key)
                if h in seen:
                    continue
                seen.add(h)
                if split != 'train':
                    reserved.append((split, key, left, target))
                    continue
                training.add(key)
                for cut in (0, 1, 2):
                    prefix = left[:len(left)-cut]
                    word = left[len(left)-cut:] + target
                    if word not in PUBLIC or word not in entries:
                        continue
                    for group in groups(prefix, base, totals):
                        counts[group, entries[word]] += 1
                        totals[group] += 1
    # Only write held-out replay cases to the private work folder. The
    # shipped table contains prefix/term IDs and a quantized weight only.
    used = training | previous
    for split in ('test', 'valid'):
        folder = out/('contacts-'+split)
        folder.mkdir(parents=True, exist_ok=True)
        with (folder/'zh.tsv').open('w') as f:
            for origin, key, prefix, word in reserved:
                if (origin == 'valid') != (split == 'valid') or key in used:
                    continue
                used.add(key)
                n = len(prefix.replace('，', ''))
                spelling = 'dianhua' if word == '电话' else 'youxiang'
                print('tatoeba' if origin == 'general' else 'lccc', len(used), 'long' if n >= 12 else 'short',
                      n, prefix, word, spelling, file=f, sep='\t')


def build(work, cache, frequencies, output, out):
    base = {s: i for i, s in enumerate((work/'pack/vocab.txt').read_text().splitlines(), 2)}
    entries = dictionary(base)
    words = list(entries)
    size, cnt, code = np.loadtxt(frequencies, dtype='u8', ndmin=2).T
    if (np.any(cnt < 8) or np.any((size < 2) | (size > 4)) or not np.all(code[1:] > code[:-1])):
        raise ValueError('invalid suffix table')
    totals = dict(zip(code.tolist(), cnt.tolist()))
    counts = count_terms(work, base, entries, totals)
    public_counts(cache, base, entries, totals, counts, out)
    rows = []
    for (group, token), c in counts.items():
        n = totals[group]
        if c >= 6 and (c-1.5)/(n+16) >= .005:
            rows.append((group, words[token], c, n))
    with output.open('w') as f:
        for group, word, c, n in sorted(rows):
            print(group, word, c, n, sep='\t', file=f)
    print('eligible dictionary links', len(rows), 'terms', len({x[1] for x in rows}))


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for key in ('work', 'cache', 'frequencies', 'output', 'cases'):
        p.add_argument(key, type=Path)
    a = p.parse_args()
    build(a.work, a.cache, a.frequencies, a.output, a.cases)
