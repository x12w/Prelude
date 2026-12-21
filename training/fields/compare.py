#!/usr/bin/env python3
"""Compare paired PredictionEval or native-eval outcomes without printing any input text."""
import argparse
from collections import Counter, defaultdict
from hashlib import sha256
from pathlib import Path
import re

LIMITS = (1, 3, 5)


def compare(baseline, current, group="both"):
    totals = defaultdict(Counter)
    with baseline.open(encoding="utf-8") as left, current.open(encoding="utf-8") as right:
        for num, (a, b) in enumerate(zip(left, right, strict=True), start=1):
            before, after = a.split(), b.split()
            if len(before) < 3 or len(after) < 3 or before[:2] != after[:2]:
                raise ValueError(f"changed order at line {num}")
            dataset, task = before[:2]
            key = (dataset if group in ("both", "data") else "*",
                   task if group in ("both", "task") else "*")
            counts = totals[key]
            counts["n"] += 1
            x, y = int(before[2]), int(after[2])
            if not (0 <= x <= max(LIMITS) and 0 <= y <= max(LIMITS)):
                raise ValueError(f"invalid top-five rank at line {num}")
            for k in LIMITS:
                old = 0 < x <= k
                new = 0 < y <= k
                counts[k, "base"] += old
                counts[k, "new"] += new
                counts[k, "added"] += new and not old
                counts[k, "lost"] += old and not new
    if not totals:
        raise ValueError("empty replay")
    return totals


def suite(directory, pins):
    """Validate row identity against the fixed inputs and emit only aggregate counts."""
    metrics = ("base", "new", "added", "lost")
    columns = [(k, metric) for k in LIMITS for metric in metrics]
    yield "platform", "replay", "data", "task", "n", *(f"top{k}_{m}" for k, m in columns)
    for line in pins.read_text(encoding="utf-8").splitlines():
        digest, name = line.split()
        if not re.fullmatch(r"[a-z-]+\.tsv", name):
            raise ValueError("invalid suite file")
        source = directory / name
        if sha256(source.read_bytes()).hexdigest() != digest:
            raise ValueError(f"unexpected cases for {name}")
        replay = source.stem
        labels = []
        with source.open(encoding="utf-8") as f:
            for row in f:
                dataset, task, _, code, target = row.rstrip("\n").split("\t")
                if not target or not re.fullmatch(r"[a-z0-9_-]+", dataset + task):
                    raise ValueError(f"invalid input labels for {name}")
                numeric = task.startswith("t9") or code[:1].isdigit()
                labels.append((dataset, task, numeric))
        for platform, prefix in (("android", ""), ("desktop", "d-"), ("mobile", "m-")):
            old, new = (directory / f"{prefix}{version}-{replay}.ranks" for version in ("base", "final"))
            expected = ([a, b] for a, b, numeric in labels if not numeric or platform != "desktop")
            with old.open(encoding="utf-8") as f:
                for i, (label, row) in enumerate(zip(expected, f, strict=True), 1):
                    if row.split()[:2] != label:
                        raise ValueError(f"wrong {platform} labels for {name} at row {i}")
            for key, counts in sorted(compare(old, new).items()):
                yield platform, replay, *key, counts["n"], *(counts[c] for c in columns)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("baseline", type=Path, nargs="?")
    cli.add_argument("current", type=Path, nargs="?")
    cli.add_argument("--suite", type=Path, help="reproduce the multi-platform report in a fixed case directory")
    cli.add_argument("--group", choices=("both", "data", "task", "all"), default="both")
    args = cli.parse_args()
    if args.suite is not None:
        if args.baseline or args.current or args.group != "both":
            cli.error("--suite takes a single directory and uses the published grouping")
        pins = Path(__file__).resolve().parents[2] / "docs/fields-cases.sha256"
        for row in list(suite(args.suite, pins)):
            print(*row, sep="\t")
        return
    if not args.baseline or not args.current:
        cli.error("expected two replay files or --suite DIRECTORY")
    metrics = ("base", "new", "added", "lost")
    columns = [(k, metric) for k in LIMITS for metric in metrics]
    print("data", "task", "n", *(f"top{k}_{m}" for k, m in columns), sep="\t")
    for key, counts in compare(args.baseline, args.current, args.group).items():
        print(*key, counts["n"], *(counts[c] for c in columns), sep="\t")


if __name__ == "__main__":
    main()
