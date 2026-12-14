#!/usr/bin/env python3
"""Paired top-k comparisons from PredictionEval. Prints counts only, never messages."""
import argparse
import collections
import itertools
from pathlib import Path

EDITS = {"swap", "miss", "repeat", "neighbor"}


def rows(path, n):
    with path.open(encoding="utf-8") as f:
        for line in f:
            values = tuple(line.rstrip("\n").split("\t"))
            if len(values) != n:
                raise ValueError(f"wrong number of columns in {path}")
            yield values


def outcomes(path):
    for group, task, value, shown in rows(path, 4):
        rank = int(value)
        if not 0 <= rank <= 5 or shown not in ("0", "1") or rank and shown != "1":
            raise ValueError(f"bad rank in {path}")
        yield group, task, rank


def compare(tasks, before, after, dev=None):
    """Include per-occurrence counts and sensitivity to repeated terms / split overlap."""
    dev_targets = {row[4] for row in rows(dev, 5)} if dev else set()
    seen = set()
    stats = collections.defaultdict(lambda: [0]*9)
    for row, old, new in itertools.zip_longest(rows(tasks, 5), outcomes(before), outcomes(after)):
        if row is None or old is None or new is None or row[:2] != old[:2] or row[:2] != new[:2]:
            raise ValueError("task and outcome files differ in length or order")
        group, task, context, code, target = row
        tags = ["all"]
        if row not in seen:
            tags.append("distinct")
            seen.add(row)
        if dev and target not in dev_targets:
            tags.append("target_not_in_valid")
        a, b = old[2], new[2]
        for tag in tags:
            for label in ([task, "typos"] if task in EDITS else [task]):
                counts = stats[tag, group, label]
                counts[0] += 1
                for offset, k in enumerate((1, 3, 5)):
                    counts[1 + 2*offset] += 0 < a <= k
                    counts[2 + 2*offset] += 0 < b <= k
                counts[7] += a != 1 and b == 1
                counts[8] += a == 1 and b != 1
    return stats


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("tasks", "before", "after", "valid"):
        parser.add_argument("--" + arg, type=Path, required=arg != "valid")
    args = parser.parse_args()
    stats = compare(args.tasks, args.before, args.after, args.valid)
    print("sample\tgroup\ttask\tn\told1\tnew1\told3\tnew3\told5\tnew5\tgain1\tloss1")
    for key in sorted(stats):
        print(*key, *stats[key], sep="\t")


if __name__ == "__main__":
    main()
