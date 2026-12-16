"""Spelling augmentation for the Mandarin and English key model. Public training inputs only."""
from pathlib import Path
import re, argparse, random,hashlib
from pypinyin import lazy_pinyin
from keys import SEED,CONTEXT,TO_DIGITS,ENGLISH,PINYIN,T9,sample,row,english

def at_cursor(mode, syllables, cut, rng):
    previous = ''.join(syllables[:cut])[-12:]
    active = ''.join(syllables[cut:])
    n = len(active)
    if len(previous)+1+n > CONTEXT:
        # Each possible end point is eligible. Do not condition on future keys
        # beyond picking a training position. Same chronological crop as Android.
        end = rng.randint(1,n) if rng.random()<.80 else n
        if end>=CONTEXT-1:
            previous = ''
        elif len(previous)+end>=CONTEXT:
            previous = previous[end-CONTEXT+1:]
        active = active[max(0,end-CONTEXT):end]
    pieces = [previous,active] if previous else [active]
    if mode==T9:
        pieces = [s.translate(TO_DIGITS) for s in pieces]
    return row(pieces, mode)

def continuation(phones, rng):
    begin = 0 if rng.random()<.78 else rng.randrange(len(phones)-1)
    syllables = phones[begin:begin+48]
    before = rng.randint(1,min(5,len(syllables)-1)) if rng.random()<.55 else 0
    initial = [s[0] for s in syllables]
    rate = .42 if rng.random()<.7 else rng.uniform(.23,.69)
    mixed = [s[0] if rng.random()<rate else s for s in syllables]
    yield at_cursor(PINYIN,syllables,before,rng)
    yield at_cursor(PINYIN,mixed,before,rng)
    if rng.random()<.72:
        yield at_cursor(PINYIN,initial,before,rng)
    yield at_cursor(T9,syllables if rng.random()<.94 else mixed,before,rng)

def make(work,path):
    rng = random.Random(SEED+42316)
    letters = re.compile('[a-z]+')
    with path.open('wb') as f:
        for group,limit,repeat in [('train',2460000,1),('general.train',85000,2),
                                   ('daily.train',12000,30),('travel.train',18000,8)]:
            start = f.tell()
            for text in sample(work/'zh',group,limit,rng):
                pieces = [s for s in text.replace(' ','').split('，') if len(s)>=2]
                if not pieces:
                    continue
                phones = lazy_pinyin(rng.choice(pieces))
                if not all(letters.fullmatch(s) for s in phones):
                    continue
                for _ in range(repeat):
                    for item in continuation(phones,rng):
                        f.write(bytes(item))
            print('zh',group,(f.tell()-start)//(CONTEXT+1),flush=True)
        for group,limit,repeat in [('train',1950000,1),('general.train',900000,1),('daily.train',12000,22)]:
            start = f.tell()
            for text in sample(work/'en',group,limit,rng):
                for _ in range(repeat):
                    for item in english(text,rng):
                        f.write(bytes(item))
            print('en',group,(f.tell()-start)//(CONTEXT+1),flush=True)
    with path.open('rb') as stream:
        print(hashlib.file_digest(stream,'sha256').hexdigest())

if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work',type=Path)
    parser.add_argument('output',type=Path)
    args = parser.parse_args()
    make(args.work,args.output)
