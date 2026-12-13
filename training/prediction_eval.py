#!/usr/bin/env python3
"""Prepare *test-only* prediction tasks. Sample before querying either engine.

pip install pypinyin==0.55.0 jieba==0.42.1 opencc-python-reimplemented==0.1.7
No external sentences are copied into Android assets. Store outputs outside the repository.
"""
import argparse
import bz2
import hashlib
import re
import unicodedata
import urllib.request
from pathlib import Path

import jieba
from opencc import OpenCC
from pypinyin import lazy_pinyin

UD = "https://raw.githubusercontent.com/UniversalDependencies/UD_Chinese-GSDSimp/r2.17/zh_gsdsimp-ud-{}.conllu"
SOURCES = {
    "ud-test.conllu": (UD.format("test"), "3af8046a6f32477b4d5cf3dd06bbf38682a380fe77aade3f68de97e51ab94900"),
    "ud-dev.conllu": (UD.format("dev"), "d03f1eeb93b16071bfbbe6c76b971554be87c9a2307b3f3a820dd7c07f73fb63"),
    "sentences.bz2": ("https://downloads.tatoeba.org/exports/per_language/cmn/cmn_sentences.tsv.bz2",
                      "1cd5a2b08087461ca741ebc99241356d48991a667c73f67333e988426245ed7a"),
}
HAN = re.compile(r"[\u4e00-\u9fff]+")
SIZES = {"start": 400, "next": 1000, "word": 600, "initials": 450, "prefix": 450, "sentence": 200, "t9": 200}
cc = OpenCC("t2s")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def ensure_source(args, key):
    path = args.cache / key
    url, expected = SOURCES[key]
    if not path.exists() and args.fetch:
        with urllib.request.urlopen(url, timeout=90) as response:
            path.write_bytes(response.read())
    actual = sha(path.read_bytes())
    if expected != actual and not (key == "sentences.bz2" and args.new_snapshot):
        raise ValueError(f"{key} hash mismatch {actual}. Use the audited snapshot, or --new-snapshot for new Tatoeba data.")
    print(key, actual)
    return path


def ud(path):
    for block in path.read_text(encoding="utf-8").strip().split("\n\n"):
        tokens = []
        for row in block.splitlines():
            fields = row.split("\t")
            if len(fields) != 10 or not fields[0].isdigit():
                continue
            word = fields[1]
            if not HAN.fullmatch(word):
                if tokens:
                    yield tokens
                tokens = []
                continue
            # Use the annotated pronunciation for full input. Syllable boundaries for
            # abbreviations come independently from pypinyin, never the engine.
            pron = dict(f.split("=", 1) for f in fields[9].split("|") if "=" in f).get("Translit", "")
            pron = pron.lower().translate(str.maketrans("üǖǘǚǜ", "vvvvv"))
            pron = re.sub("[^a-z]", "", unicodedata.normalize("NFD", pron))
            tokens.append((word, pron or "".join(lazy_pinyin(word))))
        if tokens:
            yield tokens


def tatoeba(path, split):
    # Sample by normalized sentence, so duplicate Traditional/Simplified variants stay together.
    pool = set()
    with bz2.open(path, "rt", encoding="utf-8") as rows:
        for row in rows:
            _, language, sentence = row.rstrip().split("\t", 2)
            if language == "cmn":
                pool.add(cc.convert(sentence.strip()))
    for sentence in sorted(pool, key=lambda s: sha(s.encode()))[0:12000]:
        # Disjoint dev and test by sentence. These examples are reserved for generic evaluation.
        if (int(sha(sentence.encode())[-2:], 16) < 100) != (split == "dev"):
            continue
        for part in HAN.findall(sentence):
            if 2 <= len(part) <= 28:
                yield segment(part)


def segment(text):
    return [(w, "".join(lazy_pinyin(w))) for w in jieba.cut(text, HMM=False)]


def reviews(path, split):
    for line in path.read_text(encoding="utf-8").splitlines():
        cols = line.split("\t")
        if len(cols) == 4 and HAN.fullmatch(cols[2]):
            if (int(sha(cols[2].encode())[-2:], 16) < 100) == (split == "dev"):
                yield segment(cols[2])


def build(items, limit):
    pool = {task: set() for task in SIZES}
    for tokens in items:
        ctx = ""
        for word, py in tokens:
            if not re.fullmatch("[a-z]+", py):
                ctx += word
                continue
            if not ctx:
                pool["start"].add(("".join(w for w, _ in tokens), "", word))
            else:
                pool["next"].add((ctx, "", word))
                pool["word"].add((ctx, py, word))
            if 2 <= len(word) <= 6:
                syllables = lazy_pinyin(word)
                if "".join(syllables) == py and len(syllables) == len(word):
                    pool["initials"].add((ctx, "".join(s[0] for s in syllables), word))
                    pool["prefix"].add((ctx, syllables[0], word))
            ctx += word
        if 4 <= len(ctx) <= 12:
            spelling = "".join(p for _, p in tokens)
            if re.fullmatch("[a-z]+", spelling):
                pool["sentence"].add(("", spelling, ctx))
                pool["t9"].add(("", spelling, ctx))
    for task in pool:
        def order(row):
            return sha("\t".join(row).encode())
        total = SIZES[task] if limit < 1 else min(limit, SIZES[task])
        # Maintain the actual opener distribution, including repeated starters.
        for ctx, code, target in sorted(pool[task], key=order)[:total]:
            yield task, "" if task == "start" else ctx, code, target


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--cache", required=True, type=Path)
    p.add_argument("--data", required=True, type=Path)
    p.add_argument("--out", required=True, type=Path)
    p.add_argument("--split", choices=["dev", "test"], default="test")
    p.add_argument("--limit", type=int, default=0)
    p.add_argument("--fetch", action="store_true")
    p.add_argument("--new-snapshot", action="store_true")
    args = p.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    jieba.dt.tmp_dir = str(args.cache)
    groups = [
        ("UD", ud(ensure_source(args, f"ud-{args.split}.conllu"))),
        ("Tatoeba", tatoeba(ensure_source(args, "sentences.bz2"), args.split)),
        ("Review", reviews(args.data / "test.tsv", args.split)),
    ]
    rows = []
    for name, items in groups:
        for row in build(items, args.limit):
            rows.append("\t".join((name,) + row))
    args.out.write_text("\n".join(rows) + "\n", encoding="utf-8")
    print(args.out, "tasks", len(rows), "sha256", sha(args.out.read_bytes()))


if __name__ == "__main__":
    main()
