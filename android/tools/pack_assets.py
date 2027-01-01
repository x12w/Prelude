#!/usr/bin/env python3
"""Pack the bundled assets after checking their release hashes.

This is a distribution codec only. The engine still consumes the exact same
byte streams as desktop and the standalone training and evaluation programs.
See BundledData.java for the inverse.
"""
from array import array
from collections import Counter, defaultdict
from pathlib import Path
import argparse
import struct
import zlib

BASE = 1 << 23


def blob(data):
    compressed = zlib.compress(data, 9)
    return struct.pack('>II', len(data), len(compressed)) + compressed


def distribution(counts, capacity):
    # Minimum mass one, including low-frequency names and readings.
    total = sum(counts.values())
    mass = [0] * (max(counts) + 1)
    for v, n in counts.items():
        mass[v] = max(1, (capacity * n + total // 2) // total)
    while sum(mass) != capacity:
        diff = capacity - sum(mass)
        step = 1 if diff > 0 else -1
        pool = [v for v in counts if step > 0 or mass[v] > 1]
        pool.sort(key=lambda v: step * (mass[v] - capacity * counts[v] / total) / mass[v])
        for v in pool[:abs(diff)]:
            mass[v] += step
    return mass


def column(values):
    """Independent non-interleaved byte rANS stream with a static alphabet."""
    if not values:
        return b'\0'
    counts = Counter(values)
    bits = min(16, max(10, (len(counts) - 1).bit_length() + 4))
    mass = distribution(counts, 1 << bits)
    start = []
    limit = []
    acc = 0
    for freq in mass:
        start.append(acc)
        acc += freq
        limit.append(((BASE >> bits) << 8) * freq)
    body = bytearray()
    state = BASE
    for v in reversed(values):
        while state >= limit[v]:
            body.append(state & 255)
            state >>= 8
        q, r = divmod(state, mass[v])
        state = (q << bits) + r + start[v]
    assert BASE <= state < 1 << 31
    body.reverse()
    frequencies = struct.pack('>' + str(len(mass)) + 'H', *mass)
    return bytes([bits]) + blob(frequencies) + struct.pack('>II', state, len(body)) + body


def cols(*streams):
    return b''.join(map(column, streams))


def read16(data, pos):
    return struct.unpack_from('>H', data, pos)[0]


def alphabet(sounds):
    return b''.join(bytes([len(s)]) + s.encode('ascii') for s in sounds)


def readings(data, rare):
    # Words in a group have exactly one reading. Store it once, and store
    # a character's rank *within the syllable*, not another UTF-8 spelling.
    counts = defaultdict(Counter)
    def records():
        for row in data.decode('utf8').splitlines():
            if rare:
                pronunciation, forms = row.split('\t')
                yield pronunciation.split(' '), forms.split(' '), 0
            else:
                name, pronunciation, amount = row.split('\t')
                yield pronunciation.split(' '), [name], int(amount)
    for syllables, forms, _ in records():
        for name in forms:
            if len(syllables) != len(name):
                raise ValueError("expected one syllable per character")
            for sound, c in zip(syllables, name):
                counts[sound][c] += 1
    sounds = sorted(counts)
    ids = {s: i for i, s in enumerate(sounds)}
    index = {}
    table = bytearray(struct.pack('>H', len(sounds)) + alphabet(sounds))
    for s in sounds:
        letters = [c for c, _ in counts[s].most_common()]
        index[s] = {c: i for i, c in enumerate(letters)}
        table += struct.pack('>H', len(letters)) + ''.join(letters).encode('utf-8')
        assert all(0x800 <= ord(c) < 0x10000 for c in letters)
    lengths, repeats, sizes = bytearray(), bytearray(), array('H')
    first, rest, characters, others = (array('H') for _ in range(4))
    low, high = bytearray(), array('H')
    prev = []
    for syllables, forms, amount in records():
        n = len(syllables)
        lengths.append(n)
        if rare:
            prefix = 0
            while prefix < min(len(prev), n) and prev[prefix] == syllables[prefix]:
                prefix += 1
            repeats.append(prefix)
            if prefix < n:
                val = ids[syllables[prefix]]
                first.append(val - ids[prev[prefix]] if prefix < len(prev) else val)
            rest.extend(ids[s] for s in syllables[prefix+1:])
            sizes.append(len(forms))
        else:
            rest.extend(ids[s] for s in syllables)
            low.append(amount & 255)
            high.append(amount >> 8)
        for j, word in enumerate(forms):
            stream = others if j else characters
            for i, c in enumerate(word):
                stream.append(index[syllables[i]][c])
        prev = syllables
    return (blob(table) + struct.pack('>I', len(lengths))
            + cols(lengths, repeats, sizes, first, rest, characters, others, low, high))


def samples(data):
    """The handwriting model stores an ordered feature list for each character."""
    pos = 8 + 4 * struct.unpack_from('<I', data, 4)[0]
    rows = struct.unpack_from('<I', data, pos)[0]
    pos += 4
    header = bytearray(data[:pos])
    ids, hi, lo = array('H'), bytearray(), bytearray()
    for _ in range(rows):
        end = pos + data[pos] + 9
        n = struct.unpack_from('<I', data, end - 4)[0]
        header.extend(data[pos:end])
        prev = 0
        for (v,) in struct.iter_unpack('<H', data[end:end+2*n]):
            ids.append(v - prev)
            prev = v
        pos = end + 4 * n
        hi.extend(data[end+2*n+1:pos:2])
        lo.extend(data[end+2*n:pos:2])
    assert pos == len(data)
    return blob(header) + cols(ids, hi) + lo


def entries(data, pool):
    decoders = [struct.Struct('>' + 'H' * n) for n in range(9)]
    while pool < len(data):
        tag, weight = data[pool], data[pool+1]
        n = tag & 15
        item = decoders[n].unpack_from(data, pool + 2)
        extras = (item[0] >> 14) | ((item[1] >> 14) << 2)
        if n > 2:
            extras |= (item[2] >> 14) << 4
        yield tuple(i & 16383 for i in item), tag >> 4, weight, extras
        pool += 2 * (n + 1)
    assert pool == len(data)


def exact(data):
    # Sort once for transport. Rebuild the original bucket order on device,
    # including the tie rule used by training/words/common/exact.py.
    if data[:4] != b'PXT2':
        raise ValueError('expected PXT2')
    nsounds, pairs, features = struct.unpack_from('>HHH', data, 12)
    pos = 18 + features * 16
    for _ in range(nsounds):
        pos += 1 + data[pos]
    pos += pairs * 4
    offsets = struct.unpack_from('>65537I', data, pos)
    pool = pos + 4 * len(offsets)
    sizes = [(b - a) // 2 for a, b in zip(offsets, offsets[1:])]
    freq = Counter()
    for word, _, _, _ in entries(data, pool):
        freq.update(word)
    ranks = [k for k, _ in freq.most_common()]
    ids = [0] * pairs
    for r, k in enumerate(ranks):
        ids[k] = r
    assert len(ranks) == pairs
    rows = sorted((tuple(ids[i] for i in word), flag, weight, extra)
                  for word, flag, weight, extra in entries(data, pool))
    layout, extra = bytearray(), bytearray()
    scores = array('H')
    first, delta, rest = (array('H') for _ in range(3))
    prev = ()
    for word, flag, weight, evidence in rows:
        prefix = 0
        while prefix < len(prev) and prev[prefix] == word[prefix]:
            prefix += 1
        layout.append((len(word) - 2) * 8 + prefix)
        if prefix == len(prev):
            first.append(word[prefix])
        else:
            delta.append(word[prefix] - prev[prefix] - 1)
        rest.extend(word[prefix+1:])
        scores.append(weight * 16 + flag)
        extra.append(evidence)
        prev = word
    del rows
    return (blob(data[:pos] + struct.pack('>' + str(pairs) + 'H', *ranks))
            + struct.pack('>I', len(layout)) + cols(sizes, layout, first, delta, rest, scores, extra))


def planes(data):
    """Float32 tensors: deflate the bytes of equal significance together."""
    parts = [zlib.compress(data[i::4], 9) for i in range(4)]
    return b''.join(struct.pack('>I', len(p)) + p for p in parts)


def sequences(lc, lp, pb):
    """Raw LZMA1 for the indexes and text tables. Needs only Python's standard
    lzma module. The parameters follow each format's record alignment."""
    def encode(data):
        try:
            import lzma
        except ImportError:
            raise SystemExit('Packing the APK assets needs Python built with lzma (liblzma).')
        packed = lzma.compress(data, format=lzma.FORMAT_RAW, filters=[{
            'id': lzma.FILTER_LZMA1, 'preset': 9 | lzma.PRESET_EXTREME,
            'dict_size': 1 << 24, 'lc': lc, 'lp': lp, 'pb': pb}])
        return struct.pack('>BI', (pb * 5 + lp) * 9 + lc, len(packed)) + packed
    return encode


METHODS = {
    'exact-zh.bin': (1, exact),
    'rare.tsv': (2, lambda b: readings(b, True)),
    'lexicon.tsv': (3, lambda b: readings(b, False)),
    'common.tsv': (3, lambda b: readings(b, False)),
    'hw.bin': (4, samples),
    'model.onnx': (5, planes),
    'sentence.bin': (6, sequences(2, 2, 2)),
    'daily-zh-links.bin': (6, sequences(1, 1, 1)),
    'nine-short.bin': (6, sequences(1, 3, 3)),
    'nine-phrases.bin': (6, sequences(4, 0, 0)),
    'topics-zh.bin': (6, sequences(3, 0, 0)),
    'classics.bin': (6, sequences(3, 0, 0)),
    'context.tsv': (6, sequences(4, 0, 0)),
    'chat-links.tsv': (6, sequences(3, 1, 1)),
    'shapes.tsv': (6, sequences(3, 0, 0)),
}


def pack(name, data):
    codec, encode = METHODS[name]
    return struct.pack('>4sBII', b'PBA1', codec, len(data), zlib.crc32(data)) + encode(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    if args.source.resolve() == args.output.resolve():
        parser.error('keep verified originals separate from APK encodings')
    args.output.mkdir(parents=True, exist_ok=True)
    for name in METHODS:
        encoded = pack(name, (args.source / name).read_bytes())
        (args.output / name).write_bytes(encoded)
        print(name, flush=True)


if __name__ == '__main__':
    main()
