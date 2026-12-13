#!/usr/bin/env python3
"""Check a PreludeSpellings1 snapshot before bundling it or signing a Words2 manifest."""
import argparse
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1] / "prediction"
SYLLABLES = set((ROOT / "syllables.txt").read_text(encoding="utf-8").split())
MAX_BYTES = 12 * 1024
MAX_COUNT = 256


def validate(raw, lexicon=None):
    """Return the exact signed string. Never normalize malformed rows or line endings."""
    if len(raw) > MAX_BYTES or not raw.endswith(b"\n"):
        raise ValueError("拼音规则过大或缺少末尾 LF")
    text = raw.decode("utf-8")
    head, *rows = text[:-1].split("\n")
    if len(rows) > MAX_COUNT or head != f"PreludeSpellings1\t{len(rows)}":
        raise ValueError("拼音规则格式或条数错误")
    seen, targets = set(), set()
    for i, row in enumerate(rows, 2):
        fields = row.split("\t")
        if len(fields) != 5:
            raise ValueError(f"第 {i} 行不是 5 列")
        word, reading, spelling, scope, weight = fields
        key = word, spelling.replace(" ", "")
        if (not re.fullmatch("[一-鿿]{1,8}", word)
                or len(reading.split(" ")) != len(word) or set(reading.split(" ")) - SYLLABLES
                or not re.fullmatch("[a-z]{1,6}( [a-z]{1,6}){0,7}", spelling)
                or len(spelling.split(" ")) != len(word) or len(key[1]) < 2
                or key[1] == reading.replace(" ", "") or key in seen
                or scope not in ("word", "whole") or not re.fullmatch("0|-?[1-9][0-9]?", weight)
                or not -80 <= int(weight) <= 20):
            raise ValueError(f"第 {i} 行无效或重复：{row!r}")
        seen.add(key)
        targets.add((word, reading))
    if lexicon is not None:
        with Path(lexicon).open(encoding="utf-8") as data:
            for line in data:
                targets.discard(tuple(line.split("\t", 2)[:2]))
                if not targets:
                    break
        if targets:
            raise ValueError(f"基础词典缺少这些词或读音：{sorted(targets)}")
    return text


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path, nargs="?", default=ROOT / "spellings.tsv")
    parser.add_argument("--lexicon", type=Path, help="also check each target against data/lexicon.tsv")
    args = parser.parse_args()
    try:
        result = validate(args.path.read_bytes(), args.lexicon)
    except (OSError, ValueError) as e:
        parser.error(str(e))
    print(result.splitlines()[0], len(result.encode("utf-8")), "bytes")
