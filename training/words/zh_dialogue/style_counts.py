"""Literal features of first and adjacent messages on the same pinned training split.

No speaker attribution, inferred emotions, raw utterances or user profiles.
"""

import argparse
from collections import Counter
import gzip
import json
from pathlib import Path
import re

from aggregate import RAW, bin_lower, end_mark, parse_message
from common import HAN, HERE, ROOT, digest, inventory, require, write

FINAL = set('了的着过不没吗么呢吧呀啊嘛啦哦噢喔呗哈哒耶咯嗷哇哟嘞鸭呢')
PATTERNS = '怎么样 怎么办 是不是 有没有 好不好 可以吗 对不对 行不行 为什么 干什么 在干嘛 干嘛 多少 什么 了没 了吗 对吗 是吗 好吗 谢谢 晚安 早安 加油'.split()
TAILS = re.compile('(' + '|'.join(sorted(PATTERNS, key=len, reverse=True)) + ')$')
REPEAT = re.compile(r'(.)\1\1+')
LAUGH = re.compile('哈{2,}')
BOUNDARIES = ('对话首条', '紧邻后条', '过滤断点后')


def length_group(size):
    if size <= 2:
        return f'{size}字'
    if size <= 4:
        return '3至4字'
    if size <= 8:
        return '5至8字'
    if size <= 16:
        return '9至16字'
    if size <= 32:
        return '17至32字'
    return '33字以上'


def tally(dialogues, terms):
    freq, all_rows, antecedents, follows, transitions = (Counter() for _ in range(5))
    for i, dialogue in enumerate(dialogues, 1):
        if i % 1_000_000 == 0:
            print('processed', i, flush=True)
        require(isinstance(dialogue, list), 'invalid training shape')
        prev = None
        events, witnessed = set(), set()
        for at, text in enumerate(dialogue):
            item = parse_message(text)
            if not item:
                prev = None
                continue
            msg, parts = item
            place = BOUNDARIES[0 if not at else 1 if prev else 2]
            last = parts[-1]
            size = length_group(sum(map(len, parts)))
            count = str(len(parts)) + '段' if len(parts) < 4 else '4段以上'
            mark = end_mark(msg)
            tail = last[-1] if last[-1] in FINAL else '其他字'
            laugh = LAUGH.search(msg)
            if not laugh:
                ha = '无连写哈'
            elif len(parts) == 1 and LAUGH.fullmatch(last):
                ha = '全句连写哈'
            elif parts[0].startswith('哈哈'):
                ha = '开头连写哈'
            elif last.endswith('哈哈'):
                ha = '末尾连写哈'
            else:
                ha = '句内连写哈'
            triple = (
                '有同字三连'
                if REPEAT.search(msg) and any(REPEAT.search(p) for p in parts)
                else '无同字三连'
            )
            features = (
                ('汉字数', size),
                ('分句数', count),
                ('尾标', mark),
                ('末字', tail),
                ('连写哈', ha),
                ('同字三连', triple),
            )
            all_rows[place] += 1
            for kind, value in features:
                freq[place, kind, value] += 1
            if prev:
                signals = prev[0]
                events.update(signals)
                if len(parts) == 1 and last in terms:
                    for signal in signals:
                        witnessed.add((*signal, last))
                for kind, value_before, value in zip(
                    ('汉字数', '尾标', '连写哈'), prev[1:], (size, mark, ha), strict=True
                ):
                    transitions[kind, value_before, value] += 1
            signals = [('尾标', mark)]
            if tail != '其他字':
                signals.append(('末字', tail))
            fixed = TAILS.search(last)
            if fixed:
                signals.append(('末尾字串', fixed[1]))
            prev = signals, size, mark, ha
        antecedents.update(events)
        follows.update(witnessed)
    return all_rows, freq, transitions, antecedents, follows


def create(out, raw):
    out.mkdir(parents=True, exist_ok=False)
    require(digest(raw) == RAW, 'unrecognized training partition')
    terms = {w for w in inventory() if len(w) <= 8 and HAN.fullmatch(w)}
    with gzip.open(raw, 'rb') as f:
        counts, features, matrix, antecedents, follows = tally(map(json.loads, f), terms)
    sample = json.loads((HERE / 'sample.json').read_text(encoding='utf-8'))
    require(sum(counts.values()) == sample['accepted'], 'bad filtering')
    require(sum(matrix.values()) == 3 * counts[BOUNDARIES[1]], 'unbalanced transitions')
    print(counts, len(matrix))
    write(
        out / 'rhythm.tsv',
        '位置 维度 字面特征 消息量 位置总量',
        ((k, tag, v, n, counts[k]) for (k, tag, v), n in sorted(features.items())),
    )
    write(
        out / 'transition.tsv',
        '维度 前条特征 后条特征 相邻次数',
        ((*k, n) for k, n in sorted(matrix.items())),
    )
    write(
        out / 'conditioned.tsv',
        '前条维度 前条特征 后条整句 对话数下界 前条适用对话数下界',
        (
            (kind, value, w, bin_lower(n), bin_lower(antecedents[kind, value]))
            for (kind, value, w), n in sorted(follows.items())
            if n >= 64
        ),
    )


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('out', type=Path)
    cli.add_argument('--train', type=Path, default=ROOT / 'data/daily/raw/train.gz')
    args = cli.parse_args()
    create(args.out, args.train)
