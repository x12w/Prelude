#!/usr/bin/env python3
"""Audit the prepared corpus without printing or copying any source sentences."""
import argparse
import hashlib
import json
from pathlib import Path

from korean import parse, turn


def check(base, work):
    if (turn("오늘 뭐해? ㅋㅋ") != "오늘 뭐해" or turn("링크 https://example.com")
            or turn("010-0000-0000 전화") or turn("메일 a@example.com")):
        raise AssertionError("chat filter")

    def load(folder, split):
        # Independent check of the grouping key. Verify that the Java replayer
        # can read every sample and that every reading is the Hangul surface.
        result = set()
        with (folder / (split + ".lines")).open(encoding="utf-8") as f:
            for line in f:
                words = parse(line)
                if len(words) < 2 or any(item != w + ":" + w for w, item in zip(words, line.split())):
                    raise AssertionError("invalid " + split)
                digest = hashlib.sha256(" ".join(words).encode()).digest()
                if digest in result:
                    raise AssertionError("duplicate within " + split)
                result.add(digest)
        if not result:
            raise AssertionError("empty split")
        return result

    stats = json.loads((work / "stats.json").read_text())
    vocab = (work / "pack/words.tsv").read_text().splitlines()
    if not 45000 <= len(vocab) <= 60000 or len(vocab) != len({s.split("\t")[0] for s in vocab}):
        raise AssertionError("invalid vocabulary")
    old = load(base, "train")
    current = load(work, "train")
    if len(current) != sum(stats["groups"][name] for name in stats["weights"]):
        raise AssertionError("training size")
    seen = old | current
    for name in ("valid", "test", "chat.valid", "chat.test"):
        held = load(work, name)
        if seen & held:
            raise AssertionError("overlap: " + name)
        if not name.startswith("chat."):
            prompts = load(work, "questions." + name)
            if not prompts.issubset(held):
                raise AssertionError("questions must be part of the original split")
            print("questions." + name, len(prompts), "subset")
            for suffix in (".lines", ".keys"):
                if (base / (name + suffix)).read_bytes() != (work / (name + suffix)).read_bytes():
                    raise AssertionError("changed v1 " + name + suffix)
        elif len(held) != stats["groups"][name]:
            raise AssertionError("evaluation size")
        seen.update(held)
        print(name, len(held), "disjoint")
    print("training", len(old), len(current), "vocabulary", len(vocab))


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("base", type=Path)
    p.add_argument("work", type=Path)
    args = p.parse_args()
    check(args.base, args.work)
