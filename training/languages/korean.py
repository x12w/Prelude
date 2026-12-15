#!/usr/bin/env python3
"""Prepare the Korean chat revision from an unmodified prepare.py ko split."""
import argparse
import collections
import csv
import hashlib
import json
import re
import shutil
import unicodedata
from contextlib import ExitStack
from pathlib import Path

from prepare import EXCLUDE, KEURAL, KOR, PIN, ROOT, WORD, fetch, streams, write

STYLE = ("https://huggingface.co/datasets/coastral/korean-writing-style-instruct/resolve/"
         "9f31462314f07847534fd13f7406c330ab15d156/data/train-00000-of-00001.parquet")
CHAT = re.compile(r"카톡|카카오톡|문자 메시지|채팅|일상 대화|친구(?:와|에게|한테|들끼리| 사이|랑)")
OTHER = re.compile(r"역사|위인|논문|문어체|고전|고대|조선|설명하|사극|소설|유튜|기사|애니메|캐릭터|욕설|비속어|광고")
# Only keep complete Hangul tokens. Laughter and crying jamo are separators, never labels.
NOISE = re.compile(r"유튜브|구독|좋아요를|여러분|시발|씨발|병신|좆|존나|졸라|썅|개새끼|개년|개소리|미친놈|미친년|시부랄|지랄|닥쳐|꺼져|죽어라|ㅅㅂ|ㅂㅅ|ㅆㅂ")
SPEAKER = re.compile(r"^\s*(?:[A-Z]|[가-힣ㄱ-ㅎ]{1,5})\s*[:：]\s*")
DAILY = {"greet", "daily", "hobby", "emotion", "humor", "work"}
STARTER = next(line.split("\t")[1] for line in (ROOT / "conversation.tsv").read_text().splitlines()
               if line.startswith("ko\t"))


def fingerprint(text):
    # Match the v1 representation (including spaces, ignoring punctuation).
    return hashlib.blake2s(text.encode(), digest_size=8).digest()


def turn(text):
    text = unicodedata.normalize("NFC", text)
    if not 2 <= len(text) <= 100 or EXCLUDE.search(text) or NOISE.search(text):
        return
    if re.search("[a-zA-Z#=:]", text):
        return
    words = WORD["ko"].findall(text)
    if not 2 <= len(words) <= 18 or max(map(len, words)) > 12:
        return
    joined = " ".join(words)
    if joined not in STARTER:
        return joined


def generated(cache):
    import pyarrow.parquet as pq
    source = pq.ParquetFile(fetch(cache, "ko-keural.parquet", KEURAL))
    for batch in source.iter_batches(batch_size=1024, columns=["id", "conversation"]):
        for row in batch.to_pylist():
            topic = row["id"].split("_", 1)[0]
            for data in json.loads(row["conversation"]):
                user = data["role"] == "user"
                text = turn(data["content"])
                if text and int.from_bytes(fingerprint(text), "big") % 25 >= 2:
                    yield ("daily" if user and topic in DAILY else "other" if user else "reply"), text


def casual(cache):
    """Hold out whole scenarios. Never include instructions, examples or speaker tags."""
    import pyarrow.parquet as pq
    source = pq.ParquetFile(fetch(cache, "ko-style.parquet", STYLE))
    for batch in source.iter_batches(batch_size=1024, columns=["conversations"]):
        for prompt, output in batch.column(0).to_pylist():
            instruction = prompt["value"]
            if not CHAT.search(instruction) or OTHER.search(instruction) or output["from"] != "gpt":
                continue
            scenario = "".join(WORD["ko"].findall(instruction.strip().splitlines()[-1].split(":")[-1]))
            if not scenario:
                continue
            bucket = int.from_bytes(fingerprint(scenario), "big") % 8
            split = ("chat.test" if bucket == 0 else "chat.valid" if bucket == 1 else "casual")
            for line in output["value"].splitlines():
                text = SPEAKER.sub("", line)
                for part in re.split(r"[.!?~…。？！]+", text):
                    sentence = turn(part)
                    if sentence:
                        yield split, sentence


def parse(line):
    return [item.split(":", 1)[0] for item in line.split()]


def questions(cache, base, work):
    """A tagged subset of the original evaluation, never an additional training source."""
    source = fetch(cache, "ko-ChatbotData.csv", KOR + "ChatbotData.csv")
    with source.open(encoding="utf-8-sig", newline="") as f:
        prompts = {" ".join(WORD["ko"].findall(unicodedata.normalize("NFC", row["Q"])))
                   for row in csv.DictReader(f)}
    for name in ("valid", "test"):
        with (work / ("questions." + name + ".lines")).open("w", encoding="utf-8") as sink:
            for line in (base / (name + ".lines")).read_text(encoding="utf-8").splitlines():
                if " ".join(parse(line)) in prompts:
                    print(line, file=sink)


