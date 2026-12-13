#!/usr/bin/env python3
"""Prepare synthetic recalls and two disjoint topic cohorts outside the generic evaluation sample.

Only the aggregate rows printed by LearningEval are meant to be distributed.
"""
import argparse
import bz2
from pathlib import Path

import jieba
from pypinyin import lazy_pinyin
from prediction_eval import cc, ensure_source, HAN, sha

ROOT = Path(__file__).resolve().parents[1] / "prediction"
BLOCKED = (ROOT / "exclusions.txt").read_text(encoding="utf-8").strip().split("|")
TOPICS = {
    "travel": "旅行 旅游 去 来 回家 上班 车 路 出发 机场 走 飞机 旅馆",
    "study": "学校 学习 学生 课 教 书 读 写 英语 中文 汉语 老师 考试",
}


def encode(word):
    return " ".join(lazy_pinyin(word))


def initials(phrase):
    return "".join(part[0] for part in phrase.split())


def synthetic():
    terms = [s for s in (ROOT / "examples/personal.txt").read_text(encoding="utf-8").splitlines()
             if s and not s.startswith("#")]
    for i, text in enumerate(terms):
        label = "chosen" if i % 2 == 0 else "skipped"
        reading = encode(text[:2]) + "/" + encode(text[2:])
        yield "demo", "approve" if i % 2 == 0 else "skip", text, reading, ""
        yield "demo", label + ".initials", "", initials(reading.replace("/", " ")), text
        yield "demo", label + ".prefix", "", encode(text[:2]).replace(" ", ""), text
        yield "demo", label + ".next", "看看" + text[:2], "", text[2:]


def natural(path, split):
    with bz2.open(path, "rt", encoding="utf-8") as rows:
        pool = {cc.convert(line.rstrip().split("\t", 2)[2].strip()) for line in rows}
    ordered = sorted(pool, key=lambda s: sha(s.encode()))
    # The first 12k normalized sentences are reserved for prediction_eval.py.
    used = {s for sentence in ordered[:12000] for s in HAN.findall(sentence)}
    syllables = set((ROOT / "syllables.txt").read_text(encoding="utf-8").split())
    # Recreate the development cohorts first. Evaluation uses new complete sentences
    # and new normalized phrases, with the same topic lists and task definitions.
    if split == "test":
        for _ in cohorts(ordered, used, syllables):
            pass
    yield from cohorts(ordered, used, syllables)


def cohorts(ordered, used, syllables):
    import re
    for topic, keywords in TOPICS.items():
        count = 0
        for sentence in ordered[12000:]:
            if sentence in used:
                continue
            for phrase in HAN.findall(sentence):
                if not 4 <= len(phrase) <= 16 or phrase in used:
                    continue
                if not any(w in phrase for w in keywords.split()) or any(w in phrase for w in BLOCKED):
                    continue
                if re.search(r"([一-鿿])\1\1|[零一二三四五六七八九两兩幺壹贰叁肆伍陆柒捌玖]{3}", phrase):
                    continue
                words = list(jieba.cut(phrase, HMM=False))
                pronunciations = [encode(w) for w in words]
                if len(words) < 2 or any(len(pron.split()) != len(w) or set(pron.split()) - syllables
                                          for w, pron in zip(words, pronunciations)):
                    continue
                used.add(sentence)
                used.add(phrase)
                if count < 512:
                    yield topic, "approve", phrase, "/".join(pronunciations), ""
                else:
                    # Uniform deterministic token after at least one word, not picked by engine rank.
                    i = 1 + int(sha(phrase.encode())[:8], 16) % (len(words) - 1)
                    context = "".join(words[:i])
                    word = words[i]
                    yield topic, "start", "", "", words[0]
                    yield topic, "next", context, "", word
                    yield topic, "word", context, pronunciations[i].replace(" ", ""), word
                    if 2 <= len(word) <= 6:
                        yield topic, "initials", context, initials(pronunciations[i]), word
                        yield topic, "prefix", context, pronunciations[i].split()[0], word
                count += 1
                break
            if count == 812:
                break
        if count < 812:
            raise ValueError(f"not enough samples for {topic} ({count})")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--cache", type=Path, required=True)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--split", choices=["dev", "test"], default="test")
    p.add_argument("--fetch", action="store_true")
    p.add_argument("--new-snapshot", action="store_true")
    args = p.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    jieba.dt.tmp_dir = str(args.cache)
    items = list(synthetic()) + list(natural(ensure_source(args, "sentences.bz2"), args.split))
    args.out.write_bytes("".join("\t".join(item) + "\n" for item in items).encode())
    print("rows", len(items), "sha256", sha(args.out.read_bytes()))


if __name__ == "__main__":
    main()
