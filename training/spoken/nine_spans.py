#!/usr/bin/env python3
"""Collect four-character support for fully spelled, cold numeric readings.

Count messages instead of repetitions. Do not load any replays or personal
records. Each output row is a fingerprint and a quantized weight, never a
source of new suggestions.
"""
import argparse
from collections import Counter
import hashlib
import math
from pathlib import Path
import re
import struct
import zlib


ROOT = Path(__file__).resolve().parents[2]
STREAMS = ('zh/daily.train.lines', 'zh/travel.train.lines')


def counts(data, blocked):
    evidence = Counter()
    for line in data.splitlines():
        spans = set()
        for part in re.findall('[一-鿿]{4,}', ''.join(line.split())):
            if not blocked.search(part):
                spans.update(part[i:i + 4] for i in range(len(part) - 3))
        evidence.update(spans)
    return evidence


def fingerprint(text):
    h = 0xcbf29ce484222325
    for ch in text:
        h = ((h ^ ord(ch)) * 0x100000001b3) & 0xffffffffffffffff
    return h & ~255


def pack(evidence):
    rows = {}
    for text, n in evidence.items():
        if n < 6:
            continue
        key = fingerprint(text)
        if key in rows:
            raise ValueError('conflicting span fingerprints')
        rows[key] = round(16 * math.log(n / 3))
    if not 0 < len(rows) <= 8192:
        raise ValueError('unexpected number of spans')
    body = b''.join(struct.pack('>Q', key | rows[key]) for key in sorted(rows))
    return struct.pack('>4sII', b'P9G1', len(rows), zlib.crc32(body)) + body


def build():
    pins = (ROOT / 'docs/daily-prediction/streams.sha256').read_text().splitlines()
    expected = {path: digest for digest, path in (line.split() for line in pins)}
    excluded = (ROOT / 'prediction/exclusions.txt').read_text(encoding='utf-8').strip()
    blocked = re.compile(excluded + r'|[屌肏屄婊淫奸尻嫖屎妓]|(.)\1\1|[零一二三四五六七八九十两幺]{3}|性欲|色情|私信|广告')
    evidence = Counter()
    for name in STREAMS:
        data = (ROOT / 'data/daily/out' / name).read_bytes()
        if hashlib.sha256(data).hexdigest() != expected[name]:
            raise ValueError(f'unexpected training stream {name}')
        # Keep independent evidence. Do not count overlap between sources twice.
        evidence |= counts(data.decode('utf-8'), blocked)
    return pack(evidence)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    payload = build()
    args.output.write_bytes(payload)
    print(len(payload), hashlib.sha256(payload).hexdigest())
