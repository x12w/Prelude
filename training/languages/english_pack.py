#!/usr/bin/env python3
"""PLE1: signed language-channel data for the built-in English layout.

The client owns the operator graphs and a pinned list of numeric weight
ranges. The server sends only the dictionary, transitions, label order,
and two flat weight vectors. No ONNX graph comes from the network.
"""
import argparse
import gzip
import hashlib
import math
from pathlib import Path
import re
import struct

ROOT = Path(__file__).resolve().parents[2]
SLOTS = ROOT / 'android/models/en-slots.bin'
LIMITS = (3 << 20, 4 << 20, 256 << 10, 3 << 20, 2 << 20, 192 << 10)
NAMES = ('en_words.tsv', 'en_bigram.tsv', 'daily-en.bin', 'keys.onnx', 'NOTICE.txt')
WORD = re.compile(rb"[a-z]+(?:'[a-z]+)?")
COUNT = re.compile(rb"[1-9][0-9]{0,8}")


def split(data):
    if len(data) < 26:
        raise ValueError('truncated English model')
    n, = struct.unpack_from('>I', data, 6)
    if (data[:6] != b'PLW1en' or not 12288 <= n <= min(LIMITS[2], len(data)-26) or
            struct.unpack_from('>4sIII', data, 10+n) != (b'PLQ1', 12288, 32, len(data)-26-n)):
        raise ValueError('expected PLW1en / PLQ1')
    return data[10:10+n], data[26+n:]


def descriptor(graph):
    # Build-time only. The client never parses protobuf input from a pack.
    import onnx
    model = onnx.load_from_string(graph)
    onnx.checker.check_model(model)
    slots = []
    raw = bytearray(graph)
    for t in model.graph.initializer:
        name = t.name
        if t.data_type == 3:  # quantized weights
            kind = 0
        elif t.data_type == 1 and not name.startswith('c'):  # bias / layer norm
            kind = 1
        elif t.data_type == 1 and len(t.dims) == 2 and t.dims[-1] == 1:  # row scales
            kind = 2
        else:
            continue
        tensor = t.SerializeToString()
        at = graph.index(tensor)
        start = at + tensor.index(t.raw_data)
        if not t.raw_data or graph.count(tensor) != 1 or tensor.count(t.raw_data) != 1:
            raise ValueError('model does not have unique inline weight data')
        size = len(t.raw_data)
        slots.append((start, size, kind))
        raw[start:start+size] = bytes(size)
    out = struct.pack('>IH', len(graph), len(slots)) + hashlib.sha256(raw).digest()
    return out + b''.join(struct.pack('>IIB', *s) for s in sorted(slots))


def make_template():
    _, words = split((ROOT / 'prediction/daily-en.bin').read_bytes())
    keys = (ROOT / 'android/models/keys.onnx').read_bytes()
    return b'PET1' + descriptor(words) + descriptor(keys)


def template():
    data = SLOTS.read_bytes()
    if data[:4] != b'PET1':
        raise ValueError('English weight template')
    offset = 4
    tables = []
    for _ in range(2):
        length, n = struct.unpack_from('>IH', data, offset)
        hash_ = data[offset+6:offset+38]
        offset += 38
        rows = []
        end = 0
        if not 1 <= n <= 160:
            raise ValueError('bad template count')
        for _ in range(n):
            pos, size, kind = struct.unpack_from('>IIB', data, offset)
            offset += 9
            if pos < end or size < 1 or pos+size > length or kind > 2 or kind and size % 4:
                raise ValueError('bad template range')
            end = pos+size
            rows.append((pos, size, kind))
        tables.append((length, hash_, rows))
    if offset != len(data):
        raise ValueError('bad template trailer')
    return hashlib.sha256(data).digest(), tables


def check_weights(weights, rows):
    at = 0
    for _, size, kind in rows:
        if kind:
            for (x,) in struct.iter_unpack('<f', weights[at:at+size]):
                if not math.isfinite(x) or abs(x) > 128 or kind == 2 and not 0 < x <= 1:
                    raise ValueError('English weight range')
        at += size
    if at != len(weights):
        raise ValueError('English weight length')


