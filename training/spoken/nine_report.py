#!/usr/bin/env python3
"""Compare two cold-start replays. No text, codes or per-input identifiers in the report."""
import argparse
import csv
import re
from collections import Counter, defaultdict
from pathlib import Path


def read(path):
    with path.open(encoding="utf-8") as f:
        yield from csv.reader(f, delimiter="\t", quoting=csv.QUOTE_NONE)


T9 = str.maketrans(
    "abcdefghijklmnopqrstuvwxyz", (Path(__file__).resolve().parents[2] / "prediction/t9.txt").read_text("ascii").strip()
)


def full_spellings(lexicon):
    # Compute reachability independently of the two production decoders.
    syllables = {s.translate(T9) for _, spelling, *_ in read(lexicon) for s in spelling.split()}
    longest = max(map(len, syllables))

    def accepts(code):
        reach = {0}
        for start in range(len(code)):
            if start in reach:
                for end in range(start + 1, min(start + longest, len(code)) + 1):
                    if code[start:end] in syllables:
                        reach.add(end)
        return len(code) in reach

    return accepts


def summarize(cases, before, after, accepts):
    counts = defaultdict(Counter)
    seen = set()
    targets = defaultdict(set)
    occurrences = Counter()
    for _, task, _, raw, text in read(cases):
        if task == "t9_initial":
            digits = raw.translate(T9)
            targets[digits].add(text)
            occurrences[digits] += 1
    for i, (case, old, new) in enumerate(zip(read(cases), read(before), read(after), strict=True), 1):
        if len(case) != 5 or not (len(old) == len(new) == 9 and case[:2] == old[:2] == new[:2]):
            raise ValueError(f"{cases.name}:{i} invalid outcomes or order")
        source, task, context, raw, text = case
        mixed = cases.name.endswith("-blends.tsv") and task in ("t9_tail", "t9_blend") and len(raw) > len(text)
        code = raw.translate(T9)
        unlocked = not context and (task == "t9_initial" or mixed) and re.fullmatch("[2-9]{3,24}", code)
        groups = ["all"]
        if unlocked and accepts(code):
            groups.append("also-full")
            unlocked = False
        if unlocked and len(set(code)) == 1:
            groups.append("repeated-key")
            unlocked = False
        if not unlocked and old != new:
            raise ValueError(f"{cases.name}:{i} unexpected change in {source}/{task} ({groups[-1]})")
        if task == "t9_initial":
            if occurrences[code] == 1:
                groups.append("single-occurrence")
            if len(targets[code]) > 1:
                groups.append("multiple-targets")
            n = len(text)
            if len(raw) != n:
                raise ValueError("expected one initial per character")
            if 3 <= n <= 6:
                groups.extend((str(n), "3-6"))
                if n >= 5:
                    groups.append("5-6")
            elif 7 <= n <= 24:
                groups.extend(("7-10" if n <= 10 else "11-16" if n <= 16 else "17-24", "7-24"))
            groups.append("source/" + re.sub(r"-(?:\d\d-\d\d|short|long)$", "", source))
            if tuple(case) not in seen:
                groups.append("distinct")
                seen.add(tuple(case))
        for group in groups:
            row = counts[task, group]
            row["n"] += 1
            row["chars"] += len(text)
            for side, fields in (("old", old), ("new", new)):
                rank, shown, edits, width, exact = map(int, fields[2:7])
                if not (0 <= rank <= 5 and shown in (0, 1) and rank == (exact if exact <= 5 else 0)):
                    raise ValueError(f"{cases.name}:{i} inconsistent ranks")
                for k in (1, 3, 5):
                    row[f"{side}@{k}"] += 0 < rank <= k
                row[f"{side}_any"] += exact > 0
                row[f"{side}_empty"] += not shown
                row[f"{side}_no_length"] += width == 0
                row[f"{side}_edits"] += edits
            for k in (1, 5):
                hit = 0 < int(old[2]) <= k
                now = 0 < int(new[2]) <= k
                row[f"gain@{k}"] += now and not hit
                row[f"loss@{k}"] += hit and not now
            row["first_changed"] += old[7] != new[7]
            row["final_changed"] += old[8] != new[8]
    return counts


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("cases", type=Path)
    cli.add_argument("results", type=Path)
    cli.add_argument("before")
    cli.add_argument("after")
    cli.add_argument("sets", nargs="+")
    cli.add_argument("--lexicon", type=Path, default=Path(__file__).resolve().parents[2] / "data/lexicon.tsv")
    args = cli.parse_args()
    accepts = full_spellings(args.lexicon)
    cols = [tag + kind for tag in ("old", "new") for kind in
            ("@1", "@3", "@5", "_any", "_empty", "_no_length", "_edits")]
    cols = ["n", "chars", *cols, "gain@1", "loss@1", "gain@5", "loss@5", "first_changed", "final_changed"]
    print("set", "task", "group", *cols, sep="\t")
    for name in args.sets:
        before = args.results / f"{args.before}-{name}.tsv"
        after = args.results / f"{args.after}-{name}.tsv"
        data = summarize(args.cases / f"{name}.tsv", before, after, accepts)
        for (task, group), row in sorted(data.items()):
            print(name, task, group, *(row[col] for col in cols), sep="\t")


if __name__ == "__main__":
    main()
