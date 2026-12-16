"""Predict actual keys across two words before either has been committed."""
import argparse
from pathlib import Path
import random
import re

from pypinyin import lazy_pinyin


def spellings(syllables,rng):
    initials = [s[0] for s in syllables]
    mixed = [s[0] if rng.random()<.42 else s for s in syllables]
    yield 'full', syllables
    yield 'initial', initials
    if ''.join(mixed) not in (''.join(syllables),''.join(initials)):
        yield 'mixed', mixed


def choices(row):
    left = ''
    n = 0
    for i, word in enumerate(row[:-1]):
        if n >= 12 and '，' not in (word, row[i+1]):
            yield left, word, row[i+1]
        left += word
        if word!='，':
            n += len(word)


def positions(row, rng):
    # Segmentation determines where to measure and which keys are correct.
    # At runtime the engine gets the visible characters and the current
    # editable spelling. It never gets the word boundary or the next word.
    candidates = list(choices(row))
    if not candidates:
        return
    left, first, second = rng.choice(candidates)
    syllables = lazy_pinyin(first+second)
    if len(syllables)!=len(first+second) or not all(re.fullmatch('[a-z]+',s) for s in syllables):
        return
    for style, codes in spellings(syllables,rng):
        raw = ''.join(codes)
        k = sum(map(len,codes[:len(first)]))
        if k>12:
            continue
        if k>1:
            yield left, style, raw, 'within', rng.randrange(1,k)
        yield left, style, raw, 'boundary', k
        if k<12 and len(raw)>k+1:
            yield left, style, raw, 'following', k+1


def uniform(text, rng):
    # A separate experiment without privileged word boundaries. Allow
    # the user to have committed even part of a word. Start no earlier
    # than 33 Han characters, never across punctuation.
    starts = []
    for phrase in re.finditer('[一-鿿]{2,}',text):
        for j in range(phrase.start(),phrase.end()-1):
            if j-text.count('，',0,j)>=33:
                starts.append((j,phrase.end()))
    if not starts:
        return
    i,end = rng.choice(starts)
    syllables = lazy_pinyin(text[i:min(i+8,end)])
    if not all(re.fullmatch('[a-z]+',s) for s in syllables):
        return
    for style, codes in spellings(syllables,rng):
        raw = ''.join(codes)
        if len(raw)>1:
            yield text[:i], style, raw, 'uniform', rng.randint(1,min(12,len(raw)-1))


def extended(work,split):
    source = work/('overflow-'+split)
    folder = work/('preedit-'+split)
    folder.mkdir(exist_ok=True)
    longest = {}
    with (source/'zh.tsv').open() as f:
        for line in f:
            group,index,part,n,left,*_ = line.rstrip('\n').split('\t')
            if part=='33plus-words':
                continue
            key = group,index
            if key not in longest or int(n)>longest[key][0]:
                longest[key] = int(n),left
    rng = random.Random('preedit/77310/'+split)
    with (folder/'preedit.tsv').open('w') as out:
        for (group,index),(_,text) in longest.items():
            for item in uniform(text,rng):
                print(group,*item,sep='\t',file=out)


def build(work, split, limit=2000):
    directory = work/split
    directory.mkdir(exist_ok=True)
    with (directory/'preedit.tsv').open('w') as out:
        for source in sorted((work/'out/zh').glob('*'+split+'.lines')):
            if source.stem.split('.')[-1]!=split:
                continue
            group = source.stem.split('.')[0] if '.' in source.stem else 'lccc'
            rng = random.Random('preedit/82551/'+source.stem)
            pool = source.read_text().splitlines()
            rng.shuffle(pool)
            used = 0
            for line in pool:
                rows = list(positions(line.split(),rng))
                if rows:
                    for item in rows:
                        print(group,*item,sep='\t',file=out)
                    used += 1
                    if used>=limit:
                        break
            print('preedit',split,group,used)


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work',type=Path)
    parser.add_argument('split',choices=['valid','test'])
    parser.add_argument('--extended',action='store_true')
    args = parser.parse_args()
    if args.extended:
        extended(args.work,args.split)
    else:
        build(args.work,args.split)
