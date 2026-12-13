#!/usr/bin/env python3
"""从开源词典 + 小语料构建原型所需数据。

输出（均为 UTF-8 TSV，供 Rust 引擎加载）：
  data/lexicon.tsv   词\t拼音(空格分隔)\t词频
  data/bigram.tsv    前词\t后词\t次数
  data/corpus.txt    分词前的清洗语料（每行一句），供 tiny LM 训练

用法：
  python3 training/build_data.py --jieba-dict PATH/dict.txt --corpus a.csv b.csv --out data

数据来源（仅用于原型，不随仓库分发）：
  - jieba dict.txt（MIT）：词表与词频
  - pypinyin（MIT）：词语注音（带词组多音字消歧）
  - （已弃用）SophonPlus 评论数据无许可，现由 training/build_open_corpus.py 用 CC0 语料生成 bigram 与 LM 语料
"""
import argparse
import csv
import math
import os
import re
from collections import Counter

from pypinyin import Style, lazy_pinyin, pinyin

HAN = re.compile(r"^[一-鿿]+$")
SPLIT = re.compile(r"[^一-鿿]+")


def load_jieba(path, max_len=6, min_freq=3):
    words = {}
    for line in open(path, encoding="utf-8"):
        parts = line.split()
        if len(parts) < 2:
            continue
        w, f = parts[0], int(parts[1])
        if HAN.match(w) and len(w) <= max_len and f >= min_freq:
            words[w] = f
    return words


def segment(sentence, words, total_log, max_len=6):
    """jieba 同款思路：DAG + 最大概率路径（unigram）。"""
    n = len(sentence)
    best = [(-1e18, 0)] * (n + 1)
    best[n] = (0.0, 0)
    for i in range(n - 1, -1, -1):
        cand = []
        for j in range(i + 1, min(n, i + max_len) + 1):
            w = sentence[i:j]
            f = words.get(w)
            if f is None and j - i > 1:
                continue
            lp = math.log(f or 1) - total_log
            cand.append((lp + best[j][0], j))
        best[i] = max(cand)
    out, i = [], 0
    while i < n:
        j = best[i][1]
        out.append(sentence[i:j])
        i = j
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jieba-dict", required=True)
    ap.add_argument("--corpus", nargs="+", required=True)
    ap.add_argument("--out", default="data")
    ap.add_argument("--max-words", type=int, default=200000)
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)

    words = load_jieba(args.jieba_dict)
    total_log = math.log(sum(words.values()))
    print(f"jieba 词条（过滤后）: {len(words)}")

    # 语料：每条评论按标点切成短句
    # 每 20 条评论留 1 条做测试集（整条评论留出，避免训练/测试泄漏）
    sents, test = [], []
    for path in args.corpus:
        src = os.path.basename(path).split(".")[0]
        with open(path, encoding="utf-8") as fh:
            for idx, row in enumerate(csv.reader(fh)):
                if len(row) < 2 or row[0] == "label":
                    continue
                parts = [s for s in SPLIT.split(row[1]) if len(s) >= 2]
                if idx % 20 == 0:
                    prev = ""
                    for s in parts:
                        test.append((src, prev, s))
                        prev = s
                else:
                    sents.extend(parts)
    print(f"语料短句: {len(sents)}，字数: {sum(map(len, sents))}")

    uni, bi = Counter(), Counter()
    for s in sents:
        seg = segment(s, words, total_log)
        uni.update(seg)
        for a, b in zip(seg, seg[1:]):
            bi[(a, b)] += 1

    # 词表：jieba 高频词 + 语料中出现的词；词频 = jieba 频次 + 语料频次 * 放大系数
    ranked = sorted(words.items(), key=lambda kv: -kv[1])[: args.max_words]
    lex = dict(ranked)
    for w, c in uni.items():
        if w in words:
            lex[w] = lex.get(w, words[w]) + c * 50

    n_lines = 0
    with open(os.path.join(args.out, "lexicon.tsv"), "w", encoding="utf-8") as fo:
        for w, f in sorted(lex.items(), key=lambda kv: -kv[1]):
            if len(w) == 1:
                # 单字：列出全部读音（多音字）
                # 首选读音保留全部词频，其他读音降权（否则"的 di"会和"的 de"同频；pypinyin 的异读很多是古音，压低 1000 倍）
                primary = lazy_pinyin(w, style=Style.NORMAL)[0]
                readings = sorted(set(pinyin(w, style=Style.NORMAL, heteronym=True)[0]))
                for r in readings:
                    if r.isascii() and r.isalpha():
                        rf = f if r == primary else max(1, f // 1000)
                        fo.write(f"{w}\t{r}\t{rf}\n")
                        n_lines += 1
            else:
                py = lazy_pinyin(w, style=Style.NORMAL)
                if len(py) == len(w) and all(p.isascii() and p.isalpha() for p in py):
                    fo.write(f"{w}\t{' '.join(py)}\t{f}\n")
                    n_lines += 1
    print(f"lexicon.tsv: {n_lines} 行")

    with open(os.path.join(args.out, "bigram.tsv"), "w", encoding="utf-8") as fo:
        for (a, b), c in bi.most_common():
            if c >= 2:
                fo.write(f"{a}\t{b}\t{c}\n")
    print(f"bigram.tsv: {sum(1 for _, c in bi.items() if c >= 2)} 行")

    with open(os.path.join(args.out, "corpus.txt"), "w", encoding="utf-8") as fo:
        fo.write("\n".join(sents))

    # 测试集：来源\t上文\t目标句\t目标句拼音（无分隔）
    with open(os.path.join(args.out, "test.tsv"), "w", encoding="utf-8") as fo:
        for src, prev, s in test:
            py = "".join(lazy_pinyin(s, style=Style.NORMAL))
            if py.isalpha() and py.isascii():
                fo.write(f"{src}\t{prev}\t{s}\t{py}\n")
    print(f"test.tsv: {len(test)} 句")


if __name__ == "__main__":
    main()
