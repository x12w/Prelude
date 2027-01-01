#!/usr/bin/env python3
"""Add compact field associations to a PXT1 vocabulary, training on CPU.

Each training observation is a documented phrase that splits into two
dictionary readings. Replace one part by other words with the *same* keypad
spelling or a word from another example. Two directional softmaxes learn
which characters go together. Only the four public training partitions are
used to count everyday expressions. No user history or replays are read.

Export int8 vectors and three two-bit counts for initial ranking. These
features can change a ranking but cannot create words or supply readings.
"""
import argparse
from array import array
from collections import Counter, defaultdict
import hashlib
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import zlib

import numpy as np

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))
from training.words.common import exact, subjects, titles

KEYS = str.maketrans(
    'abcdefghijklmnopqrstuvwxyz', (ROOT / 'prediction/t9.txt').read_text('ascii').strip()
)
KNOWN, SUPPORTED, NOMINAL, TOPIC = 16, 32, 64, 128
DIM = 12
SCALE = 24


def chat_evidence(inputs):
    """Read the four pinned training partitions, including only aggregate counts."""
    lexicon = ROOT / 'data/lexicon.tsv'
    streams = ROOT / 'data/daily/out'
    names = ['zh/train.lines', 'zh/general.train.lines', 'zh/daily.train.lines', 'zh/travel.train.lines']
    for manifest, files in (
        ('android/models/prediction.sha256', [(lexicon, 'lexicon.tsv')]),
        ('docs/daily-prediction/streams.sha256', [(streams / name, name) for name in names]),
    ):
        hashes = (ROOT / manifest).read_text(encoding='utf-8').splitlines()
        for path, name in files:
            with path.open('rb') as fp:
                checksum = hashlib.file_digest(fp, 'sha256').hexdigest()
            if f'{checksum}  {name}' not in hashes:
                raise ValueError(f'unexpected training input {name}')
    with tempfile.TemporaryDirectory() as tmp:
        counter = Path(tmp) / 'initial_counts'
        subprocess.run(['rustc', '--edition=2021', '-O', Path(__file__).with_name('initial_counts.rs'),
                        '-o', counter], check=True)
        return subprocess.run([counter, lexicon, *(streams / name for name in names)],
                              input=inputs, stdout=subprocess.PIPE, check=True).stdout


def entries(blob):
    """Read the validated vocabulary in bucket order, breaking ties as on device."""
    magic, length, checksum, ns, npairs = struct.unpack_from('>4sIIHH', blob)
    if magic != b'PXT1' or length != len(blob) - 12 or checksum != zlib.crc32(blob[12:]):
        raise ValueError('expected a PXT1 training vocabulary')
    if npairs > (1 << 14):
        raise ValueError('PXT2 requires 14-bit reading IDs')
    syllables = []
    pos = 16
    for _ in range(ns):
        n = blob[pos]
        syllables.append(blob[pos+1:pos+1+n].decode('ascii'))
        pos += 1 + n
    end = pos + 4 * npairs
    letters = [(chr(c), syllables[p]) for c, p in struct.iter_unpack('>HH', blob[pos:end])]
    pos = end + 4 * 65537
    if pos + struct.unpack_from('>I', blob, pos-4)[0] != len(blob):
        raise ValueError('inconsistent record pool')
    readers = [struct.Struct('>' + 'H' * n) for n in range(9)]
    while pos < len(blob):
        flags, weight = blob[pos:pos+2]
        n = flags & 15
        if not 2 <= n <= 8:
            raise ValueError('bad syllable count')
        ids = readers[n].unpack_from(blob, pos + 2)
        name = ''.join(letters[i][0] for i in ids)
        reading = ' '.join(letters[i][1] for i in ids)
        yield pos, name, reading, weight, flags & 240
        pos += 2 + 2*n


def dictionary(blob):
    words = {}
    for _, name, reading, weight, flags in entries(blob):
        if name not in words or words[name][2] < weight:
            digits = reading.replace(' ', '').translate(KEYS)
            words[name] = digits, flags, weight
    return words


def augment(args, blob, chars, words, topics):
    # Train on the original readings only. The additional, lower-weight
    # terms should not influence the vectors for more common words.
    rows = {(name, reading): (weight, flags)
            for _, name, reading, weight, flags in entries(blob)}
    count = len(rows)
    # Compare regional spellings against the unmodified vocabulary.
    extra = dict(titles.supplement(args, titles.titles(args, chars), words, topics, rows, chars))
    rows.update(extra)
    print(len(rows) - count, 'cross-checked terms', flush=True)
    return exact.pack(rows, quantized=True)


def annotate(blob, base, topics):
    # Title entries already require independent evidence. Count source
    # agreement only on the original readings to avoid rewarding it twice.
    annotated = bytearray(blob)
    inputs = bytearray()
    offsets = array('I')
    for pos, name, reading, _, _ in entries(blob):
        if name in base:
            annotated[pos+2] |= min(3, topics.get(name, 0).bit_count()) << 6
        if 3 <= len(name) <= 6:
            offsets.append(pos)
            initials = ''.join(syllable[0] for syllable in reading.split())
            inputs.extend(f'{name}\t{initials}\n'.encode('utf-8'))
    for pos, evidence in zip(offsets, chat_evidence(inputs), strict=True):
        annotated[pos+4] |= (evidence & 3) << 6
        annotated[pos+6] |= (evidence >> 2) << 6
    return annotated


