"""Practice switching between full and abbreviated pinyin across a commit."""
from pathlib import Path
import hashlib
import random
import re
import shutil
from pypinyin import lazy_pinyin
from keys import CONTEXT, PINYIN, SEED, sample, row

# All switch points and pinyin are synthetic. A given input row never
# crosses a sentence boundary or an editor, and only contains public text.


def transitions(line, rng):
    phrases = [s for s in line.replace(' ','').split('，') if len(s)>=4]
    if not phrases:
        return
    sounds = lazy_pinyin(rng.choice(phrases))
    if not all(re.fullmatch('[a-z]+',s) for s in sounds):
        return
    split = rng.randint(1,len(sounds)-3)
    before, active = sounds[max(0,split-rng.randint(1,5)):split], sounds[split:split+rng.randint(3,11)]
    full = ''.join(before)[-12:]
    short = ''.join(s[0] for s in before)
    if full == short:
        return
    onset = ''.join(s[0] for s in active)
    letters = ''.join(active)
    mixed = ''.join(s[0] if rng.random() < .42 else s for s in active)
    if onset == letters:
        return
    yield 'full-initial', full, onset
    yield 'initial-full', short, letters
    if mixed!=onset and mixed!=letters:
        yield 'switch-mixed', full if rng.random()<.65 else short, mixed


def make(work,dest,base):
    rng = random.Random(SEED+43947)
    if base.resolve() == dest.resolve() or not base.stat().st_size or base.stat().st_size % (CONTEXT+1):
        raise ValueError('requires a separate, aligned base key stream')
    dest.parent.mkdir(exist_ok=True,parents=True)
    with dest.open('wb') as output:
        with base.open('rb') as src:
            shutil.copyfileobj(src,output)
        for group,limit,repeat in [('train',1270000,1),('general.train',70000,1),
                                    ('daily.train',12000,11),('travel.train',18000,4)]:
            start = output.tell()
            for line in sample(work,group,limit,rng):
                for _ in range(repeat):
                    for name,prev,now in transitions(line,rng):
                        if name=='initial-full' and rng.random()<.68:
                            continue
                        width=CONTEXT-1-len(prev)
                        output.write(bytes(row([prev,now[:width]],PINYIN)))
            print(group,(output.tell()-start)//(CONTEXT+1),flush=True)
    with dest.open('rb') as f:
        print(dest.stat().st_size//(CONTEXT+1),hashlib.file_digest(f,'sha256').hexdigest())


def cases(work,dest,split):
    rng=random.Random('daily/switch/6135/'+split)
    dest.mkdir(parents=True,exist_ok=True)
    with (dest/'zh.keys.tsv').open('w',encoding='utf-8') as out:
        for group,source in [('lccc',''),('daily','daily.'),('travel','travel.')]:
            with (work/(source+split+'.lines')).open(encoding='utf-8') as f:
                for i,line in enumerate(f):
                    for mode,prev,now in transitions(line.strip(),rng):
                        pos = rng.randrange(2,len(now))
                        print(group,i,mode,prev,now[:pos],now[pos],sep='\t',file=out)


if __name__=='__main__':
    import argparse
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('work',type=Path)
    p.add_argument('dest',type=Path)
    g=p.add_mutually_exclusive_group(required=True)
    g.add_argument('--base',type=Path)
    g.add_argument('--split',choices=('valid','test'))
    a=p.parse_args()
    if a.split:
        cases(a.work,a.dest,a.split)
    else:
        make(a.work,a.dest,a.base)
