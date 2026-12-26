#!/usr/bin/env python3
"""生成 prediction/common.tsv：次常用词的补充和调频（词\t读音\t词频）。

`data/lexicon.tsv` 的行号被多个模型引用，不能增删或重排。这里只生成一份附加表，Android 和原生端都在
加载基础词典后读取：表中已有的词把词频提高到给定值，没有的词追加为普通词条，参与整句、简拼和九键。

依据（只用聚合计数，不含原句）：
  - counts：LCCC-base 训练分区的分词计数（--count 生成）
  - jieba dict.txt（MIT）的词频
  - 基础词典和 frequency-zh.bin 的现有分值，作为目标刻度

用法：
  python3 training/words/common/build.py --count train.gz counts.tsv
  python3 training/words/common/build.py counts.tsv jieba-dict.txt prediction/common.tsv
读音取自长尾表，缺少时用 pypinyin 0.55.0。验证、测试分区和 COIG 只用于评测，不参与生成。
"""
import argparse
from bisect import bisect_right
from collections import Counter, defaultdict
import gzip
import json
import marshal
import math
from multiprocessing import Pool
from pathlib import Path
import re
import statistics
import struct

ROOT = Path(__file__).resolve().parents[3]
HAN = re.compile('[一-鿿]{2,6}')
# 不主动推荐的用字。原有词条不受影响，仍可按完整拼音找到。
SKIP = re.compile('[屌肏屄婊淫奸尻嫖屎尿奴妓鸡巴]|傻逼|装逼|牛逼|他妈|你妈|妈的|操你|自杀|毒品|强暴|轮暴|做爱|性交|裸')
# 分词得到的残片，例如“真的假”“很久没”。
FRAGMENT = re.compile('^(的|了|着|过|吗|呢|吧|们)|(很|没|把|被|太|真的假|很有|的|不|我|你|他|她|是|在|就|都|也|又|还)$')


def tally(lines):
    out = Counter()
    for line in lines:
        for text in json.loads(line):
            out.update(w for w in text.split(' ') if HAN.fullmatch(w))
    return out


def batches(path, size=40000):
    rows = []
    with gzip.open(path, 'rt', encoding='utf-8') as lines:
        for line in lines:
            rows.append(line)
            if len(rows) == size:
                yield rows
                rows = []
    yield rows


def count(source, dest):
    total = Counter()
    with Pool() as pool:
        for part in pool.imap_unordered(tally, batches(source)):
            total.update(part)
    rows = sorted((r for r in total.items() if r[1] >= 3), key=lambda r: (-r[1], r[0]))
    dest.write_text(''.join(f'{w}\t{n}\n' for w, n in rows), encoding='utf-8')


def table(path):
    with path.open(encoding='utf-8') as lines:
        return [line.rstrip('\n').split('\t') for line in lines]


def general(path):
    raw = path.read_bytes()
    try:
        text = raw.decode()
    except UnicodeDecodeError:  # jieba 的二进制缓存
        return marshal.loads(raw)[0]
    return {r[0]: int(r[1]) for r in (x.split() for x in text.splitlines()) if len(r) > 1}


def curve(pairs):
    """中位数曲线：源计数 → 现有对数词频。单调，用于换算刻度。"""
    bins = defaultdict(list)
    for n, score in pairs:
        bins[int(2 * math.log(n))].append(score)
    xs, ys = [], []
    for b in sorted(bins):
        if len(bins[b]) >= 25:
            xs.append((b + .5) / 2)
            ys.append(max(statistics.median(bins[b]), ys[-1] if ys else -9))

    def scale(n):
        x = math.log(n)
        i = min(max(bisect_right(xs, x), 1), len(xs) - 1)
        t = min(max((x - xs[i - 1]) / (xs[i] - xs[i - 1]), -1), 1)
        return ys[i - 1] + t * (ys[i] - ys[i - 1])
    return scale


