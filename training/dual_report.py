#!/usr/bin/env python3
"""Merge chat.sh and dual.sh candidate counts, excluding machine-dependent timings."""
import argparse
import csv
from pathlib import Path
import sys


def read(path):
    counts = {}
    with path.open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream, delimiter="\t"):
            key = row["data"], row["task"]
            n, first, three, five, shown = (
                int(row[name]) for name in ("n", "top1", "top3", "top5", "shown"))
            if key in counts or not (n >= shown >= five >= three >= first >= 0):
                raise ValueError(f"{path}: invalid or duplicate task {key}")
            counts[key] = n, first, three, five
    if not counts:
        raise ValueError(f"{path}: no tasks")
    return counts


def compare(group, before, after):
    if before.keys() != after.keys():
        raise ValueError(f"{group}: task names differ")
    for key, old in before.items():
        new = after[key]
        if old[0] != new[0]:
            raise ValueError(f"{group}: different sample counts for {key}")
        yield (group, *key, old[0], old[1], new[1], old[2], new[2], old[3], new[3])


def report(chat, dual):
    rows = []
    for group in ("chat", "dual", "nine", "classics", "formal"):
        directory = chat if group == "chat" else dual
        prefix = "" if group == "chat" else group + "-"
        old, new = (read(directory / f"{prefix}{side}.tsv") for side in ("before", "after"))
        rows.extend(compare(group, old, new))
    writer = csv.writer(sys.stdout, delimiter="\t", lineterminator="\n")
    writer.writerow(("suite", "data", "task", "n", "before1", "after1",
                     "before3", "after3", "before5", "after5"))
    writer.writerows(rows)


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--chat", required=True, type=Path, help="output directory from chat.sh")
    ap.add_argument("--dual", required=True, type=Path, help="output directory from dual.sh")
    args = ap.parse_args()
    report(args.chat, args.dual)
