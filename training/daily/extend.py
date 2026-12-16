"""Build the additional daily-language streams without changing earlier benchmark splits."""
import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import shutil
import sys
import unicodedata

from sources import ROOT, external, massive

sys.path.insert(0, str(ROOT / "training/languages"))
from prepare import EXCLUDE, LANGS, streams, tokenizer, write
from reading import keystrokes

# Small, bounded weights: localized requests must not crowd out other conversations.
WEIGHT = dict(ja=1, ko=38, es=2, fr=3, de=3, pt=2, ru=5)
NOTICE = """
Additional data: MASSIVE 1.1, Jack G. M. FitzGerald et al., Amazon, 2022–23.
https://www.amazon.science/code-and-datasets/massive
Localized from SLURP by Bastianelli et al. (2020), https://aclanthology.org/2020.emnlp-main.588/
CC BY 4.0: https://creativecommons.org/licenses/by/4.0/
Filtered, normalized and deduplicated. Only derived statistics and model parameters.
"""


def fingerprint(seq):
    return hashlib.blake2s(' '.join(seq).lower().encode(), digest_size=12).digest()


def terms(line):
    return [tuple(w.split(':')) for w in line.split()]


def process(cache, base, work, code):
    pack = work / 'pack'
    pack.mkdir(exist_ok=True, parents=True)
    tokenize = tokenizer(code)
    seen = set()
    source = json.loads((base / 'stats.json').read_text())
    counts = Counter()
    displays = {}
    for line in (base / 'pack/words.tsv').read_text().splitlines():
        word, reading, count = line.split('\t')
        term = word.lower(), reading
        counts[term] = int(count)
        displays[term] = word

    splits = ['train', 'valid', 'test']
    if code == 'ko':
        splits.extend(['chat.valid', 'chat.test', 'questions.valid', 'questions.test'])
    sizes = {}
    for name in splits:
        # Keep the old train/dev/test partitions byte-for-byte. Every new example must
        # be disjoint from *all* of them (questions.* are tagged subsets of valid/test).
        path = base / (name + '.lines')
        shutil.copyfile(path, work / path.name)
        with path.open() as stream:
            n = 0
            for line in stream:
                n += 1
                if name.startswith('questions.'):
                    continue
                row = terms(line)
                seen.add(fingerprint(w for w, _ in row))
                if name == 'train' and code != 'ko':
                    for key in row:
                        if key not in displays:
                            counts[key] += 1
            sizes[name] = n
    if sizes['train'] != (sum(source['groups'][k] for k in source['weights'])
                          if code == 'ko' else source['split']['train']):
        raise ValueError("incomplete base split")
    extra = defaultdict(list)
    for split, utterance in massive(cache, code):
        extra['daily.' + split].append(utterance)
    for name, utterance in external(cache, code):
        extra[name + '.test'].append(utterance)
    w = WEIGHT[code]
    for name in ['daily.train', 'daily.valid', 'daily.test', *sorted(k for k in extra if not k.startswith('daily.'))]:
        rows = []
        for raw in extra[name]:
            text = unicodedata.normalize('NFC', raw)
            if not 2 <= len(text) <= 155 or EXCLUDE.search(text):
                continue
            row = list(tokenize(text))
            if not 2 <= len(row) <= 28 or any(not keystrokes(code, r) for _, r in row):
                continue
            digest = fingerprint(s for s, _ in row)
            if digest in seen:
                continue
            seen.add(digest)
            if name == 'daily.train':
                for s, r in row:
                    key = s.lower(), r
                    counts[key] += w
                    displays.setdefault(key, s if code == 'de' else s.lower())
            rows.append(' '.join(s.lower() + ':' + r for s, r in row) + '\n')
        sizes[name] = len(rows)
        (work / (name + '.lines')).write_text(''.join(rows))
        splits.append(name)
    # The network samples the two sources separately. Build one ordinary pairs table,
    # preserving the original weights (in particular, the Korean v2 strata).
    ordered = sorted(counts, key=lambda k: (-counts[k], k))[:60000]
    ids = {term: i for i, term in enumerate(ordered, 2)}
    write(pack / 'words.tsv', ((displays.get(k, k[0]), k[1], counts[k]) for k in ordered))
    if code == 'ko':
        weights = bytearray()
        for group in ('core', 'daily', 'other', 'reply', 'casual'):
            weights.extend(bytes([source['weights'][group]]) * source['groups'][group])
    else:
        weights = bytearray([1]) * sizes['train']
    # Do not repeat the rows on disk. Training samples the strata in memory.
    pairs = streams(work, code, splits, ids, weights.__getitem__, daily_weight=w, repeat=False)
    shutil.copyfile(base / 'pack/emoji.tsv', pack / 'emoji.tsv')
    (pack / 'NOTICE.txt').write_text((base / 'pack/NOTICE.txt').read_text() + NOTICE)
    stats = dict(language=code, split=sizes, vocabulary=len(ids), pairs=len(pairs),
                 daily_frequency_weight=w, base=source)
    (work / 'stats.json').write_text(json.dumps(stats, sort_keys=True) + '\n')
    print(code, sizes, 'vocab', len(ids), 'pairs', len(pairs), flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache', type=Path)
    p.add_argument('base', type=Path, help='directory containing the original train/valid/test.lines')
    p.add_argument('output', type=Path)
    p.add_argument('code', choices=LANGS)
    a = p.parse_args()
    process(a.cache, a.base, a.output / a.code, a.code)
