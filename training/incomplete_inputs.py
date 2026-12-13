#!/usr/bin/env python3
"""Generate synthetic typing tasks from the pinned CC0 corpus. No editor or personal data."""
import argparse
import collections
import hashlib
import re
from pathlib import Path

from build_open_corpus import load_lexicon, segment

CORPUS = "3c0d5d382017c0fe7f0e0a659fdf56c489f23272ee4cffc6774ee7ff4f12bb6e"
LEXICON = "bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c"
HELD_OUT = "01e645afd58170d6ba8399cf2fa4d0b0269e78a6b803366dd219a7defe5af446"
ONSET = re.compile("[bpmfdtnlgkhjqxzcsrwy][a-z]+")
RETRO = ("zh", "ch", "sh")


def digest(text):
    return hashlib.sha256(text.encode("utf-8")).digest()


def checked(file, sha):
    if hashlib.sha256(file.read_bytes()).hexdigest() != sha:
        raise ValueError(f"expected the original CC0 training inputs, check {file}")
    return file


def spell(parts, seed):
    """Sample the typing style without consulting a decoder or its candidates."""
    full = "".join(parts)
    first = [s[0] if ONSET.fullmatch(s) else s for s in parts]
    onsets = [s[:2] if s.startswith(RETRO) else f for s, f in zip(parts, first)]
    if len(parts) == 1:
        # A prefix of one syllable can be mistaken for two initials.
        if len(full) < 3:
            return "full", full
        return "single", full[:2 + seed[1] % (len(full)-2)]
    r = seed[0] % 100
    if r < 23:
        return "initials", "".join(first)
    if r < 34:
        return "retroflex", "".join(onsets)
    if r < 39:
        return "separated", "'".join(first)
    if r < 55:
        return "full_first", parts[0] + "".join(first[1:])
    if r < 71:
        return "full_last", "".join(first[:-1]) + parts[-1]
    if r < 81:
        return "mixed", "".join((s, f, o)[h % 3] for s, f, o, h in zip(parts, first, onsets, seed[2:]))
    if r < 91 and len(parts[-1]) > len(onsets[-1])+1:
        n = seed[1] % (len(parts[-1])-len(onsets[-1])-1) + len(onsets[-1])+1
        if r < 85:
            return "mixed_tail", "".join(first[:-1]) + parts[-1][:n]
        return "tail", "".join(parts[:-1]) + parts[-1][:n]
    if r >= 94 and len(full) > 3:
        # Negative routing examples. Adjacent transpositions are not omissions.
        k = seed[1] % (len(full)-1)
        if full[k] != full[k+1]:
            return "edit", full[:k] + full[k+1] + full[k] + full[k+2:]
    return "full", full


def readings(path):
    lookup = {}
    for row in path.read_text(encoding="utf-8").splitlines():
        word, pronunciation, freq = row.split("\t")[:3]
        parts = pronunciation.split()
        if len(parts) == len(word) and all(re.fullmatch("[a-z]+", p) for p in parts):
            if word not in lookup or lookup[word][0] < int(freq):
                lookup[word] = int(freq), parts
    return {w: r[1] for w, r in lookup.items()}


def samples(sentences, lexicon):
    lp, width = load_lexicon(lexicon)
    lex = readings(lexicon)
    for sentence in sentences:
        words = segment(sentence, lp, width)
        context = ""
        for i, word in enumerate(words):
            seed = digest(context + "\t" + word + "\t" + sentence)
            pair = i+1 < len(words) and seed[24] < (58 if len(word) == 1 else 32)
            target = words[i:i+1+pair]
            if all(w in lex for w in target) and (pair or len(word) > 1 or seed[25] < 15):
                parts = sum((lex[w] for w in target), [])
                if 1 <= len(parts) <= 6:
                    kind, code = spell(parts, seed)
                    if code == "".join(parts):
                        kind = "full"
                    if len(code) >= 2:
                        yield kind, context[-10:], code, "".join(target)
            context += word


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--data", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--limit", type=int, default=32000)
    ap.add_argument("--held-out", type=Path, metavar="TRAIN_TSV",
                    help="Build evaluation cases, excluding identical training examples")
    args = ap.parse_args()
    lexicon = checked(args.data / "lexicon.tsv", LEXICON)
    if args.held_out:
        source = checked(args.data / "open_test.tsv", HELD_OUT)
        sentences = [r.split("\t")[2] for r in source.read_text(encoding="utf-8").splitlines()]
        split = "cc0-test"
    else:
        path = checked(args.data / "corpus.txt", CORPUS)
        sentences = path.read_text(encoding="utf-8").splitlines()
        split = "cc0-train"
    if args.limit < 1:
        ap.error("--limit must be positive")
    seen = set()
    if args.held_out:
        for line in args.held_out.read_text(encoding="utf-8").splitlines():
            source, _, context, code, word = line.split("\t")
            if source != "cc0-train":
                ap.error("expected training samples for deduplication")
            seen.add((context, code, word))
    rows = []
    for row in sorted(set(samples(sentences, lexicon)), key=lambda t: digest("\t".join(t))):
        if row[1:] in seen:
            continue
        seen.add(row[1:])
        rows.append(row)
        if len(rows) == args.limit:
            break
    with args.out.open("w", encoding="utf-8") as f:
        for row in rows:
            print(split, *row, sep="\t", file=f)
    print(split, len(rows), hashlib.sha256(args.out.read_bytes()).hexdigest())
    print(dict(collections.Counter(x[0] for x in rows)))


if __name__ == "__main__":
    main()