def observations(counts, words):
    terms = {w for w, (_, flags, n) in words.items() if flags & NOMINAL or n >= 32 and flags & SUPPORTED}
    # Converted translations can provide training pairs. The separate
    # vocabulary expansion below also requires independent title evidence.
    terms.update(w for w in counts if len(w) >= 4)
    for w in sorted(terms):
        cuts = []
        for k in range(2, len(w) - 1):
            a, b = w[:k], w[k:]
            if a not in words or b not in words:
                continue
            first, second = words[a][2], words[b][2]
            if min(first, second) >= 12:
                cuts.append((min(first, 56) + min(second, 56) - 4 * abs(2*k - len(w)), k))
        if cuts:
            k = max(cuts)[1]
            yield w[:k], w[k:]


def examples(counts, words):
    homophones = defaultdict(list)
    usage = Counter()
    for w, (digits, flags, weight) in words.items():
        if weight >= 12:
            homophones[digits].append((weight, flags, w))
            usage.update(w)
    for forms in homophones.values():
        forms.sort(reverse=True)
    labels = [''] + sorted(ch for ch, count in usage.items() if count >= 4)
    ids = {ch: i for i, ch in enumerate(labels)}
    indices = {'': 0}
    spell = [[0] * 7]
    properties = [[0] * 5]

    def index(w):
        if w not in indices:
            _, flags, weight = words[w]
            indices[w] = len(spell)
            spell.append([ids.get(c, 0) for c in w] + [0]*(7-len(w)))
            properties.append([min(weight, 84) / 43] +
                              [float(bool(flags & bit)) for bit in (KNOWN, SUPPORTED, NOMINAL, TOPIC)])
        return indices[w]

    def rivals(w, partner, left):
        out = []
        for _, _, other in homophones[words[w][0]][:35]:
            if w == other or len(other) > 7:
                continue
            if (other + partner if left else partner + other) not in words:
                out.append(index(other))
                if len(out) == 8:
                    break
        return out + [0]*(8-len(out))

    rows = [[index(a), index(b)] + rivals(a, b, True) + rivals(b, a, False)
            for a, b in observations(counts, words)]
    return labels, np.array(spell, np.int32), np.array(properties, np.float32), np.array(rows, np.int32)


def train(count, spell, properties, rows):
    import torch
    from torch import nn

    torch.set_num_threads(1)
    torch.manual_seed(203930)
    chars, props, training = map(torch.from_numpy, (spell, properties, rows))
    vectors = nn.Embedding(count, DIM + 2, padding_idx=0, device='cpu')
    nn.init.normal_(vectors.weight, 0., .21)
    with torch.no_grad():
        vectors.weight[0].zero_()
    # Factor out word frequency and source quality. The runtime already
    # adds these priors, so the nuisance coefficients are discarded.
    prior = nn.Parameter(torch.zeros(5))
    optimizer = torch.optim.AdamW([vectors.weight, prior], lr=.034, weight_decay=.015)
    ensemble = []
    for epoch in range(1, 6):
        for batch in torch.randperm(len(training)).split(2048):
            group = training[batch]
            a, b = group[:, :1], group[:, 1:2]
            left = torch.cat((a, group[:, 2:10], a.roll(37, 0), a.roll(3, 0)), 1)
            right = torch.cat((b, group[:, 10:18], b.roll(17, 0), b.roll(5, 0)), 1)
            terms = torch.cat((left, right))
            tokens = chars[terms]
            length = (tokens != 0).sum(-1).clamp(min=2).float()
            x, y = (vectors(tokens).sum(-2) * torch.rsqrt(length[:, :, None])).chunk(2)
            first = (x[:, :, :DIM] * y[:, :1, :DIM]).sum(-1) + x[:, :, DIM]
            last = (y[:, :, :DIM] * x[:, :1, :DIM]).sum(-1) + y[:, :, DIM+1]
            logits = torch.cat((first, last)) + (props[terms] * prior).sum(-1)
            loss = -torch.log_softmax(logits.masked_fill(terms == 0, -30), -1)[:, 0].mean()
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            optimizer.step()
        if epoch in (2, 3, 5):
            ensemble.append(vectors.weight.detach().numpy().copy())
    return np.rint(sum(ensemble) / len(ensemble) * SCALE).clip(-127, 127).astype('i1')


def attach(blob, labels, values):
    if len(labels) != len(values) or not 2 <= len(labels) <= 0x5201 or labels[0]:
        raise ValueError('inconsistent vocabulary')
    data = bytearray(blob[12:16])
    data.extend(struct.pack('>H', len(labels) - 1))
    for i, ch in enumerate(labels[1:], 1):
        if not '一' <= ch <= '鿿' or ch <= labels[i-1] or len(values[i]) != DIM+2:
            raise ValueError('inconsistent character vectors')
        data.extend(struct.pack('>H14b', ord(ch), *values[i]))
    data.extend(blob[16:])
    if len(data) + 12 > 12 << 20:
        raise ValueError('PXT2 vocabulary too large')
    return struct.pack('>4sII', b'PXT2', len(data), zlib.crc32(data)) + data


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--cache', type=Path, required=True)
    cli.add_argument('--fetch', action='store_true')
    cli.add_argument('--source', type=Path, required=True)
    cli.add_argument('--out', type=Path, required=True)
    args = cli.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    source = args.source.read_bytes()
    chars = subjects.simplified_chars()
    topics = titles.glossaries(args, chars)
    words = dictionary(source)
    labels, spell, props, rows = examples(topics, words)
    print(len(rows), 'pairs', len(labels) - 1, 'characters', flush=True)
    vectors = train(len(labels), spell, props, rows)
    del spell, props, rows
    expanded = augment(args, source, chars, words, topics)
    data = attach(annotate(expanded, words, topics), labels, vectors)
    args.out.write_bytes(data)
    print(len(data), hashlib.sha256(data).hexdigest())


if __name__ == '__main__':
    main()
