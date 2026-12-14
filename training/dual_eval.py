#!/usr/bin/env python3
"""Extra held-out tasks. Keep the generated text outside the source tree."""
import argparse
import collections
import hashlib
from pathlib import Path
import re

import jieba
from pypinyin import lazy_pinyin
from chat_eval import get_dialogues, sample, digest, eligible, RETRO, inputs


def tasks(dialogues, limit, extra_openings=0):
    # Same sampling rule as chat_eval. The last syllable alone is abbreviated.
    for group, context, word, parts, _ in sample(dialogues, limit):
        full = "".join(parts[:-1])
        initial = parts[-1][0]
        yield group, "last", context, full+initial, word
        if parts[-1].startswith(RETRO):
            yield group, "retro", context, full+parts[-1][:2], word
        if group != "short":
            yield group, "separated", context, full+"'"+initial, word
        if context:
            yield group, "next_word", context, "", word
    # A complete phrase followed by the next character's initial. This is
    # different from the last character of a single dictionary entry.
    taken = collections.Counter()
    turns = {t.replace(" ", "") for d in dialogues for t in d}
    for text in sorted(turns, key=digest):
        if not 3 <= len(text) <= 60 or re.search(r"[a-zA-Z0-9@]|身份证|电话|密码|邮箱|地址|微信|账号|账户", text):
            continue
        hit = re.match(r"[一-鿿]{3,}", text)
        if not hit:
            continue
        sentence = hit.group()
        if taken["next_char"] < limit:
            pos = 1 + digest(text)[4] % (len(sentence)-1)
            yield "inside", "next_char", sentence[max(0, pos-10):pos], "", sentence[pos]
            taken["next_char"] += 1
        if taken["starter"] < limit + extra_openings:
            task = "starter" if taken["starter"] < limit else "starter_extra"
            yield "empty", task, "", "", next(iter(jieba.cut(sentence, HMM=False)))
            taken["starter"] += 1
        for length in (2, 3, 4):
            if len(sentence) <= length:
                break
            parts = eligible(sentence[:length+1])
            if not parts or taken[f"phrase{length}"] >= limit//2:
                continue
            yield "chat", f"phrase{length}", "", "".join(parts[:-1])+parts[-1][0], sentence[:length+1]
            taken[f"phrase{length}"] += 1
            break
        if taken["starter"] >= limit + extra_openings and min(taken[key] for key in ("phrase2", "phrase3", "phrase4")) >= limit//2:
            break


def nine_cases(dialogues, limit, extra=()):
    """Same targets and contexts, through the nine-key decoder and touch layout."""
    for group, context, word, parts, seed in sample(dialogues, limit):
        for name, raw in inputs(group, parts, seed):
            if name in ("full", "initials", "mixed", "tail", "mixed_tail"):
                yield group, "t9_"+name, context, raw, word
        yield group, "t9_last", context, "".join(parts[:-1])+parts[-1][0], word
    # Match the exact contexts and targets of the QWERTY tasks. The evaluator
    # maps the entire input, including the two-letter onset, to actual digits.
    for group, kind, context, raw, word in extra:
        if kind == "retro" or kind.startswith("phrase"):
            yield group, "t9_"+kind, context, raw, word


def key_cases(dialogues, limit):
    for group, context, _, parts, seed in sample(dialogues, limit):
        history = "".join(lazy_pinyin(context))[-12:]
        if history and not re.fullmatch("[a-z]+", history):
            history = ""
        style = seed[0] % 6
        code = "".join(s[0] if style == 0 or (style == 1 and i % 2) else s for i, s in enumerate(parts))
        yield group, history, code


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--split", choices=("valid", "test"), required=True)
    ap.add_argument("--limit", type=int, default=1200)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--extra-openings", type=int, default=0,
                    help="additional distinct turns after the regular opening sample")
    ap.add_argument("--nine", type=Path, help="additional T9 tasks")
    ap.add_argument("--keys", type=Path, help="optional local touch benchmark, do not distribute")
    ap.add_argument("--fetch", action="store_true")
    args = ap.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    if args.extra_openings < 0 or args.limit < 2:
        ap.error("need at least two cases and a nonnegative reserve")
    jieba.dt.tmp_dir = str(args.cache.resolve())
    dialogues = get_dialogues(args)
    lines = list(tasks(dialogues, args.limit, args.extra_openings))
    if args.nine:
        args.nine.write_text("".join("\t".join(row)+"\n" for row in nine_cases(dialogues, args.limit, lines)), encoding="utf-8")
    if args.keys:
        args.keys.write_text("".join("\t".join(row)+"\n" for row in key_cases(dialogues, args.limit)), encoding="utf-8")
    data = "".join("\t".join(row)+"\n" for row in lines).encode("utf-8")
    args.out.write_bytes(data)
    print(args.split, len(lines), hashlib.sha256(data).hexdigest())
