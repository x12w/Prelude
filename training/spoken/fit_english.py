#!/usr/bin/env python3
"""Fit a compact English prefix prior for chat, everyday phrases and requests."""

import argparse
from collections import Counter
import hashlib
import math
from pathlib import Path
import re

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
WORD = re.compile("[a-z]+(?:'[a-z]+)?")
VOCAB_SHA = "82d314e7b1d23c6705e654e037a5b9a9f40944af388e482751c2c0fe63aa15e3"


def verify(path, fingerprint):
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != fingerprint:
            raise ValueError(f"unexpected corpus or vocabulary: {path}")


def phrases():
    extra = {}
    for line in (HERE / "english.txt").read_text(encoding="ascii").splitlines():
        line = line.partition("#")[0].strip()
        if not line:
            continue
        weight, *words = line.split()
        for word in words:
            if not WORD.fullmatch(word) or not 2 <= len(word) <= 24 or word in extra:
                raise ValueError(word)
            extra[word] = int(weight) * 1e-6
    return extra


def fit(data):
    hashes = dict(
        reversed(row.split())
        for row in (ROOT / "docs/daily-prediction/streams.sha256").read_text().splitlines()
    )
    vocab = data / "en_words.tsv"
    verify(vocab, VOCAB_SHA)
    words = {line.split("\t")[0] for line in vocab.read_text(encoding="ascii").splitlines()}
    extras = phrases()
    words.update(extras)
    # Normalize per source. A request corpus is several hundred times smaller
    # than the dialogue corpus. Preserve everyday items (weekdays, times, ...)
    # without letting any one domain become the default.
    probabilities = Counter()
    counts = Counter()
    sources = {"train.lines": .53, "general.train.lines": .37, "daily.train.lines": .10}
    for name, share in sources.items():
        source = data / "daily/out/en" / name
        verify(source, hashes["en/" + name])
        selected = Counter()
        with source.open(encoding="utf-8") as f:
            for line in f:
                terms = line.split()
                if terms:
                    counts.update(terms)
                    selected.update(terms)
                    # Salient content words are more common at either boundary.
                    selected[terms[-1]] += 1
                    selected[terms[0]] += 1
        total = selected.total()
        for word in words:
            n = selected[word]
            if n:
                probabilities[word] += share * n / total * n / (n + 6)
    # Save only known words with reliable support, never a training utterance
    # or a name/coinage mined from the stream. Use a quantized log probability.
    unigrams = {}
    for word in words:
        if not WORD.fullmatch(word) or not 2 <= len(word) <= 24:
            continue
        if counts[word] >= 40 or word in extras:
            p = max(probabilities[word], extras.get(word, 0))
            unigrams[word] = round(-math.log(p) * 256)
    lines = [f"PEC1\t{len(unigrams)}"]
    for word, value in sorted(unigrams.items()):
        lines.append(f"{word}\t{value}\t{int(word in extras)}")
    return ("\n".join(lines) + "\n").encode("ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--data", type=Path, default=ROOT / "data")
    args = parser.parse_args()
    result = fit(args.data)
    args.output.write_bytes(result)
    print(result.splitlines()[0].decode("ascii"), len(result), hashlib.sha256(result).hexdigest())
