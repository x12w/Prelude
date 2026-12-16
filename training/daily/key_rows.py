"""Additional current-prefix training for both pinyin layouts and English.

The nine-key layout principally receives full readings. Use matching pairs
of letter/digit sequences per sentence and balance the smaller request sets
by sampling new split points, instead of replaying identical keystrokes.
"""
import argparse
from hashlib import file_digest
from pathlib import Path
import random
import re

from pypinyin import lazy_pinyin

from keys import CONTEXT, PINYIN, T9, TO_DIGITS, SEED, row, sample, english


def readings(sounds, rng):
    begin = 0 if rng.random()<.72 else rng.randrange(len(sounds)-1)
    syllables = sounds[begin:begin+24]
    cut = rng.randint(1,min(len(syllables)-1,5)) if rng.random()<.55 else 0
    kind = rng.random()
    frequency = rng.uniform(.2,.75)
    if kind<.34:
        short = [s[0] for s in syllables]
    elif kind<.62:
        short = [s[0] if rng.random()<frequency else s for s in syllables]
    else:
        short = syllables
    for mode,spelling in ((PINYIN,short),(T9,short if rng.random()<.21 else syllables)):
        prev,now = ''.join(spelling[:cut])[-12:],''.join(spelling[cut:])
        if len(now)>CONTEXT and rng.random()<.54:
            # Long active compositions leave no space for a previous word.
            prev,now = '',now[rng.randint(1,len(now)-CONTEXT):]
        pieces = [prev,now] if prev else [now]
        if mode==T9:
            pieces = [s.translate(TO_DIGITS) for s in pieces]
        yield row(pieces,mode)


def make(work, out):
    rng = random.Random(SEED+709)
    letters = re.compile('[a-z]+')
    with out.open('wb') as dest:
        for split,limit,repeat in [('train',980000,1),('general.train',80000,1),
                                   ('travel.train',18000,4),('daily.train',12000,9)]:
            start = dest.tell()
            for text in sample(work/'zh',split,limit,rng):
                parts = [s for s in text.replace(' ','').split('，') if len(s)>=2]
                if not parts:
                    continue
                sounds = lazy_pinyin(rng.choice(parts))
                if not all(letters.fullmatch(s) for s in sounds):
                    continue
                for _ in range(repeat):
                    for sentence in readings(sounds,rng):
                        dest.write(bytes(sentence))
            print('zh',split,(dest.tell()-start)//(CONTEXT+1),flush=True)
        for split,limit,repeat in [('train',625000,1),('general.train',310000,1),('daily.train',12000,6)]:
            start = dest.tell()
            for text in sample(work/'en',split,limit,rng):
                for _ in range(repeat):
                    for sentence in english(text,rng):
                        dest.write(bytes(sentence))
            print('en',split,(dest.tell()-start)//(CONTEXT+1),flush=True)
    with out.open('rb') as f:
        print(file_digest(f,'sha256').hexdigest())


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work',type=Path)
    parser.add_argument('output',type=Path)
    args = parser.parse_args()
    make(args.work,args.output)
