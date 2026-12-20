"""Adjacent segmented words after listed openings, limited to the local training stream."""

import argparse
from pathlib import Path
import subprocess
import tempfile

from aggregate import STREAM, bin_lower
from common import BLOCK, HAN, HERE, ROOT, digest, inventory, read, require, write

HEADER = '分句开头 下一词 相邻行数下界 开头有下文行数下界'


def selection(counts):
    forms = inventory()
    heads = sorted(
        w
        for w, uses in forms.items()
        if 2 <= len(w) <= 8
        and HAN.fullmatch(w)
        and counts[w]['分句首'] >= 64
        and any(t['位置'] == '常作开头' for t in uses)
    )
    words = sorted(w for w in counts if 1 <= len(w) <= 4)
    return heads, words


def scan(stream, heads, words, tmp):
    exe = tmp / 'next'
    subprocess.run(['g++', '-std=c++17', '-O3', HERE / 'next_word.cpp', '-o', exe], check=True)
    keys = ''.join('p ' + w + '\n' for w in heads) + ''.join('w ' + w + '\n' for w in words)
    data = subprocess.check_output([exe, stream], input=keys, encoding='utf-8').splitlines()
    rows = {}
    for line in data[1:]:
        i, j, n, total = map(int, line.split())
        key = heads[i], words[j]
        require(key not in rows and 0 < n <= total, 'invalid transition')
        rows[key] = n, total
    return int(data[0]), rows


def create(out, stream, count_file):
    require(not out.exists() and digest(stream) == STREAM, 'provide new target and pinned train.lines')
    counts = {r['写法']: {k: int(v) for k, v in r.items() if k != '写法'} for r in read(count_file)}
    heads, words = selection(counts)
    with tempfile.TemporaryDirectory() as path:
        size, items = scan(stream, heads, words, Path(path))
    require(size == 13_947_852, 'wrong partition size')
    eligible = [
        (a, b, bin_lower(n), bin_lower(total))
        for (a, b), (n, total) in items.items()
        if n >= 32 and not BLOCK.search(a + b)
    ]
    print(size, 'lines', len(heads), 'opens', len(words), 'candidate tails', len(eligible), 'pairs')
    write(out, HEADER, sorted(eligible, key=lambda x: (x[0], -x[2], x[1])))


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('out', type=Path)
    cli.add_argument('--train', type=Path, default=ROOT / 'data/daily/out/zh/train.lines')
    cli.add_argument('--counts', type=Path, default=HERE / 'counts.tsv')
    args = cli.parse_args()
    create(args.out, args.train, args.counts)
