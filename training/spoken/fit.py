#!/usr/bin/env python3
"""Fit a compact conversational reply and continuation model from train.lines only."""

import argparse
from collections import Counter
import hashlib
import math
from pathlib import Path
import re
import struct
import subprocess
import tempfile

from pypinyin import lazy_pinyin, pinyin_dict

from grammar import HERE, inventory
from chat_prior import dictionary, verify, word_hash

ROOT = HERE.parents[1]
EXAMPLES = 8192
MAX_PREFIX = 8


def train_counts(work, words, cache):
    stream = work / "train.lines"
    hashes = dict(
        reversed(row.split())
        for row in (ROOT / "docs/daily-prediction/streams.sha256").read_text().splitlines()
    )
    verify(stream, hashes["zh/train.lines"])
    # Use one canonical onset per character to estimate the size of each
    # competing bucket. Candidate readings themselves are verified as words.
    lookup = {}
    for cp in range(0x4E00, 0xA000):
        if cp in pinyin_dict.pinyin_dict:
            onset = lazy_pinyin(chr(cp))[0][0]
            if "a" <= onset <= "z":
                lookup[chr(cp)] = onset
    heads = "".join(k + v + "\n" for k, v in lookup.items())
    rows = "".join(w + "\t" + "".join(lookup[ch] for ch in w) + "\n" for w in words)
    source = HERE / "count.rs"
    schema = hashlib.sha256(
        source.read_bytes() + (heads + rows + hashes["zh/train.lines"]).encode("utf-8")
    ).hexdigest()
    if cache and cache.is_file():
        fingerprint, counts = cache.read_text(encoding="ascii").split("\n", 1)
        if schema == fingerprint:
            return counts.splitlines()
    with tempfile.TemporaryDirectory() as tmp:
        exe, key = Path(tmp) / "count", Path(tmp) / "heads"
        key.write_text(heads, encoding="utf-8")
        subprocess.run(["rustc", "-O", "--edition=2021", source, "-o", exe], check=True)
        counts = subprocess.check_output([exe, key, stream], input=rows, encoding="utf-8")
    if cache:
        cache.write_text(schema + "\n" + counts, encoding="ascii")
    return counts.splitlines()


def aligned(word, readings):
    # The base table predates the separate nv/lv aliases. Map exact syllables only.
    sounds = [{"lv": "lu", "nv": "nu"}.get(s, s) for s in lazy_pinyin(word)]
    if len(sounds) != len(word):
        return None
    # Prefer the fewest dictionary segments, breaking ties by their corpus ranks.
    path = {0: (0, 1, ())}
    for end in range(1, len(word) + 1):
        for start in range(max(0, end - 5), end):
            key = word[start:end], " ".join(sounds[start:end])
            if start in path and key in readings:
                n, weight, ids = path[start]
                idx = readings[key]
                candidate = n + 1, weight * (idx + 1), ids + (idx,)
                if end not in path or candidate < path[end]:
                    path[end] = candidate
    if len(word) not in path:
        return None
    return path[len(word)][2], " ".join(sounds)


def quantize(n):
    return min(255, round(8 * math.log2(1 + n)))


def encode(word, kind, fields, readings):
    seen, opening, whole, same, nine, *prefix = map(int, fields.split())
    if not (
        len(word) == len(prefix)
        and seen == prefix[-1]
        and seen >= opening >= whole >= 0
        and nine >= same >= 0
        and all(a >= b for a, b in zip(prefix, prefix[1:]))
    ):
        raise ValueError("inconsistent train counts")
    if not kind and (seen < 64 or (whole < 4 and opening < 48)):
        return None
    result = aligned(word, readings)
    if result is None:
        if kind:
            raise ValueError("unverified reading " + word)
        return None
    ids, spelling = result
    # Authored expressions can be much newer than the public training set.
    # Give them explicit pseudocounts without pretending they were observed.
    prior = (0, 20, 36)[kind]
    support = seen + 2 * opening + 8 * whole + 12 * prior
    hits = whole + 0.12 * opening + 0.025 * seen + prior

    def confidence(bucket):
        # Competing complete clauses include unlisted words. The denominator
        # accounts for homophones, ambiguous initials and numeric collisions.
        return round(255 * hits / (max(0, bucket - whole) + hits + 12))

    # P(ending | prefix). Use two or more context characters and only
    # suggest short, completely specified suffixes. Zero means no suggestion.
    continuation = []
    for size in range(1, 5):
        length = len(word) - size
        level = 0
        if 2 <= length <= MAX_PREFIX:
            value = (seen + prior) / (prefix[length - 1] + 96 + prior * 3)
            if value >= 0.001 and (whole >= 4 or kind or seen >= 300):
                level = min(255, round(256 + 24 * math.log2(value)))
        continuation.append(level)
    row = struct.pack(
        ">ii9B",
        word_hash(word),
        word_hash(spelling),
        len(ids),
        kind,
        quantize(support),
        confidence(same),
        confidence(nine),
        *continuation
    )
    return support, row + struct.pack(">" + "I" * len(ids), *ids)


def fit(work, target, cache=None):
    choices = inventory()
    words = sorted(choices)
    counts = train_counts(work, words, cache)
    size, _, readings = dictionary(ROOT / "data/lexicon.tsv")
    rows = []
    for word, count in zip(words, counts, strict=True):
        kind = choices[word]
        item = encode(word, kind, count, readings)
        if item is not None:
            value, data = item
            rows.append((kind, value, word, data))
    rows = sorted(rows, key=lambda x: (not x[0], -x[1], x[2]))[:EXAMPLES]
    rows.sort(key=lambda x: x[2])
    encoded = struct.pack(">4sII", b"PSR1", size, len(rows)) + b"".join(r[-1] for r in rows)
    print("patterns, daily, casual", dict(Counter(r[0] for r in rows)))
    print(target, len(encoded), hashlib.sha256(encoded).hexdigest())
    target.write_bytes(encoded)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("output", type=Path)
    p.add_argument("--work", type=Path, default=ROOT / "data/daily/out/zh")
    p.add_argument("--cache", type=Path, help="optional temporary cache of aggregate vote counts")
    args = p.parse_args()
    fit(args.work, args.output, args.cache)
