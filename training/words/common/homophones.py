#!/usr/bin/env python3
"""保留另一种有词典依据的全拼写法。输出只做重排检查，不参与召回。"""
import argparse
from collections import defaultdict
import hashlib
from pathlib import Path
import re

from pypinyin import __version__, lazy_pinyin

ROOT = Path(__file__).resolve().parents[3]
JIEBA = '7197c3211ddd98962b036cdf40324d1ea2bfaa12bd028e68faa70111a88e12a8'


def checked(path, digest):
    raw = path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError(f'词典摘要不匹配 {path}')
    return raw.decode('utf-8').splitlines()


def homophones(tables, supplemental):
    indexed = defaultdict(set)
    terms = set()
    for lines in tables:
        for row in lines:
            word, reading, _ = row.split('\t')
            if len(word) >= 3:
                terms.add(word)
                indexed[reading].add(word)
    single = {key for key, words in indexed.items() if len(words) == 1}
    result = set()
    for row in supplemental:
        word, frequency, _ = row.split()
        if word in terms or int(frequency) <= 0 or not re.fullmatch('[一-鿿]{3,10}', word):
            continue
        # Preserve syllable boundaries. Joined spellings alone conflate xi'an and xian.
        if ' '.join(lazy_pinyin(word)).replace('ü', 'v') in single:
            result.add(word)
    return sorted(result)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jieba', type=Path, help='jieba 0.42.1 的 dict.txt')
    parser.add_argument('dest', type=Path)
    args = parser.parse_args()
    if __version__ != '0.55.0':
        parser.error('需要 pypinyin 0.55.0')
    pins = {name: digest for digest, name in (
        row.split() for row in (ROOT / 'android/models/prediction.sha256').read_text().splitlines())}
    tables = [checked(ROOT / 'data/lexicon.tsv', pins['lexicon.tsv']),
              checked(ROOT / 'prediction/common.tsv', pins['common.tsv'])]
    words = homophones(tables, checked(args.jieba, JIEBA))
    data = ''.join(word + '\n' for word in words).encode('utf-8')
    args.dest.write_bytes(data)
    print(len(words), hashlib.sha256(data).hexdigest())


if __name__ == '__main__':
    main()
