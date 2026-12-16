#!/usr/bin/env python3
"""Audit an independent lexicon rebuild against two signed language catalogs."""
from __future__ import annotations

import argparse
from collections import Counter
from pathlib import Path

from adapt_lexicon import CORE, LIMIT, SOURCE, check, continuations, parse_words, rules, save, terms, unpack
from catalog import public_der, upgrade, verify


def links(words, raw):
    # Compare by both spelling and reading. A kanji surface may have several readings.
    units = [("", "", 0), None] + words
    result = Counter()
    for line in raw.decode().splitlines():
        a, b, n = line.split("\t")
        x, y = units[int(a.lstrip("@"))], units[int(b)]
        result[a.startswith("@"), x[0].lower(), x[1], y[0].lower(), y[1], int(n)] += 1
    return result


def audit(code, base, new, folder=SOURCE):
    for name in ("words.bin", "keys.bin", "emoji.tsv", "alphabet.txt", "layout.tsv"):
        check(base[name] == new[name], f"{code}: changed {name}")
    check(new["NOTICE.txt"].startswith(base["NOTICE.txt"]), f"{code}: lost attribution")
    old, words = [parse_words(p["words.tsv"]) for p in (base, new)]
    check(words[:CORE] == old[:CORE], f"{code}: model IDs changed")
    dropped = {w for w, _, _ in rules(folder, "retire.tsv", 4, code)}
    renamed = dict(rules(folder, "display.tsv", 3, code))
    kept = Counter((renamed.get(w, w), r, n) for w, r, n in old if w not in dropped)
    check(not kept - Counter(words), f"{code}: accidental loss or reweighting")
    additions = Counter(words) - kept
    existing = {w.lower() for w, r, n in old}
    expected = {(t.word, t.reading) for t in terms(folder, code) if t.word.lower() not in existing}
    check(Counter((w, r) for w, r, n in additions.elements()) == Counter(expected), f"{code}: delta")
    check(len(words) == min(LIMIT, len(old) + len(expected)), f"{code}: length")
    baseline = links(old, base["pairs.tsv"])
    updated = links(words, new["pairs.tsv"])
    check(not baseline - updated, f"{code}: lost original continuations")
    added = updated - baseline
    pairs = Counter((hint, a, b, n) for hint, a, _, b, _, n in added.elements())
    target = Counter()
    for a, b, n in continuations(folder, code):
        target[True, a.lower(), b.lower(), n] += 1
        if a.lower() not in existing:
            target[False, a.lower(), b.lower(), max(1, n // 4)] += 1
    check(pairs == target, f"{code}: wrong new continuation")
    return (code, CORE, sum(baseline.values()), sum(added.values()), len(expected), len(dropped),
            len(renamed), len(words))


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("previous", type=Path)
    p.add_argument("current", type=Path)
    p.add_argument("--pub", required=True, type=Path)
    p.add_argument("--output", type=Path, required=True)
    args = p.parse_args()
    public = public_der(args.pub)
    old = verify(args.previous, public, allow_expired=True)
    new = verify(args.current, public)
    upgrade(old, new)
    previous = {entry["code"]: entry for entry in old["packs"]}
    check(set(previous) == {entry["code"] for entry in new["packs"]}, "language list changed")
    report = [("code", "fixed_ids", "preserved_pairs", "added_links", "new_words", "retired",
               "display", "total_words")]
    for item in new["packs"]:
        code = item["code"]
        base = previous[code]
        check(base["minApp"] == item["minApp"] == 59, "incompatible release")
        before = unpack((args.previous / (base["sha256"] + ".plp")).read_bytes(), base)
        after = unpack((args.current / (item["sha256"] + ".plp")).read_bytes(), item)
        report.append(audit(code, before, after))
    save(args.output, report)
    print(args.output.read_text(), end="")


if __name__ == "__main__":
    main()