def split(cache, base, work):
    source = json.loads((base / "stats.json").read_text())
    real = source["split"]["train"] - source["synthetic_train"]
    if source["language"] != "ko" or real < 1:
        raise ValueError("supply an original Korean split")
    work.mkdir(parents=True, exist_ok=True)
    counts = collections.Counter()
    seen = set()
    with ExitStack() as stack:
        names = ("core", "daily", "other", "reply", "casual", "chat.valid", "chat.test")
        files = {name: stack.enter_context((work / (name + ".lines")).open("w", encoding="utf-8"))
                 for name in names}

        def write_once(name, text):
            token = fingerprint(text)
            if token not in seen:
                seen.add(token)
                print(*(w + ":" + w for w in text.split()), file=files[name])
                counts[name] += 1

        for name in ("valid", "test"):
            with (base / (name + ".lines")).open(encoding="utf-8") as f:
                for line in f:
                    seen.add(fingerprint(" ".join(parse(line))))
        # Exclude *all* original training sentences from the new evaluation, even ones
        # excluded by the new filters. Core always comes before generated data in v1.
        old = set()
        with (base / "train.lines").open(encoding="utf-8") as f:
            for i, line in enumerate(f):
                text = " ".join(parse(line))
                if i < real:
                    write_once("core", text)
                else:
                    old.add(fingerprint(text))
        if counts["core"] != real or len(old) != source["synthetic_train"]:
            raise ValueError("incomplete or mixed original splits")
        for name, text in generated(cache):
            write_once(name, text)
        seen.update(old)
        for name, text in casual(cache):
            write_once(name, text)
    if min(counts[name] for name in names) == 0:
        raise ValueError("empty Korean source")
    (work / "groups.json").write_text(json.dumps(counts, sort_keys=True) + "\n")
    questions(cache, base, work)
    print(counts, flush=True)


# Sampling weights per utterance. The generated sets are much larger than the other two.
WEIGHT = dict(core=200, daily=1, other=1, reply=1, casual=170)


def build(base, groups, work):
    pack = work / "pack"
    pack.mkdir(parents=True, exist_ok=True)
    sizes = json.loads((groups / "groups.json").read_text())
    counts = collections.Counter()
    weights = bytearray()
    with (work / "train.lines").open("w", encoding="utf-8") as sink:
        for name, weight in WEIGHT.items():
            start = len(weights)
            with (groups / (name + ".lines")).open(encoding="utf-8") as f:
                for line in f:
                    sink.write(line)
                    weights.append(weight)
                    for word in parse(line):
                        counts[word] += weight
            if len(weights)-start != sizes[name]:
                raise ValueError("group size: " + name)
    for word in STARTER.split():
        counts[word] += 1300
    ordered = sorted(counts, key=lambda w: (-counts[w], w))[:60000]
    indices = {(w, w): i for i, w in enumerate(ordered, 2)}
    write(pack / "words.tsv", ((w, w, counts[w]) for w in ordered))
    for split_name in ("valid", "test"):
        name = split_name + ".lines"
        shutil.copyfile(base / name, work / name)
        for prefix in ("chat.", "questions."):
            shutil.copyfile(groups / (prefix + name), work / (prefix + name))
    splits = ["train", "valid", "test", "chat.valid", "chat.test", "questions.valid", "questions.test"]
    kept = streams(work, "ko", splits, indices, weights.__getitem__)
    shutil.copyfile(base / "pack/emoji.tsv", pack / "emoji.tsv")
    notice = (base / "pack/NOTICE.txt").read_text(encoding="utf-8")
    notice += ("\n\nAdditional Korean chat training data: coastral, korean-writing-style-instruct.\n"
               "https://huggingface.co/datasets/coastral/korean-writing-style-instruct/tree/"
               "9f31462314f07847534fd13f7406c330ab15d156\n"
               "Synthetic casual dialogue subset. Filtered, split, deduplicated and tokenized.\n"
               "Only derived frequency statistics and model weights are distributed.\n")
    notice += (ROOT.parents[1] / "LICENSE").read_text()
    (pack / "NOTICE.txt").write_text(notice, encoding="utf-8")
    stats = dict(language="ko", groups=sizes, weights=WEIGHT, vocabulary=len(ordered),
                 pairs=len(kept), source=PIN["ko-style.parquet"])
    (work / "stats.json").write_text(json.dumps(stats, sort_keys=True) + "\n")
    print(stats, flush=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("cache", type=Path)
    p.add_argument("base", type=Path, help="v1 out/ko directory")
    p.add_argument("output", type=Path, help="new directory for the Korean training run")
    args = p.parse_args()
    if args.output.exists() and any(args.output.iterdir()):
        p.error("use an empty output directory")
    split(args.cache, args.base, args.output / "groups")
    build(args.base, args.output / "groups", args.output / "out/ko")
