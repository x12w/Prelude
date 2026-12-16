"""Evaluate Chinese after a short English insertion in a single utterance.

All ASCEND splits are external tests here, including the source's train split.
We need no audio. Only anonymized letter lengths, no English text or speaker
names, are passed to the decoder. Cluster by speaker. One opportunity per
utterance per slice. No dialogue partner's text is included.
"""
import argparse
from collections import Counter
import csv
import gzip
import json
from pathlib import Path
import random
import re

import mandarin as zh
from sources import source


def clean(raw):
    text = raw.strip()
    if not re.fullmatch(r"[一-鿿 A-Za-z]{5,96}",text):
        return None
    han = re.sub('[^一-鿿]','',text)
    if zh.PRIVATE.search(han) or zh.NOISE.search(han) or '我叫' in han or '名字叫' in han:
        return None
    # Preserve spaces between Latin words only.
    text = re.sub(r'(?<=[一-鿿]) +| +(?=[一-鿿])','',text)
    if not re.search('[一-鿿][A-Za-z ]+[一-鿿]',text):
        return None
    return re.sub('[a-zA-Z]+',lambda m:'x'*len(m[0]),text)


def choices(text,rng):
    n = 0
    prefix = ''
    after = False
    positions = []
    for part in re.findall('[一-鿿]+|[x ]+',text):
        if part.startswith('x'):
            after = n>0
            prefix += part
        else:
            first = True
            for token in zh.jieba.cut(part,HMM=False):
                if after:
                    positions.append((first,n,prefix,token,''))
                n += len(token)
                prefix += token
                first = False
    if prefix!=text:
        raise ValueError('unexpected transcript normalization')
    for name,items in [('first',[p for p in positions if p[0]]),
                       ('later',[p for p in positions if not p[0]]),
                       ('long',[p for p in positions if p[1]>=12])]:
        if items:
            yield name,*rng.choice(items)[1:]


def build(cache,work,dest):
    zh.jieba.dt.tmp_dir = str(work.resolve())
    speakers,seen,stats = {},set(),Counter()
    rng = random.Random(702581)
    dest.mkdir(exist_ok=True,parents=True)
    with (dest/'zh.tsv').open('w') as out,(dest/'clusters.tsv').open('w') as groups:
        for split in ('test','validation','train'):
            with source(cache,'ascend-'+split+'.csv').open() as f:
                for row in csv.DictReader(f):
                    stats['source']+=1
                    if row['language']!='mixed':
                        continue
                    stats['mixed']+=1
                    text=clean(row['transcription'])
                    if not text or text in seen:
                        continue
                    seen.add(text)
                    group=speakers.setdefault(row['original_speaker_id'],len(speakers))
                    items=list(choices(text,rng))
                    if items:
                        print('zh','ascend',len(seen),group,sep='\t',file=groups)
                    for item in items:
                        assert 'x' in item[2] and zh.HAN.fullmatch(item[3])
                        stats[item[0]]+=1
                        print('ascend',len(seen),*item,sep='\t',file=out)
    print(dict(stats),len(speakers),'speaker clusters')


def validation(cache,work,dest):
    """Development only. Mixed LCCC messages fail the Mandarin training filter.
    Other messages in the same dialogue may occur in the training streams.
    """
    zh.jieba.dt.tmp_dir = str(work.resolve())
    rng = random.Random(38112)
    seen,stats = set(),Counter()
    dest.mkdir(exist_ok=True,parents=True)
    with gzip.open(source(cache,'train.gz'),'rb') as f,(dest/'zh.tsv').open('w') as out:
        for i,line in enumerate(f):
            if i<1500000 or not re.search(b'[A-Za-z]',line):
                continue
            for msg in json.loads(line):
                s=msg.replace(' ','')
                if (not 10<len(s)<68 or zh.NOISE.search(s) or not re.fullmatch('[a-zA-Z一-鿿，。,!?！？]+',s)
                        or next(zh.normalize(s),None)):
                    continue
                for text in zh.SENTENCE.split(s):
                    if (not re.fullmatch('[一-鿿，,]{5,}[a-zA-Z]{1,12}[一-鿿，,]+',text)
                            or zh.PRIVATE.search(re.sub('[A-Za-z]+','',text)) or text in seen):
                        continue
                    seen.add(text)
                    latin=re.search('[A-Za-z]+',text)
                    prefix=text[:latin.start()]+'x'*len(latin[0])
                    count=sum(map(len,zh.HAN.findall(prefix)))
                    eligible=[]
                    for term in zh.jieba.cut(text[latin.end():],HMM=False):
                        if zh.HAN.fullmatch(term):
                            if count>=5:
                                eligible.append((count,prefix,term))
                            count+=len(term)
                        prefix+=term
                    if not eligible:
                        continue
                    groups={'first':eligible[0]}
                    if len(eligible)>1:
                        groups['later']=rng.choice(eligible[1:])
                    deep=[item for item in eligible if item[0]>=12]
                    if deep:
                        groups['long']=rng.choice(deep)
                    for name,item in groups.items():
                        print('switch',len(seen),name,*item,'',sep='\t',file=out)
                        stats[name]+=1
            if stats['long']>=2000:
                break
    print('insertion dev',dict(stats))


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ('cache','work','dest'):
        parser.add_argument(name,type=Path)
    parser.add_argument('--validation',action='store_true')
    args=parser.parse_args()
    (validation if args.validation else build)(args.cache,args.work,args.dest)
