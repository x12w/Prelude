#!/usr/bin/env python3
"""Compare per-query rank files from PredictionEval without publishing any input strings."""
import argparse
from collections import defaultdict
from pathlib import Path


def read(path):
    return [tuple(line.split("\t")) for line in path.read_text(encoding="utf-8").splitlines()]


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ("dev", "test", "data", "before", "after", "out"):
        p.add_argument("--" + name, type=Path, required=True)
    args = p.parse_args()
    development = set(read(args.dev))
    test, before, after = map(read, (args.test, args.before, args.after))
    if len(test) != len(before) or len(test) != len(after):
        raise ValueError("rank file lengths must match the fixed test set")
    corpus = set((args.data / "corpus.txt").read_text(encoding="utf-8").splitlines())
    # EvalJvm's separate compatibility run reuses 300 study items from the same review pool.
    # Only Review samples use that exclusion. Standalone chat runs do not
    # require a copy of the unrelated review corpus.
    legacy_prefixes = set()
    if any(sample[0] == "Review" for sample in test):
        items = [row[2] for row in read(args.data / "test.tsv") if len(row) == 4 and 4 <= len(row[2]) <= 12]
        legacy = items[::max(1, len(items) // 300)][:300]
        legacy_prefixes = {s[:i] for s in legacy for i in range(1, len(s)+1)}
    groups = defaultdict(lambda: [0]*6)
    for i, (sample, old, new) in enumerate(zip(test, before, after)):
        if sample[:2] != old[:2] or sample[:2] != new[:2] or len(sample) != 5:
            raise ValueError(f"mismatched sample at row {i+1}")
        source, task, ctx, code, target = sample
        ranks = (int(old[2]), int(new[2]))
        if not all(0 <= rank <= 5 for rank in ranks):
            raise ValueError("ranks are 1..5 or 0 for missed")
        # Start tasks intentionally repeat common words without any context.
        scopes = ["all"]
        if task != "start" and sample not in development and ctx + target not in corpus:
            if source != "Review" or ctx + target not in legacy_prefixes:
                scopes.append("filtered")
        for scope in scopes:
            for k in (1, 3, 5):
                x, y = [0 < rank <= k for rank in ranks]
                stats = groups[scope, task, k]
                stats[0] += 1
                stats[1] += x
                stats[2] += y
                stats[3] += y and not x
                stats[4] += x and not y
                stats[5] += x and y
    lines = ["scope\ttask\tk\tn\tbefore\tafter\tgained\tlost\tboth"]
    for key in sorted(groups):
        lines.append("\t".join(map(str, (*key, *groups[key]))))
    args.out.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
