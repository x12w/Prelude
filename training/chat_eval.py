#!/usr/bin/env python3
"""Build test-only daily conversation tasks for android/jvmtest/compare.sh.

Dependencies: jieba==0.42.1 and pypinyin==0.55.0. Keep both corpus and outputs
outside the source tree. Do not distribute messages or use them for training.
"""
import argparse
import collections
import gzip
import hashlib
import json
from pathlib import Path
import re
import urllib.request

import jieba
from pypinyin import lazy_pinyin

REV = "5bd582fa28cd7143f2f9c852e08e23089d677c44"
BASE = f"https://huggingface.co/datasets/silver/lccc/resolve/{REV}/lccc_base_"
SHA = {"valid": "5cc27e7ac3447c5a31386178f82ff01cab56e27827445ef8d429809301491759",
       "test": "cf8757587bdb8f360cc94fc38baadf9e185bad65a26155527a8430c048676016"}
# Pairs on the same QWERTY row. Vowels and consonants are both eligible.
ROWS = ("qwertyuiop", "asdfghjkl", "zxcvbnm")
RETRO = ("zh", "ch", "sh")


def digest(text):
    return hashlib.sha256(text.encode()).digest()


def get_dialogues(args):
    path = args.cache / (args.split + ".gz")
    if args.fetch and not path.exists():
        with urllib.request.urlopen(BASE + args.split + ".jsonl.gz", timeout=90) as reply:
            raw = reply.read(4 << 20)
        if hashlib.sha256(raw).hexdigest() != SHA[args.split]:
            raise ValueError("Unexpected LCCC archive")
        path.write_bytes(raw)
    if hashlib.sha256(path.read_bytes()).hexdigest() != SHA[args.split]:
        raise ValueError("Unexpected LCCC archive")
    with gzip.open(path, "rt", encoding="utf-8") as fp:
        return [json.loads(line) for line in fp]


def eligible(text):
    if not re.fullmatch(r"[一-鿿]{2,5}", text):
        return None
    py = lazy_pinyin(text)
    if len(py) == len(text) and all(re.fullmatch("[bpmfdtnlgkhjqxzcsrwy][a-z]+", s) for s in py):
        return py
    return None


def sample(dialogues, limit):
    """Sample turns before querying the IME. Repeated words count, identical turns do not."""
    taken = collections.Counter()
    turns = {line.replace(" ", "") for dialog in dialogues for line in dialog}
    for t in sorted(turns, key=digest):
        if len(t) > 60 or re.search(r"[a-zA-Z0-9@]|身份证|电话|密码|邮箱|地址|微信|账号|账户", t):
            continue
        sentence = re.match(r"[一-鿿]{2,}", t)
        if not sentence:
            continue
        text = sentence.group()
        tokenized = list(jieba.cut(text, HMM=False))
        seed = digest(t)
        if taken["start"] < limit:
            word = tokenized[0]
            parts = eligible(word)
            if parts:
                yield "start", "", word, parts, seed
                taken["start"] += 1
        if taken["short"] < limit and text == t.rstrip("。？！!?~～…，,") and len(text) <= 5:
            parts = eligible(text)
            if parts and len(tokenized) > 1:
                yield "short", "", text, parts, seed
                taken["short"] += 1
        if taken["inside"] < limit:
            candidates = []
            i = 0
            for word in tokenized:
                if i and len(word) >= 2:
                    py = eligible(word)
                    if py:
                        candidates.append((text[max(0, i-10):i], word, py))
                i += len(word)
            if candidates:
                yield "inside", *candidates[seed[8] % len(candidates)], seed
                taken["inside"] += 1
        if min(taken[k] for k in ("short", "inside", "start")) >= limit:
            break


def inputs(group, parts, seed):
    raw = "".join(parts)
    initials = "".join(x[0] for x in parts)
    yield "initials", initials
    yield "full", raw
    if group == "short":
        return
    yield "mixed", initials[:-1] + parts[-1]
    onset = 2 if parts[-1].startswith(RETRO) else 1
    if len(parts[-1]) > onset+1:
        yield "tail", raw[:-1]
        yield "mixed_tail", initials[:-1] + parts[-1][:-1]
    shifts = [i for i in range(len(raw)-1) if raw[i] != raw[i+1]]
    if shifts:
        i = shifts[seed[0] % len(shifts)]
        yield "swap", raw[:i] + raw[i+1] + raw[i] + raw[i+2:]
    j = 1 + seed[1] % (len(raw)-2)
    yield "miss", raw[:j] + raw[j+1:]
    k = seed[2] % len(raw)
    yield "repeat", raw[:k] + raw[k] + raw[k:]
    n = seed[3] % len(raw)
    row = next(row for row in ROWS if raw[n] in row)
    pos = row.index(raw[n])
    step = 1 if pos == 0 or (pos+1 < len(row) and seed[4] % 2) else -1
    yield "neighbor", raw[:n] + row[pos+step] + raw[n+1:]
    if group == "start":
        yield "t9", raw


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--fetch", action="store_true")
    parser.add_argument("--split", choices=list(SHA), default="valid")
    parser.add_argument("--limit", type=int, default=1200)
    args = parser.parse_args()
    if args.limit < 1:
        parser.error("limit must be positive")
    args.cache.mkdir(parents=True, exist_ok=True)
    jieba.dt.tmp_dir = str(args.cache.resolve())
    counts = collections.Counter()
    distinct = collections.defaultdict(set)
    dialogs = get_dialogues(args)
    with args.out.open("w", encoding="utf8") as file:
        for group, context, target, syllables, seed in sample(dialogs, args.limit):
            distinct[group].add(target)
            counts[group] += 1
            for kind, code in inputs(group, syllables, seed):
                print(group, kind, context, code, target, sep="\t", file=file)
    print(args.split, len(dialogs), "dialogues", dict(counts), "unique words",
          {k: len(v) for k, v in distinct.items()}, hashlib.sha256(args.out.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
