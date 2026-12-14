#!/usr/bin/env python3
"""Create paired long-input cases from held-out LCCC turns. Keep raw tasks outside the repository."""
import argparse
from collections import Counter
from pathlib import Path
import re

from pypinyin import lazy_pinyin
from chat_eval import SHA, digest, get_dialogues

BANDS = ((5, 7), (8, 11), (12, 16), (17, 24))
EXCLUDE = re.compile("身份证|电话|密码|邮箱|地址|微信|账号|账户|验证|手机|银行卡|网址|转账")


def tasks(dialogues, per_band):
    turns = {s.replace(" ", "") for turn in dialogues for s in turn}
    counts = Counter()
    seen = set()
    for turn in sorted(turns, key=digest):
        if len(turn) > 64 or EXCLUDE.search(turn) or re.search("[a-zA-Z0-9@]", turn):
            continue
        for target in re.findall(r"[一-鿿]+", turn):
            size = next((f"{a}-{b}" for a, b in BANDS if a <= len(target) <= b), None)
            if not size or counts[size] >= per_band or target in seen or re.search(r"(.)\1\1", target):
                continue
            py = lazy_pinyin(target)
            if len(py) != len(target) or not all(re.fullmatch("[a-z]+", s) for s in py):
                continue
            if not re.fullmatch("[bpmfdtnlgkhjqxzcsrwy][a-z]+", py[-1]):
                continue
            seen.add(target)
            counts[size] += 1
            random = digest(target)
            code = "".join(py)
            last = "".join(py[:-1]) + py[-1][0]
            # Retain first and last syllables and abbreviate every third intervening syllable.
            mixed = "".join(s[0] if 0 < i < len(py)-1 and (i + random[0]) % 3 == 0
                            and s[0] not in "aeiouv" else s for i, s in enumerate(py))
            slip = 2 + random[1] % (len(code) - 4)
            for task, raw in (("full", code), ("last", last), ("mixed", mixed),
                              ("missing", code[:slip] + code[slip+1:]),
                              ("t9_full", code), ("t9_last", last)):
                if task != "mixed" or raw != code:
                    yield size, task, "", raw, target
            break
        if sum(counts.values()) == len(BANDS) * per_band:
            break


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--fetch", action="store_true")
    ap.add_argument("--split", choices=list(SHA), default="valid")
    ap.add_argument("--limit", type=int, default=240)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--nine-mixed", action="store_true", help="output only the separate 9-key mixed stress set")
    args = ap.parse_args()
    if args.limit < 1 or Path(__file__).resolve().parents[1] in args.out.resolve().parents:
        ap.error("Keep evaluation inputs outside the source tree and use a positive limit.")
    args.cache.mkdir(parents=True, exist_ok=True)
    rows = list(tasks(get_dialogues(args), args.limit))
    if args.nine_mixed:
        rows = [(band, "t9_mixed", left, raw, word) for band, task, left, raw, word in rows if task == "mixed"]
    args.out.write_text("".join("\t".join(row) + "\n" for row in rows), encoding="utf-8")
    print(args.split, len(rows), dict(Counter(t[0] for t in rows if t[1] == "full")))
