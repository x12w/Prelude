#!/usr/bin/env python3
"""Build a quantized character backoff table for the *search* stage of long pinyin.
Input is the fixed training partition only. No sentences, arbitrary strings or
identifiers are emitted. The character indices are private to this asset.
"""
import argparse
import gzip
import itertools
import json
from pathlib import Path
import struct

import numpy as np
from chat_prior import TRAIN, TOTAL, CHINESE, EXCLUDE, verify


def pieces(dialogue):
    # One vote per distinct clause in a dialogue. Never cross punctuation or turns.
    seen = set()
    for line in dialogue:
        text = line.replace(" ", "")
        if len(text) > 60 or EXCLUDE.search(text):
            continue
        for match in CHINESE.finditer(text):
            segment = match.group()
            if segment not in seen:
                seen.add(segment)
                yield segment


def count(source, vocab):
    verify(source, TRAIN)
    # Id 0 marks a break. OOV splits a clause, so it cannot create a spurious pair.
    lookup = np.zeros(65536, np.int64)
    lookup[vocab] = np.arange(1, len(vocab) + 1)
    n = len(vocab) + 1
    pairs = np.zeros(n*n, np.int64)
    chunks = []
    with gzip.open(source, "rb") as fp:
        for first in range(0, TOTAL, 200000):
            text = "\0" + "\0".join(piece for line in itertools.islice(fp, 200000)
                                   for piece in pieces(json.loads(line))) + "\0"
            chars = lookup[np.frombuffer(text.encode("utf-16le"), dtype="<u2")]
            p = chars[:-1]*n + chars[1:]
            pairs += np.bincount(p, minlength=n*n)
            triples = p[:-1]*n + chars[2:]
            triples = triples[(chars[:-2] != 0) & (chars[1:-1] != 0) & (chars[2:] != 0)]
            chunks.append(np.unique(triples, return_counts=True))
            print("read", min(TOTAL, first + 200000), flush=True)
        if fp.read(1):
            raise ValueError("unexpected training partition size")
    k, c = (np.concatenate(items) for items in zip(*chunks))
    del chunks
    order = k.argsort()
    k, c = k[order], c[order]
    starts = np.r_[0, np.flatnonzero(k[1:] != k[:-1])+1]
    k, c = k[starts], np.add.reduceat(c, starts)
    frequent = c >= 6
    return pairs.reshape(n, n), k[frequent], c[frequent]


def alphabet(path):
    chars = path.read_text(encoding="utf-8").splitlines()[3:]
    result = [ord(s) for s in chars if len(s) == 1 and "\u4e00" <= s <= "\u9fff"]
    if len(result) != len(set(result)) or not 100 <= len(result) <= 8191:
        raise ValueError("invalid character inventory")
    return np.array(result, dtype=np.uint16)


def export(path, vocab, pairs, keys, counts):
    """Linear interpolation with the shorter history. Store log costs in 1/16 nat units.
    A pair index doubles as the index of the corresponding trigram row.
    """
    n = len(vocab)+1
    unigram = pairs.sum(axis=0).astype(np.float64) + 200
    unigram[0] = 0
    unigram /= unigram.sum()
    left, right = np.nonzero(pairs[1:, 1:] >= 28)
    left, right = left+1, right+1
    context = left*n + right
    support = counts >= 40
    prefix, dest = np.divmod(keys[support], n)
    row = np.searchsorted(context, prefix)
    if not np.array_equal(context[row], prefix):
        raise ValueError("missing history")
    sizes2 = np.bincount(left, minlength=n)
    sizes3 = np.bincount(row, minlength=len(context))
    total2 = pairs[:, 1:].sum(axis=1)
    total3 = pairs[left, right]
    covered2 = np.bincount(left, weights=total3, minlength=n)
    covered3 = np.bincount(row, weights=counts[support], minlength=len(context))
    # Missing mass and a small prior are interpolated from lower orders.
    weight2 = 1 - covered2 / (total2*1.07 + 150)
    weight3 = 1 - covered3 / (total3*1.18 + 90)
    prob2 = total3 / (total2[left]*1.07 + 150) + weight2[left]*unigram[right]
    prior = weight2[right[row]]*unigram[dest]
    lookup = right[row]*n + dest
    idx = np.searchsorted(context, lookup)
    found = context[np.minimum(len(context)-1, idx)] == lookup
    prior[found] = prob2[idx[found]]
    prob3 = counts[support] / (total3[row]*1.18 + 90) + weight3[row]*prior

    def table(out, *columns):
        fields = []
        for data, dtype in columns:
            if dtype == "log":
                if not np.all((data > 0) & (data <= 1)):
                    raise ValueError("invalid probability")
                data, dtype = np.clip(np.rint(-16*np.log(data)), 0, 255), "u1"
            elif not np.all((data >= 0) & (data <= 65535)):
                raise ValueError("out of range")
            fields.append((data, dtype))
        np.rec.fromarrays([x for x, _ in fields], formats=[d for _, d in fields]).tofile(out)

    with path.open("wb") as out:
        out.write(struct.pack(">4sIII", b"WX01", n-1, len(context), len(row)))
        table(out, (vocab, ">u2"), (unigram[1:], "log"), (sizes2[1:], ">u2"), (weight2[1:], "log"))
        table(out, (right, ">u2"), (prob2, "log"), (sizes3, ">u2"), (weight3, "log"))
        table(out, (dest, ">u2"), (prob3, "log"))
    print("rows", n-1, len(context), len(row), "bytes", path.stat().st_size)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True, help="external directory containing train.gz")
    parser.add_argument("--vocab", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    vocab = alphabet(args.vocab)
    artifact = args.cache / "sentence-counts.npz"
    if not artifact.exists():
        pairs, keys, counts = count(args.cache/"train.gz", vocab)
        np.savez(artifact, vocab=vocab, pairs=pairs, keys=keys, counts=counts, sha=TRAIN)
    else:
        with np.load(artifact, allow_pickle=False) as f:
            if str(f["sha"]) != TRAIN or not np.array_equal(f["vocab"], vocab):
                raise ValueError("delete incompatible sentence-counts.npz")
            pairs, keys, counts = f["pairs"], f["keys"], f["counts"]
    print("counted", len(vocab), pairs.sum(), len(keys), flush=True)
    export(args.out, vocab, pairs, keys, counts)
