#!/usr/bin/env python3
"""Binned continuation support for existing dictionary words, never message text."""
import argparse
from collections import Counter, defaultdict
import gzip
import itertools
import json
from pathlib import Path
import re

import jieba
from chat_prior import verify, TRAIN, LEXICON, EXCLUDE, CHINESE, word_hash


def transitions(turns, ids):
    pairs = set()
    for turn in turns:
        turn = turn.replace(" ", "")
        if len(turn) > 60 or EXCLUDE.search(turn):
            continue
        for clause in CHINESE.findall(turn):
            start = 0
            for word in jieba.cut(clause, HMM=False):
                dest = ids.get(word)
                if dest is not None:
                    if start == 0:
                        pairs.add((-1, dest))
                    else:
                        for n in range(1, min(3, start)+1):
                            source = ids.get(clause[start-n:start])
                            if source is not None:
                                pairs.add((source, dest))
                start += len(word)
    return pairs


def main(args):
    lex, corpus = args.data / "lexicon.tsv", args.cache / "train.gz"
    verify(lex, LEXICON)
    verify(corpus, TRAIN)
    jieba.dt.tmp_dir = str(args.cache.resolve())
    words, ids, support = [], {}, Counter()
    for line in lex.read_text(encoding="utf-8").splitlines():
        word, py, _ = line.split("\t")
        if re.fullmatch("[a-z ]+", py):
            if len(word) <= 4 and re.fullmatch("[一-鿿]+", word) and not EXCLUDE.search(word):
                ids.setdefault(word, len(words))
            words.append(word)
    with gzip.open(corpus, "rt", encoding="utf-8") as f:
        for i, line in enumerate(itertools.islice(f, args.dialogues)):
            support.update(transitions(json.loads(line), ids))
            if (i+1) % 100000 == 0:
                print("dialogues", i+1, flush=True)
    groups = defaultdict(list)
    for (source, dest), count in support.items():
        if count >= 32:
            groups[source].append((-count, dest))
    rows = []
    for source, values in sorted(groups.items()):
        # Preserve both classes. Single characters would otherwise take most slots.
        used = Counter()
        for negcount, dest in sorted(values):
            multi = len(words[dest]) > 1
            if used[multi] >= (32 if source == -1 else 10):
                continue
            used[multi] += 1
            a = 0 if source == -1 else word_hash(words[source])
            rows.append(f"{source}\t{a}\t{dest}\t{word_hash(words[dest])}\t{(-negcount).bit_length()}")
    args.out.write_text(f"PreludeLinks1\t{len(words)}\t{len(rows)}\n" + "\n".join(rows)+"\n", encoding="ascii")
    print(f"buckets={len(groups)} links={len(rows)}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--data", type=Path, required=True)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--dialogues", type=int, default=600000)
    main(ap.parse_args())
