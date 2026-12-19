#!/usr/bin/env python3
"""Build local-only short conversational replays. Never used by the trainer."""

import argparse
from collections import Counter, defaultdict
import csv
from hashlib import sha256
from pathlib import Path
import re
import sys

from pypinyin import lazy_pinyin

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE.parent / "daily"))
from cold_cases import utterances
from mandarin import NOISE, PRIVATE


def variants(word, reading=None):
    py = reading.split() if reading else lazy_pinyin(word)
    if len(py) != len(word) or not all(re.fullmatch("[a-z]+", s) for s in py):
        return
    full = "".join(py)
    initials = "".join(s[0] for s in py)
    yield "full", "", full, word
    yield "initial", "", initials, word
    yield "mixed", "", "".join(py[:-1]) + initials[-1], word
    yield "t9", "", full, word
    yield "t9_initial", "", initials, word
    if len(word) >= 4:
        yield "next", word[:-2], "", word[-2:]


def topics():
    # Sample by editorial scene before looking at ranks. Keep the lexicographer's
    # reading. Never count alternate regional readings as two separate successes.
    excluded = set()
    for path in ("phrases.txt", "checks.txt"):
        for line in (HERE / path).read_text(encoding="utf-8").splitlines():
            if line and not line.startswith("#"):
                excluded.update(line.split()[1:])
    candidates = defaultdict(set)
    memes = set()
    for folder in ("domains", "locale_domains"):
        with (HERE.parent / "words" / folder / "terms.tsv").open(encoding="utf-8") as f:
            for r in csv.DictReader(f, delimiter="	"):
                if folder == "locale_domains":
                    if not r["id"].startswith("zh-") or r["type"] != "word":
                        continue
                    word, reading = r["term"], r["reading"]
                else:
                    word, reading = r["word"], r["pinyin"]
                if word in excluded:
                    continue
                if "梗" in r["scene"]:
                    memes.add(word)
                elif r["scene"] not in ("交流", "聊天", "口语", "招呼", "语气", "吐槽", "排位吐槽"):
                    continue
                candidates[word].add(reading)
    return sorted(("meme" if word in memes else "conversation", word, next(iter(readings)))
                  for word, readings in candidates.items() if len(readings) == 1)


def write(dest, items):
    counts = Counter()
    with dest.open("w", encoding="utf-8") as f:
        for name, word, *reading in items:
            for task, context, code, target in variants(word, *reading):
                print(name, task, context, code, target, sep="\t", file=f)
                counts[task] += 1
    print(dest.name, len(items), dict(counts), sha256(dest.read_bytes()).hexdigest())


def create(raw, work, output):
    output.mkdir(parents=True, exist_ok=True)
    # Keep repeated replies to reflect actual frequency. Also output distinct
    # cases for a separate metric so a common greeting cannot mask regressions.
    for split in ("valid", "test"):
        items = []
        for source, msg in utterances(raw, work, split):
            if PRIVATE.search(msg) or NOISE.search(msg) or re.search("我叫|名字叫|手机号|身份证号", msg):
                continue
            word = re.split(r"[，。？、；,.;？！!?…]", msg, maxsplit=1)[0]
            if re.fullmatch("[一-鿿]{3,6}", word):
                items.append((source, word))
        write(output / (split + "-chat.tsv"), items)
        write(output / (split + "-distinct.tsv"), list(dict.fromkeys(items)))
    authored = []
    for line in (HERE / "checks.txt").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            key, *words = line.split()
            authored.extend((key, w) for w in words)
    write(output / "checks.tsv", authored)
    write(output / "topics.tsv", topics())


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("output", type=Path)
    p.add_argument("--raw", type=Path, default=ROOT / "data/daily/raw")
    p.add_argument("--work", type=Path, default=ROOT / "data/daily/out/zh")
    args = p.parse_args()
    create(args.raw, args.work, args.output)
