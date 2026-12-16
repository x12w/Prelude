"""Mandarin messages whose quantity or time used Arabic numerals.

An extra stress test, never a training or official test split. The Mandarin
preprocessor refuses any message containing digits. A different message in the
same conversation may occur in training. Use only short numeric runs before a
word for a unit and replace each with a fixed placeholder of the same width.
Do not use telephone numbers, long identifiers, speaking partners or records
from an actual keyboard. Select at most one target per conversation.
"""
import argparse
from collections import Counter
import gzip
import json
from pathlib import Path
import random
import re

import mandarin as zh
from sources import source

NUMBER = re.compile('[0-9]+')
UNIT = re.compile(r'(?<![0-9])[0-9]{1,2}(?=[月日点分时秒天周个元年次号块倍部位条支辆岁件张台米本趟份班期层家斤包只人]|小时|左右)')
DELIMITER = re.compile('[^一-鿿0-9]+')
PIECES = re.compile('[一-鿿]+|[0-9]+|，')


def examples(chat):
    # Omit conversations used in the separate overflow task (including the
    # other messages of those conversations).
    if any(len(zh.OTHER.sub('',s))>=65 for m in chat if len(m)>=65 for s in zh.SENTENCE.split(m)):
        return
    for m in chat:
        if (not 14<=len(m)<=420 or not NUMBER.search(m) or zh.NOISE.search(m)
                or zh.PRIVATE.search(UNIT.sub('，',m))):
            continue
        for s in zh.SENTENCE.split(m):
            phrase = DELIMITER.sub('，',s).strip('，')
            if not 16<=len(phrase)<=64 or phrase.count('，')>5 or not UNIT.search(phrase):
                continue
            yield NUMBER.sub(lambda r:'8'*len(r[0]),phrase)


def target(phrase, rng):
    parts = []
    for p in PIECES.findall(phrase):
        if p=='，' or NUMBER.fullmatch(p):
            parts.append(p)
        else:
            parts.extend(zh.jieba.cut(p,HMM=False))
    choices = []
    left = ''
    count = 0
    gap = None
    for word in parts:
        if NUMBER.fullmatch(word):
            gap = 0
        elif word!='，':
            if count>=12 and gap is not None and gap>0:
                choices.append((gap,count,left,word))
            if gap is not None:
                gap += len(word)
            count += len(word)
        left += word
    if choices:
        return rng.choice(choices)


def select(raw, base, dest):
    pending = {}
    with gzip.open(source(raw,'train.gz'),'rb') as f:
        for i,line in enumerate(f):
            if i<1500000 or len(line)<54 or not re.search(b'[0-9]',line):
                continue
            for item in examples([s.replace(' ','') for s in json.loads(line)]):
                key = zh.OTHER.sub('',item)
                pending.setdefault(key,(i,item))
    # Also exclude matches after removing all numbers and punctuation.
    for p in sorted(base.glob('*.lines')):
        with p.open() as src:
            for row in src:
                if len(row)>=13:
                    pending.pop(row.strip().replace(' ','').replace('，',''),None)
    zh.jieba.dt.tmp_dir = str(base.resolve())
    rng = random.Random(975481)
    items = list(pending.values())
    rng.shuffle(items)
    seen = set()
    tails = set()
    counts = Counter()
    for split,limit in [('valid',4000),('test',10000)]:
        work = dest / ('quantities-'+split)
        work.mkdir(exist_ok=True)
        with (work/'zh.tsv').open('w') as f:
            for i,text in items:
                if i in seen or (zh.fingerprint(str(i))%4==0) != (split=='valid'):
                    continue
                sample = target(text,rng)
                if sample is None:
                    continue
                gap,n,left,word = sample
                tail = zh.OTHER.sub('',left+word)[-12:]
                if tail in tails:
                    continue
                tails.add(tail)
                seen.add(i)
                section = 'near' if gap<=4 else 'far'
                counts[split,section] += 1
                row = counts[split,'total']
                print('quantity',row,section,n,left,word,'',sep='\t',file=f)
                counts[split,'total'] += 1
                if row+1==limit:
                    break
    print(dict(counts))


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('raw','base','dest'):
        parser.add_argument(name,type=Path)
    a = parser.parse_args()
    select(a.raw,a.base,a.dest)
