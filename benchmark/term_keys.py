#!/usr/bin/env python3
"""从 fields 题库构建同词的混拼、九键简拼和带上文回放。原始语料只用于评测。"""
import argparse
from collections import defaultdict
import gzip
import hashlib
import json
from pathlib import Path
import re

T9 = str.maketrans('abcdefghijklmnopqrstuvwxyz', '22233344455566677778889999')
SCHEMES = ('full', 'initial', 't9_full', 't9_initial', 'mixed')
CONTEXTS = {'full': 'word', 'initial': 'letters', 't9_full': 'digits'}


def rows(path):
    with path.open(encoding='utf-8') as handle:
        for line in handle:
            yield line.rstrip('\n').split('\t')


def spelling(reading, scheme):
    parts = reading.split()
    if not parts or scheme not in SCHEMES:
        raise ValueError(f'无效的读音或方案 {reading!r} {scheme!r}')
    if scheme.startswith('t9_'):
        parts = [part.translate(T9) for part in parts]
    if scheme.endswith('initial'):
        parts = [part[0] for part in parts]
    if scheme == 'mixed':
        parts[1:] = [part[0] for part in parts[1:]]
    return ''.join(parts), ' '.join(parts)


def contexts(csl, terms):
    """只用目标词首次出现前的文字。用摘要片段的哈希消除文件顺序的影响。"""
    best = {}
    with gzip.open(csl, 'rt', encoding='utf-8') as handle:
        for line in handle:
            paper = json.loads(line)
            for target in terms.intersection(paper['keywords']):
                abstract = paper['abstract']
                stop = abstract.find(target)
                if stop < 10:
                    continue
                left = abstract[max(0, stop - 32):stop]
                if len(re.findall('[一-鿿]', left)) < 10 or re.search(r'[\n\r\t\x00]', left):
                    continue
                priority = hashlib.sha256((left + target).encode()).digest()
                if target not in best or priority < best[target][0]:
                    best[target] = priority, left
    return {word: value[1] for word, value in best.items()}


def fields(directory, csl):
    selected = {split: [row for row in rows(directory / f'fields-{split}.tsv')
                        if row[1].startswith('term:')] for split in ('dev', 'test')}
    left = contexts(csl, {row[-1] for group in selected.values() for row in group})
    for split, group in selected.items():
        for ident, domain, kind, _, keys, parts, target in group:
            if kind == 'full':
                for scheme in ('mixed', 't9_initial'):
                    yield f'pro-key-{split}', (ident + scheme, domain, scheme, '',
                                               *spelling(parts, scheme), target)
            if target in left:
                prefix = f'ctx-{split}-'
                yield prefix + CONTEXTS[kind], (ident, domain, kind, left[target], keys, parts, target)
                if kind == 'initial':
                    yield prefix + 'pad', (ident, domain, 't9_initial', left[target],
                                           keys.translate(T9), parts.translate(T9), target)


def industry(path):
    """按词切分，保证同一个词的五种键序和多音读法都在同一个分区。"""
    seen = set()
    for row in rows(path):
        if row[4] != '专业词':
            continue
        ident, domain, target, reading = row[0], row[2], row[5], row[10]
        if (reading, target) in seen:
            continue
        if (row[18] != '全' or not re.fullmatch('[一-鿿]+', target)
                or len(target) != len(reading.split())):
            raise ValueError(f'{ident} 缺少完整读音')
        seen.add((reading, target))
        split = 'dev' if hashlib.sha256(('industry1' + target).encode()).digest()[0] < 96 else 'test'
        for i, scheme in enumerate(SCHEMES):
            keys, parts = spelling(reading, scheme)
            if keys != row[11 + i]:
                raise ValueError(f'{ident} 的 {scheme} 键序与读音不符')
            yield f'industry-{split}', (f'job{ident}-{scheme}', 'term:' + domain, scheme, '',
                                        keys, parts, target)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--fields', type=Path, required=True, help='包含 fields-dev.tsv 和 fields-test.tsv 的目录')
    cli.add_argument('--csl', type=Path, required=True, help='现有 csl.jsonl.gz')
    cli.add_argument('--industry', type=Path, help='可选的行业场景用法明细表')
    cli.add_argument('--out', type=Path, required=True)
    args = cli.parse_args()
    groups = defaultdict(list)
    sources = [fields(args.fields, args.csl)]
    if args.industry:
        sources.append(industry(args.industry))
    for source in sources:
        for name, row in source:
            groups[name].append('\t'.join(row) + '\n')
    args.out.mkdir(parents=True, exist_ok=True)
    for name, group in sorted(groups.items()):
        dest = args.out / (name + '.tsv')
        blob = ''.join(group).encode()
        if dest.exists() and dest.read_bytes() != blob:
            cli.error(f'{dest} 已有不同的题目，请另选输出目录')
        if not dest.exists():
            dest.write_bytes(blob)
        print(name, len(group), hashlib.sha256(blob).hexdigest())


if __name__ == '__main__':
    main()
