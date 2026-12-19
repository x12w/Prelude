#!/usr/bin/env python3
"""Paired replay summary. Only aggregated results are published."""

import argparse
from collections import defaultdict
from pathlib import Path


def pairs(cases, before, after, by_source=False, distinct=False):
    groups, seen = defaultdict(lambda: [0] * 14), set()
    for case, prev, new in zip(cases, before, after, strict=True):
        name, task, ctx, raw, target = case.rstrip("\n").split("\t")
        if distinct and case in seen:
            continue
        seen.add(case)
        row = groups[(name if by_source else "all", task)]
        row[0] += 1
        row[1] += len(target)
        for offset, result in ((2, prev), (7, new)):
            label, mode, rank, shown, edits = result.strip().split("\t")
            if (name, task) != (label, mode):
                raise ValueError("replay order changed")
            row[offset] += int(shown)
            row[offset + 1] += int(rank) == 1
            row[offset + 2] += 0 < int(rank) <= 3
            row[offset + 3] += 0 < int(rank) <= 5
            row[offset + 4] += int(edits)
        one, two = prev.split("\t")[2] == "1", new.split("\t")[2] == "1"
        row[12] += not one and two
        row[13] += one and not two
    return groups


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("cases", type=Path)
    p.add_argument("before", type=Path)
    p.add_argument("after", type=Path)
    p.add_argument("--by-source", action="store_true")
    p.add_argument("--distinct", action="store_true")
    args = p.parse_args()
    with args.cases.open() as cases, args.before.open() as old, args.after.open() as new:
        rows = pairs(cases, old, new, args.by_source, args.distinct)
    print(
        "set\ttask\tn\tchars\tshown0\tone0\tthree0\tfive0\tedits0\tshown\tone\tthree\tfive\tedits\twins\tlosses"
    )
    for key, values in rows.items():
        print(*key, *values, sep="\t")
