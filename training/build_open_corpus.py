#!/usr/bin/env python3
"""用 CC0 语料重建 bigram.tsv 和 tiny LM 的训练语料（替换许可不明的评论语料）。

来源（均为 CC0，提交与 sha256 固定在 build_prediction.py）：
  - common-voice/common-voice server/data/zh-CN、zh-TW 句子
  - irvin/cc0-sentences zh-TW
繁体经 OpenCC t2s 转简体。分词用 data/lexicon.tsv 的最大概率切分。

    python3 training/build_open_corpus.py --cache <下载缓存> --lexicon data/lexicon.tsv --out data
输出：bigram.tsv（前词\t后词\t次数，次数≥2）、corpus.txt（每行一句）、open_test.tsv（留出 1/20，供评测）
"""
import argparse, collections, hashlib, importlib.util, math, re
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("bp", HERE / "build_prediction.py")
bp = importlib.util.module_from_spec(spec); spec.loader.exec_module(bp)
SPLIT = re.compile(r"[^一-鿿]+")
PRIVATE = re.compile("地址|电话|身份证|密码|账号|验证码|手机号")


def load_lexicon(path, max_len=6):
    freq = collections.Counter()
    for line in open(path, encoding="utf-8"):
        p = line.rstrip("\n").split("\t")
        if len(p) >= 3 and 1 <= len(p[0]) <= max_len:
            try:
                freq[p[0]] = max(freq[p[0]], int(p[2]))
            except ValueError:
                pass
    total = math.log(sum(freq.values()))
    return {w: math.log(c) - total for w, c in freq.items() if c > 0}, max_len


def segment(s, lp, max_len):
    n = len(s); best = [0.0] + [-1e18] * n; back = [0] * (n + 1)
    for i in range(1, n + 1):
        for j in range(max(0, i - max_len), i):
            w = s[j:i]
            sc = lp.get(w, -20.0 if len(w) == 1 else None)
            if sc is None:
                continue
            v = best[j] + sc
            if v > best[i]:
                best[i], back[i] = v, j
    out, i = [], n
    while i > 0:
        out.append(s[back[i]:i]); i = back[i]
    return out[::-1]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cache", required=True, type=Path)
    ap.add_argument("--lexicon", required=True)
    ap.add_argument("--out", required=True, type=Path)
    a = ap.parse_args()
    from opencc import OpenCC
    cc = OpenCC("t2s")
    lp, ml = load_lexicon(a.lexicon)
    sents, test, seen = [], [], set()
    for key, expected in {**bp.HASHES, **bp.VOICE_HASHES}.items():
        path = a.cache / (key + ".txt")
        if hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            raise SystemExit(f"sha256 不符: {path}")
        for idx, row in enumerate(bp.lines(path)):
            parts = [t for t in SPLIT.split(cc.convert(row)) if 2 <= len(t) <= 40 and not PRIVATE.search(t)]
            parts = [t for t in parts if t not in seen]
            seen.update(parts)
            (test if idx % 20 == 0 else sents).extend((key, t) for t in parts)
    bi = collections.Counter()
    for _, s in sents:
        seg = segment(s, lp, ml)
        bi.update(zip(seg, seg[1:]))
    a.out.mkdir(parents=True, exist_ok=True)
    with open(a.out / "bigram.tsv", "w", encoding="utf-8") as fo:
        for (x, y), c in bi.most_common():
            if c >= 2:
                fo.write(f"{x}\t{y}\t{c}\n")
    (a.out / "corpus.txt").write_text("\n".join(s for _, s in sents), encoding="utf-8")
    from pypinyin import lazy_pinyin, Style
    with open(a.out / "open_test.tsv", "w", encoding="utf-8") as fo:
        prev = ""
        for src, s in test:
            py = "".join(lazy_pinyin(s, style=Style.NORMAL))
            if py.isascii() and py.isalpha():
                fo.write(f"{src}\t{prev}\t{s}\t{py}\n")
    print("句子", len(sents), "字数", sum(len(s) for _, s in sents),
          "bigram", sum(1 for c in bi.values() if c >= 2), "测试", len(test))


if __name__ == "__main__":
    main()
