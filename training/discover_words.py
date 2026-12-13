#!/usr/bin/env python3
"""Suggest terms from approved public/domain plain text. Never installs or approves a word.

Use the output as a working source file. Its new suggestions start commented out.
Uncomment reviewed words, then pass the edited source to build_prediction.py refresh.
"""
import argparse
from collections import Counter, defaultdict
from math import log2
from pathlib import Path
import re

from build_prediction import ROOT, SYLLABLES, body_for, pronounce

HAN = re.compile("[一-鿿]+")
BLOCKED = re.compile((ROOT / "exclusions.txt").read_text(encoding="utf8").strip() +
                     r"|[零一二三四五六七八九两兩幺壹贰叁肆伍陆柒捌玖]{3,}|(.)\1\1")
BOUNDARY = set("的了着过在把和与及被或而也为从是于来就将这那有其不都个对很又向并等他你我它她该")
# Avoid gluing a subject to a predicate or keeping a trailing word fragment.
# This deliberately trades recall for a shorter human review queue.
CLAUSE = re.compile(r"是|的|为|属于|以及|其中|包括|之一|还有|没有|曾经|曾任|^曾|[第驻至仍于为由向]$|[上中内外时里]$|(..)\1")
MAX_CHARS = 1_500_000


def segments(files, convert=str):
    """Deduplicate normalized Han runs. Do not read structured records or binary data."""
    seen = set()
    total = 0
    for path in files:
        if path.suffix.lower() != ".txt":
            raise ValueError("only approved UTF-8 .txt domain material is supported")
        with path.open(encoding="utf-8-sig") as f:
            for line in f:
                if "\t" in line or "\0" in line:
                    raise ValueError("structured or binary data is not supported")
                for text in HAN.findall(convert(line)):
                    if not 3 <= len(text) <= 128 or text in seen or BLOCKED.search(text):
                        continue
                    total += len(text)
                    if total > MAX_CHARS:
                        raise ValueError("split the text into smaller batches (1.5 million Han characters each)")
                    seen.add(text)
    return sorted(seen)


def entropy(counts):
    total = sum(counts.values())
    return log2(total) - sum(n * log2(n) for n in counts.values()) / total


def discover(runs, known, minimum=5):
    """Require support in distinct runs, internal cohesion and varied boundaries."""
    if minimum < 3:
        raise ValueError("at least 3 distinct supporting segments required")
    frequency = Counter(c for run in runs for c in run)
    total = sum(frequency.values())
    last = {s for s, n in frequency.items() if n >= minimum}
    ranked = []
    for size in range(2, 9):
        if not last:
            break
        counts, support = Counter(), Counter()
        for run in runs:
            observed = set()
            for i in range(len(run) - size + 1):
                if run[i:i+size-1] not in last or run[i+1:i+size] not in last:
                    continue
                word = run[i:i+size]
                counts[word] += 1
                observed.add(word)
            support.update(observed)
        last = {w for w, n in support.items() if n >= minimum}
        frequency.update({w: counts[w] for w in last})
        unknown = {w for w in last - known if w[0] not in BOUNDARY and w[-1] not in BOUNDARY
                   and not CLAUSE.search(w)}
        if not unknown:
            continue
        left, right = defaultdict(Counter), defaultdict(Counter)
        for run in runs:
            for i in range(len(run) - size + 1):
                w = run[i:i+size]
                if w in unknown:
                    left[w][run[i-1] if i else "^"] += 1
                    right[w][run[i+size:i+size+1] or "$"] += 1
        for word in unknown:
            variety = min(entropy(left[word]), entropy(right[word]))
            if variety < .75:
                continue
            # Penalize arbitrary joins of two independently frequent words.
            product = max(frequency[word[:i]] * frequency[word[i:]] for i in range(1, size))
            cohesion = log2(total * counts[word] / product)
            if cohesion >= 2:
                score = log2(1 + support[word]) * min(variety, 3) * min(cohesion, 12)
                ranked.append((score, word, support[word]))
    return sorted(ranked, key=lambda r: (-r[0], r[1]))


def draft(base, ranked, limit=100, spelling=pronounce):
    if not 1 <= limit <= 5000:
        raise ValueError("limit must be in 1..5000")
    output = [base.rstrip(), "", "# 以下均未启用。核对词义、来源和读音后，仅删除要收录的词条行开头的 #。"]
    count = 0
    for _, word, support in ranked:
        py = spelling(word)
        if len(py.split()) != len(word) or set(py.split()) - SYLLABLES:
            continue
        output.extend([f"# 在 {support} 个不同片段中出现", f"# {word}\t{py}\t30"])
        count += 1
        if count == limit:
            break
    return "\n".join(output) + "\n", count


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("text", type=Path, nargs="+", help="approved UTF-8 public/domain text (.txt)")
    p.add_argument("--data", type=Path, required=True)
    p.add_argument("--current", type=Path, required=True, help="editable source for existing pack, e.g. extended.txt")
    p.add_argument("--out", type=Path, required=True, help="new review .txt, must not already exist")
    p.add_argument("--minimum", type=int, default=5)
    p.add_argument("--limit", type=int, default=100)
    p.add_argument("--traditional", action="store_true", help="convert traditional characters to simplified Chinese")
    args = p.parse_args()
    if args.out.suffix.lower() != ".txt":
        p.error("review draft must be a .txt file")
    convert = str
    if args.traditional:
        from opencc import OpenCC
        convert = OpenCC("t2s").convert
    existing = body_for(args.current).decode()
    known = {line.split("\t", 1)[0] for line in existing.splitlines()}
    for path in (args.data / "lexicon.tsv", ROOT / "words.tsv"):
        with path.open(encoding="utf8") as f:
            known.update(line.split("\t", 1)[0] for line in f)
    runs = segments(args.text, convert)
    ranked = discover(runs, known, args.minimum)
    # Preserve every current term and its reading. Old unapproved comments do not accumulate.
    contents, count = draft(existing, ranked, args.limit)
    with args.out.open("x", encoding="utf8") as out:
        out.write(contents)
    print(f"{len(runs)} segments, {count} suggestions, 0 automatically accepted")


if __name__ == "__main__":
    main()
