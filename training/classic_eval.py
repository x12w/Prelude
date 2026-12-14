#!/usr/bin/env python3
"""Reproducible dictionary coverage tasks. These test retrieval, not unseen-language generalization."""
from argparse import ArgumentParser
import hashlib
from pathlib import Path
import re

from opencc import OpenCC
from pypinyin import lazy_pinyin
from pypinyin.contrib.tone_convert import to_normal

from build_classics import load


def order(text):
    return hashlib.sha256(text.encode("utf8")).digest()


def cases(group, text, py):
    if len(py) != len(text) or not all(re.fullmatch("[a-z]{1,6}", x) for x in py):
        return
    full = "".join(py)
    yield group, "full", "", full, text
    yield group, "initials", "", "".join(x[0] for x in py), text
    yield group, "mixed", "", "".join(py[:2])+"".join(x[0] for x in py[2:]), text
    yield group, "t9", "", full, text
    yield group, "complete", "", "".join(py[:2]), text
    yield group, "continuation", text[:2], "", text[2:]


def tasks(args):
    lex = {row.split("\t")[0] for row in args.lexicon.read_text(encoding="utf-8").splitlines()}
    idioms = {}
    for row in load("idiom", args):
        w = row["word"]
        if re.fullmatch("[一-鿿]{4}", w):
            py = [to_normal(x.lower()) for x in row.get("pinyin","").split()]
            if len(py) == 4 and all(re.fullmatch("[a-z]+", x) for x in py):
                idioms.setdefault(w, py)
    for common in (True, False):
        rows = [w for w in idioms if (w in lex) == common]
        for w in sorted(rows, key=order)[:args.n]:
            yield from cases("lex" if common else "long_tail", w, idioms[w])
    converter = OpenCC("t2s")
    for name in ["tang", "song", "shijing", "lunyu"]:
        pairs = {}
        for work in load(name, args):
            for paragraph in work.get("paragraphs", work.get("content")):
                for a,b in re.findall(r"([一-鿿]{4,9})，([一-鿿]{4,9})[。！？]", converter.convert(paragraph)):
                    pairs.setdefault(a,b)
        for a in sorted(pairs,key=order)[:args.n//2]:
            b = pairs[a]
            yield from cases(name,a,lazy_pinyin(a))
            yield name,"next",a,"",b
            yield name,"comma",a+"，","",b
    # Modern common variants and literal prose snippets. This is a directed smoke check.
    for pair in ("床前明月光 疑是地上霜", "明月几时有 把酒问青天", "落霞与孤鹜齐飞 秋水共长天一色",
                 "山重水复疑无路 柳暗花明又一村", "学而时习之 不亦说乎", "先天下之忧而忧 后天下之乐而乐",
                 "山不在高 有仙则名", "关关雎鸠 在河之洲", "千里之行 始于足下", "海内存知己 天涯若比邻"):
        a,b = pair.split()
        yield "smoke","next",a,"",b
        yield "smoke","comma",a+"，","",b
        yield "smoke","prefix",a[:2],"".join(s[0] for s in lazy_pinyin(a[2:])),a[2:]


if __name__ == "__main__":
    ap = ArgumentParser(description=__doc__)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--lexicon", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--n", type=int, default=160)
    ap.add_argument("--fetch", action="store_true")
    opts = ap.parse_args()
    opts.cache.mkdir(parents=True, exist_ok=True)
    data = "".join("\t".join(row)+"\n" for row in tasks(opts))
    opts.out.write_text(data, encoding="utf-8")
    print(data.count("\n"), hashlib.sha256(data.encode()).hexdigest())
