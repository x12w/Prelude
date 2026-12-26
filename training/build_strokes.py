#!/usr/bin/env python3
"""Build the stroke keyboard's table: one character per line, most frequent first.

Uses the CC0 stroke order and the pinned lexicon already used by build_shapes.py.
"""
import argparse
from collections import defaultdict
import hashlib
from pathlib import Path
import re

from build_shapes import HSPNZ, LEXICON, read


def build(args):
    raw = args.lexicon.read_bytes()
    if hashlib.sha256(raw).hexdigest() != LEXICON:
        raise ValueError("lexicon")
    frequency = defaultdict(int)
    for line in raw.decode().splitlines():
        word, _, weight = line.split("\t")
        if len(word) == 1:
            frequency[word] += int(weight)
    rows = {}
    for line in read(args, "order.tsv"):
        fields = line.split("\t")
        # Columns: number, character, code point, stroke count, order, variant.
        if len(fields) < 5 or not re.fullmatch("[一-鿿]", fields[1]) or not re.fullmatch("[1-5]+", fields[4]):
            continue
        # A second accepted order is kept after a comma.
        orders = [fields[4]] + [f for f in fields[5:6] if re.fullmatch("[1-5]+", f) and f != fields[4]]
        rows.setdefault(fields[1], ",".join(orders).translate(HSPNZ))
    ranked = sorted(rows, key=lambda c: (-frequency[c], len(rows[c]), c))
    text = "".join(f"{c}\t{rows[c]}\n" for c in ranked)
    args.output.write_text(text, encoding="utf-8")
    print(len(ranked), "characters", len(text.encode()), "bytes", hashlib.sha256(text.encode()).hexdigest())


if __name__ == "__main__":
    here = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lexicon", type=Path, default=here.parent/"data/lexicon.tsv")
    parser.add_argument("--cache", type=Path, default=here/"cache/shapes")
    parser.add_argument("--fetch", action="store_true")
    parser.add_argument("--output", type=Path, default=here.parent/"prediction/strokes.tsv")
    build(parser.parse_args())