def values(graph, spec):
    size, digest, rows = spec
    if len(graph) != size:
        raise ValueError('English graph length')
    masked, out = bytearray(graph), bytearray()
    for pos, n, _ in rows:
        out.extend(graph[pos:pos+n])
        masked[pos:pos+n] = bytes(n)
    if hashlib.sha256(masked).digest() != digest:
        raise ValueError('operator graph mismatch; update requires an app release')
    check_weights(out, rows)
    return bytes(out)


def records(data, limit, fields):
    if not data.endswith(b'\n') or data.count(b'\n') > limit:
        raise ValueError('English row count or terminator')
    for row in data[:-1].split(b'\n'):
        parts = row.split(b'\t')
        if len(parts) != fields or not COUNT.fullmatch(parts[-1]):
            raise ValueError('English row format')
        yield parts


def check_text(words, pairs, labels, notice):
    lex = set()
    last = 10**9
    for word, count in records(words, 90000, 2):
        if not WORD.fullmatch(word) or len(word)>32 or word in lex or int(count)>last:
            raise ValueError('English dictionary order or word')
        lex.add(word)
        last = int(count)
    names = labels.split(b'\n')
    if (len(names) != 12287 or names[-1] or len(set(names)) != len(names)
            or any(n not in lex or len(n) > 24 for n in names[:-1])):
        raise ValueError('English candidate labels')
    prior, seen = {}, set()
    for a, b, count in records(pairs, 250000, 3):
        if a not in lex or b not in lex or (a, b) in seen or int(count) > prior.get(a, 10**9):
            raise ValueError('English transitions')
        prior[a] = int(count)
        seen.add((a,b))
    if not notice.decode('utf-8').strip() or b'\0' in notice:
        raise ValueError('English attribution')


def encode(words, pairs, model, keys, notice, version):
    labels, graph = split(model)
    digest, tables = template()
    parts = words, pairs, labels, values(graph, tables[0]), values(keys, tables[1]), notice
    check_text(words, pairs, labels, notice)
    raw = bytearray(struct.pack('>4sI2s', b'PLE1', version, b'en') + digest)
    for part, cap in zip(parts, LIMITS):
        if not 1 <= len(part) <= cap:
            raise ValueError('oversize English section')
        raw.extend(struct.pack('>I', len(part)))
        raw.extend(part)
    return bytes(raw)


def pack(directory, version):
    if not 2 <= version < 2**31:
        raise ValueError('v1 is the built-in English data')
    raw = encode(*[(directory / name).read_bytes() for name in NAMES], version)
    blob = gzip.compress(raw, compresslevel=9, mtime=0)
    if len(blob) > 5 << 20:
        raise ValueError('oversize English archive')
    return blob


def inspect(path, version):
    digest, tables = template()
    with gzip.open(path, 'rb') as f:
        if version < 2 or f.read(42) != struct.pack('>4sI2s', b'PLE1', version, b'en')+digest:
            raise ValueError('English header')
        parts = []
        for cap in LIMITS:
            header = f.read(4)
            if len(header) != 4:
                raise ValueError('English section header')
            n, = struct.unpack('>I', header)
            if not 1 <= n <= cap:
                raise ValueError('English section')
            parts.append(f.read(n))
            if len(parts[-1]) != n:
                raise ValueError('English truncation')
        if f.read(1):
            raise ValueError('English trailer')
    check_text(*parts[:3], parts[5])
    for p, spec in zip(parts[3:5], tables):
        check_weights(p, spec[2])


def seed(directory, data=ROOT / 'data'):
    """Make a local update workspace with the same resources as an offline install."""
    directory.mkdir(parents=True, exist_ok=True)
    for name, source in zip(NAMES, [data/'en_words.tsv', data/'en_bigram.tsv', ROOT/'prediction/daily-en.bin',
                                    ROOT/'android/models/keys.onnx', ROOT/'THIRD_PARTY_NOTICES.md']):
        with (directory / name).open('xb') as f:
            f.write(source.read_bytes())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--write-template', type=Path, help='app build only; pin the result with the model hashes')
    group.add_argument('--seed', type=Path, help='empty directory, normally WORK/en/pack')
    args = parser.parse_args()
    if args.seed:
        seed(args.seed)
    else:
        args.write_template.write_bytes(make_template())
