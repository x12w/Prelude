"""Prepare public utterances for direct prediction of whole Mandarin words from characters."""
import argparse
import bz2
import zipfile
import gzip
import hashlib
import itertools
import json
import multiprocessing as mp
from pathlib import Path
import re

import jieba

from sources import ROOT, external, massive, source, verify

GENERAL = '3c0d5d382017c0fe7f0e0a659fdf56c489f23272ee4cffc6774ee7ff4f12bb6e'
PRIVATE = re.compile((ROOT / "prediction/exclusions.txt").read_text().strip()
                     + r"|[a-zA-Z@0-9#<>/]|[一二三四五六七八九零〇]{5}|微[信博]号|支付宝|加我|链接")
NOISE = re.compile(r'(.)\1{4}|傻[逼比]|卧槽|妈的|他妈|去死|操你|尼玛|滚蛋|艹|屌|鸡巴|婊子')
SENTENCE = re.compile('[。！!？?；;…\n]+')
HAN = re.compile('[一-鿿]+')
OTHER = re.compile('[^一-鿿]+')


def normalize(text):
    text = text.replace(' ', '')
    if len(text) > 96 or PRIVATE.search(text) or NOISE.search(text):
        return
    # Keep commas for context. Do not bridge messages, sentence ends or different speakers.
    for fragment in SENTENCE.split(text):
        utterance = OTHER.sub('，', fragment).strip('，')
        if 3 <= len(utterance) <= 64 and utterance.count('，') <= 5:
            yield utterance


def fingerprint(text):
    return int.from_bytes(hashlib.blake2s(text.replace('，', '').encode(), digest_size=8).digest(), 'big')


def segment(block):
    rows = []
    for text in block:
        pieces = [' '.join(jieba.cut(part, HMM=False)) for part in text.split('，')]
        rows.append(' ， '.join(pieces) + '\n')
    return ''.join(rows)


def dialogues(cache, split):
    with gzip.open(source(cache, split + '.gz'), 'rb') as stream:
        for line in stream:
            yield from json.loads(line)


def crosswoz(cache, split):
    # Crowd-sourced requests only. No system answers, user IDs, goals or slot values.
    split = 'val' if split == 'valid' else split
    with zipfile.ZipFile(source(cache, 'cross-' + split + '.zip')) as z:
        member = z.getinfo(split + '.json')
        if member.file_size > 512 << 20:
            raise ValueError('CrossWOZ size')
        for conversation in json.loads(z.read(member)).values():
            for turn in conversation['messages']:
                if turn['role'] == 'usr':
                    yield turn['content']


def mandarin_test(cache):
    # The project's Mandarin Tatoeba source is evaluation-only.
    from opencc import OpenCC
    simplify = OpenCC('t2s').convert
    with bz2.open(source(cache, 'cmn.bz2'), 'rt', encoding='utf-8') as f:
        for line in f:
            parts = line.split('\t')
            if len(parts) == 6 and parts[1] == 'cmn' and parts[3] not in ('', r'\N'):
                yield simplify(parts[2])


def reserve(cache):
    # The public mirror tokenizes train by words and evaluation by characters.
    # Spaces obscure cross-split duplicates. Reserve normalized eval texts *first*.
    # Also remove targets seen in the first 1.5M training dialogues by earlier models.
    holdout = {k: list(dialogues(cache, k)) for k in ('valid', 'test')}
    held = {fingerprint(s) for messages in holdout.values() for m in messages for s in normalize(m)}
    old = set()
    with gzip.open(source(cache, 'train.gz'), 'rb') as f:
        for line in itertools.islice(f, 1500000):
            for msg in json.loads(line):
                for s in normalize(msg):
                    h = fingerprint(s)
                    if h in held:
                        old.add(h)
    return holdout, old


def extract(cache, work, workers):
    work.mkdir(parents=True, exist_ok=True)
    general = ROOT / 'data/corpus.txt'
    verify(general, GENERAL)
    requests = {name: [] for name in ('valid', 'test', 'train')}
    for split, text in massive(cache, 'zh'):
        requests[split].append(text)
    holdout, seen = reserve(cache)
    sizes = {'overlap_previous': len(seen)}
    jieba.dt.tmp_dir = str(work.resolve())
    jieba.initialize()

    def unique(texts):
        for msg in texts:
            for text in normalize(msg):
                key = fingerprint(text)
                if key in seen:
                    continue
                seen.add(key)
                yield text

    # Only hash membership is used for exclusion. No evaluation frequencies or labels.
    def prepare(name, texts):
        initial = len(seen)
        stream = unique(texts)
        with (work / (name + '.lines')).open('w', encoding='utf-8') as out:
            def blocks():
                while block := list(itertools.islice(stream, 2048)):
                    yield block
            for i, rows in enumerate(pool.imap(segment, blocks())):
                out.write(rows)
                if i and i % 500 == 0:
                    print(name, 'sentences', (i + 1) * 2048, flush=True)
        sizes[name] = len(seen) - initial
        print(name, sizes[name], flush=True)

    with mp.get_context('fork').Pool(workers) as pool:
        for split in ('valid', 'test'):
            prepare(split, holdout[split])
        prepare('train', dialogues(cache, 'train'))
        with general.open(encoding='utf-8') as stream:
            prepare('general.train', (r.strip() for r in stream))
        prepare('daily.train', requests['train'])
        prepare('travel.train', crosswoz(cache, 'train'))
        for split in ('valid', 'test'):
            prepare('travel.' + split, crosswoz(cache, split))
            prepare('daily.' + split, requests[split])
        prepare('omni.test', (s for _, s in external(cache, 'zh')))
        prepare('general.test', mandarin_test(cache))
    (work / 'stats.json').write_text(json.dumps(sizes, sort_keys=True) + '\n')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache', type=Path)
    p.add_argument('out', type=Path)
    p.add_argument('--workers', type=int, default=4)
    args = p.parse_args()
    extract(args.cache, args.out / 'zh', args.workers)