def build(counts, dictionary, dest, raise_margin=.7, new_margin=.5, floor=5):
    base = table(ROOT / 'data/lexicon.tsv')
    delta = memoryview((ROOT / 'prediction/frequency-zh.bin').read_bytes()[16:]).cast('b')
    chat = {w: int(n) for w, n in table(counts)}
    formal = {w: n for w, n in general(dictionary).items() if n > 0 and HAN.fullmatch(w)}

    score, rows, readings, homophones = {}, {}, defaultdict(list), defaultdict(list)
    for i, (w, py, f) in enumerate(base):
        value = math.log(int(f)) + delta[i] / 16
        readings[w].append(py)
        rows[w, py] = (int(f), delta[i] / 16)
        homophones[py].append(w)
        score[w] = max(score.get(w, -9), value)
    long = defaultdict(list)
    for py, words in table(ROOT / 'prediction/rare.tsv'):
        for w in words.split():
            if len(w) > 1:
                long[w].append(py)

    known = [w for w in score if len(w) > 1]
    from_chat = curve([(chat[w], score[w]) for w in known if w in chat])
    from_formal = curve([(formal[w], score[w]) for w in known if w in formal])

    def estimate(w):
        a = from_chat(chat[w]) if chat.get(w, 0) >= floor else None
        # 词典里没有统计依据的词一律记为 3，不能当作证据。
        b = from_formal(formal[w]) if formal.get(w, 0) > 3 else None
        if a is None and b is None:
            return None
        if a is None:  # 只有书面语料的依据，日常输入多半用不到，压低并封顶
            return min(b - 1.5, math.log(200))
        if b is None:
            return a - .6
        # 两类语料都常见才按较高的一边计分；书面词以对话频率为主。
        return .65 * a + .35 * b if b > a else .5 * a + .5 * b

    guess = {}

    def cached(w):
        if w not in guess:
            guess[w] = estimate(w)
        return guess[w]

    def capped(w, py, value):
        """不越过证据更强的同音词。"""
        for other in homophones.get(py, ()):
            if other != w and score[other] > value - .5:
                rival = cached(other)
                if rival is None or rival > cached(w) - .7:
                    value = min(value, score[other] - .5)
        return value

    out = {}
    lines = Path(__file__).with_name('added.txt').read_text(encoding='utf-8').splitlines()
    extra = [w for line in lines if line[:1] not in '#-' for w in line.split()]
    denied = {w for line in lines if line[:1] == '-' for w in line[1:].split()}
    pinyin = None

    def spell(w):
        nonlocal pinyin
        if pinyin is None:
            from pypinyin import lazy_pinyin
            pinyin = lambda x: ' '.join(p.replace('ü', 'v') for p in lazy_pinyin(x, v_to_u=False))
        return pinyin(w)

    for w in known:
        value = cached(w)
        # 多音词分不清是哪一个读音常用，保持原状。
        if value is None or SKIP.search(w) or len(readings[w]) > 1:
            continue
        py = readings[w][0]
        value = capped(w, py, value - raise_margin)
        raw, gain = rows[w, py]
        want = round(math.exp(value - gain))
        if value > score[w] + .3 and want > raw:
            out[w, py] = want
    valid = set((ROOT / 'prediction/syllables.txt').read_text().split())
    fresh = {w for w in long if w not in score}
    fresh.update(w for w in formal if w not in score and chat.get(w, 0) >= 20 and not FRAGMENT.search(w))
    curated = {w for w in extra if w not in score}
    for w in sorted((fresh | curated) - denied):
        value = cached(w)
        if w in curated:
            value = max(value or 0, math.log(60))
        if value is None or not HAN.fullmatch(w) or (SKIP.search(w) and w not in curated):
            continue
        choices = long.get(w, ())
        py = choices[0] if len(choices) == 1 else spell(w)
        if choices and py not in choices or len(py.split()) != len(w) or not valid.issuperset(py.split()):
            continue
        guess[w] = value
        n = round(math.exp(capped(w, py, value - new_margin)))
        # 更少见的词留在长尾表，按完整拼音精确查找。
        if n >= 10:
            out[w, py] = n
    lines = [f'{w}\t{py}\t{n}\n' for (w, py), n in sorted(out.items(), key=lambda r: (-r[1], r[0]))]
    dest.write_text(''.join(lines), encoding='utf-8')
    raised = sum(w in score for w, _ in out)
    print(f'{dest}: {len(out)} rows, {raised} raised, {len(out) - raised} added')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument('counts', type=Path)
    cli.add_argument('dictionary', type=Path)
    cli.add_argument('dest', type=Path, nargs='?')
    cli.add_argument('--count', action='store_true', help='counts 为 LCCC train.gz，输出计数到第二个参数')
    args = cli.parse_args()
    if args.count:
        count(args.counts, args.dictionary)
    else:
        build(args.counts, args.dictionary, args.dest)
