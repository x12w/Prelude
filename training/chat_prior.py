#!/usr/bin/env python3
"""Build binned priors for existing words and a closed grammar of replies.

Only the pinned LCCC-base *training* split is an input. The daily dialogue
benchmark uses the official validation and test splits and runs separately.
"""
import argparse
import collections
import gzip
import hashlib
import json
from pathlib import Path
import re
import urllib.request

import jieba  # 0.42.1, also used by chat_eval.py
from pypinyin import lazy_pinyin
from chat_patterns import combinations

URL = ("https://huggingface.co/datasets/silver/lccc/resolve/"
       "5bd582fa28cd7143f2f9c852e08e23089d677c44/lccc_base_train.jsonl.gz")
TRAIN = "2162e0ed923fba62329cabf7e1493fbe59248afc94a62508e4abdea61e624627"
LEXICON = "bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c"
DIALOGUES = 1500000
TOTAL = 6820506
LIMIT = 8192
EXCLUDE = re.compile(r"[0-9a-zA-Z@]|身份证|电话|密码|邮箱|地址|微信号|账号|账户|联系我|验证码|银行卡")
CHINESE = re.compile("[一-鿿]{2,}")


def verify(path, expected):
    sha = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            sha.update(block)
    if sha.hexdigest() != expected:
        raise ValueError(f"unexpected data in {path}")


def dictionary(path):
    verify(path, LEXICON)
    ids, readings = {}, {}
    total = 0
    for line in path.read_text(encoding="utf-8").splitlines():
        word, syllables, _ = line.split("\t")
        if re.fullmatch(r"[a-z ]+", syllables):
            if 1 <= len(word) <= 5:
                readings.setdefault((word, syllables), total)
            if 2 <= len(word) <= 5 and CHINESE.fullmatch(word):
                ids.setdefault(word, total)
            total += 1
    return total, ids, readings


def observe(lines, ids):
    """One vote per dialogue per signal, including short single-clause replies."""
    words, heads, replies, openings = set(), set(), set(), set()
    for line in lines:
        text = line.replace(" ", "")
        if len(text) > 60 or EXCLUDE.search(text):
            continue
        for match in CHINESE.finditer(text):
            segment = match.group()
            if segment in ids:
                replies.add(segment)
                if match.start() == 0:
                    openings.add(segment)
            for k, term in enumerate(jieba.cut(segment, HMM=False)):
                if term in ids:
                    words.add(term)
                    if k == 0 and match.start() == 0:
                        heads.add(term)
    return words, heads, replies, openings


def word_hash(word):
    # Matches Java String.hashCode for the BMP-only lexicon subset.
    result = 0
    for char in word:
        result = (31 * result + ord(char)) & 0xffffffff
    return result if result < 2**31 else result - 2**32


def reply_ids(phrase, readings):
    """Prefer fewer pieces, then higher-ranked words in the frequency-sorted lexicon."""
    py = lazy_pinyin(phrase)
    if len(py) != len(phrase) or not all(re.fullmatch("[bpmfdtnlgkhjqxzcsrwy][a-z]+", s) for s in py):
        return None
    path = {0: (0, 1, ())}
    for end in range(1, len(phrase)+1):
        for start in range(end):
            piece = (phrase[start:end], " ".join(py[start:end]))
            if start in path and piece in readings:
                n, rank, seq = path[start]
                index = readings[piece]
                candidate = (n+1, rank*(index+1), seq+(index,))
                if end not in path or candidate < path[end]:
                    path[end] = candidate
    return path[len(phrase)][2] if len(phrase) in path else None


def reply_rows(readings, support):
    rows = []
    for word, count in sorted(support.items()):
        if count < 64 or re.search(r"(.)\1\1", word):
            continue
        parts = reply_ids(word, readings)
        if parts and len(parts) > 1:
            seq = " ".join(map(str, parts))
            rows.append(f"{seq}\t{word_hash(word)}\t{count.bit_length()}")
    return rows


def encode(size, ids, counts, heads, patterns):
    # Discard the long tail. Retain powers of two rather than exact frequencies.
    keys = [w for w in counts if counts[w] >= 64]
    keys.sort(key=lambda w: (-(counts[w]+3*heads[w]), ids[w]))
    chosen = sorted(keys[:LIMIT], key=ids.get)
    rows = [f"PreludeChat1\t{size}\t{len(chosen)}\t{len(patterns)}"]
    for w in chosen:
        rows.append(f"{ids[w]}\t{word_hash(w)}\t{counts[w].bit_length()}\t{heads[w].bit_length() if heads[w]>=8 else 0}")
    return ("\n".join(rows + patterns)+"\n").encode("ascii")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--data", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--fetch", action="store_true")
    args = ap.parse_args()
    args.cache.mkdir(exist_ok=True, parents=True)
    source = args.cache / "train.gz"
    if not source.exists() and args.fetch:
        tmp = source.with_suffix(".partial")
        with urllib.request.urlopen(URL, timeout=120) as reply, tmp.open("wb") as fp:
            for block in iter(lambda: reply.read(1 << 20), b""):
                fp.write(block)
        verify(tmp, TRAIN)
        tmp.replace(source)
    verify(source, TRAIN)
    size, ids, readings = dictionary(args.data / "lexicon.tsv")
    patterns = {p for p in combinations() if 3 <= len(p) <= 5 and p not in ids}
    support = collections.Counter()
    jieba.dt.tmp_dir = str(args.cache.resolve())
    counts, heads, replies, openings = counters = [collections.Counter() for _ in range(4)]
    with gzip.open(source, "rt", encoding="utf-8") as fp:
        for i, line in enumerate(fp):
            dialog = json.loads(line)
            if i < DIALOGUES:
                for counter, voted in zip(counters, observe(dialog, ids)):
                    counter.update(voted)
            # Count only complete replies from the grammar. One vote per dialogue.
            turns = {s.replace(" ", "").rstrip("。？！!?~～…，,") for s in dialog}
            support.update(patterns.intersection(turns))
            if (i+1) % 500000 == 0:
                print("dialogues", i+1, flush=True)
        if i+1 != TOTAL:
            raise ValueError("unexpected dialogue count")
    # A complete short reply may also be a segmented word. Avoid counting it twice.
    data = encode(size, ids, counts | replies, heads | openings, reply_rows(readings, support))
    args.out.write_bytes(data)
    print(len(data), hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    main()
