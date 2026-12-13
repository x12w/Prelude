#!/usr/bin/env python3
"""为 compare.sh 固定同一批全拼、声母、混拼和九键任务。依赖及数据校验见 prediction_eval.py。"""
import argparse
import re
from pathlib import Path

from pypinyin import lazy_pinyin

import prediction_eval as pe


def cases(sentences):
    rows = set()
    for sentence in sentences:
        context = ""
        for word, pronunciation in sentence:
            if 2 <= len(word) <= 6:
                parts = tuple(lazy_pinyin(word))
                if (len(parts) == len(word) and "".join(parts) == pronunciation
                        and all(re.fullmatch("[bpmfdtnlgkhjqxzcsrwy][a-z]+", s) for s in parts)):
                    rows.add((context, word, parts))
            context += word
    return sorted(rows, key=lambda r: pe.sha(("\t".join([r[0], r[1], *r[2]])).encode()))


def spelling(parts):
    first = [s[0] for s in parts]
    initials = [s[:2] if s.startswith(("zh", "ch", "sh")) else s[0] for s in parts]
    yield "initials", "".join(first)
    if first != initials:
        yield "retroflex", "".join(initials)
    yield "full_first", parts[0] + "".join(first[1:])
    yield "full_last", "".join(first[:-1]) + parts[-1]
    yield "separated", "'".join(first)
    yield "full", "".join(parts)
    yield "t9", "".join(parts)


def controls(source, context, word, parts):
    """Paired ambiguity/error checks, sampled before looking at the decoder."""
    if context:
        yield "no_context", "", "".join(p[0] for p in parts), word
    raw = "".join(parts)
    onset = 2 if parts[-1].startswith(("zh", "ch", "sh")) else 1
    if len(parts[-1]) > onset + 1:
        yield "tail", context, raw[:-1], word
    first = parts[0]
    yield "single", context, first[:-1] if len(first) > 2 else first, word[0]
    digest = pe.sha("\t".join((source, "full", context, raw, word)).encode())
    k = int(digest[:2], 16) % (len(raw)-1)
    if raw[k] != raw[k+1]:
        yield "edit", context, raw[:k] + raw[k+1] + raw[k] + raw[k+2:], word
    if len(parts) > 2:
        yield "alternating", context, "".join(s if i % 2 else s[0] for i, s in enumerate(parts)), word


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--split", choices=("dev", "test"), default="test")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--limit", type=int, default=600)
    parser.add_argument("--offset", type=int, default=0, help="skip previously evaluated targets")
    parser.add_argument("--controls", action="store_true", help="empty context, truncated syllables and swaps")
    parser.add_argument("--fetch", action="store_true")
    args = parser.parse_args()
    args.cache.mkdir(exist_ok=True, parents=True)
    source = pe.ensure_source(args, "ud-" + args.split + ".conllu")
    if args.offset < 0 or args.limit < 1:
        parser.error("offset must be nonnegative and limit must be positive")
    sample = cases(pe.ud(source))[args.offset:args.offset+args.limit]
    name = "ud-" + args.split
    with args.out.open("w", encoding="utf-8") as out:
        for context, word, parts in sample:
            if args.controls:
                for row in controls(name, context, word, parts):
                    print(name, *row, sep="\t", file=out)
            else:
                for kind, code in spelling(parts):
                    print(name, kind, context, code, word, sep="\t", file=out)
    print(len(sample), "targets", pe.sha(args.out.read_bytes()))


if __name__ == "__main__":
    main()
