"""Long English turns. The first 3,500 SODA dialogues belong to the primary
experiment. Here take one turn per *other* conversation, keep turns intact,
never concatenate sentences, and include out-of-vocabulary answers.
"""
import argparse
from collections import Counter, defaultdict
import hashlib
from pathlib import Path
import random
import unicodedata

import numpy as np
import pyarrow.parquet as parquet

from cases import SEED
from english import PRIMARY_EVAL, PRIMARY_TRAIN, REJECT, SEP, WORD
from report import conversation_ids
from sources import source


def features(s):
    words = s.split()
    for side,edge in enumerate((words[:8],words[-8:])):
        yield side,hashlib.blake2s(' '.join(edge).encode(),digest_size=12).digest()


def turns(cache,split):
    data = parquet.ParquetFile(source(cache,'soda-'+split+'.parquet'))
    n = 0
    for block in data.iter_batches(batch_size=1024,columns=['dialogue'],use_threads=False):
        for texts in block.column(0).to_pylist():
            n += 1
            if n<=(PRIMARY_TRAIN if split=='train' else PRIMARY_EVAL):
                continue
            for raw in texts:
                text = unicodedata.normalize('NFC',raw).lower().replace('’', "'")
                if not 30<=len(text)<=420 or REJECT.search(text):
                    continue
                for part in SEP.split(text):
                    words = WORD.findall(part)
                    if 18<=len(words)<=64 and max(map(len,words))<=24:
                        yield n,' '.join(words)


def supplement(cache,work):
    """Extend *only* the training stream. Keep the first model's vocabulary
    and all draws from the primary and longer evaluation sets unchanged.
    """
    base = work/'out/en'
    words = (base/'pack/vocab.txt').read_text().splitlines()
    vocab = {word:i for i,word in enumerate(words,2)}
    if len(vocab)!=12286:
        raise ValueError('expected the English word dictionary')
    # Exclude even a shared first or last eight words with the evaluation
    # turns. No text from a held-out turn is used to train the predictor.
    excluded = set()
    for split in ('valid','test'):
        for _,sentence in turns(cache,split):
            excluded.update(features(sentence))
    for path in sorted(base.glob('*.lines')):
        if path.stem.endswith('train'):
            continue
        with path.open() as f:
            for line in f:
                if line.count(' ')>=7:
                    excluded.update(features(line))
    pending = {}
    for _,sentence in turns(cache,'train'):
        edges = list(features(sentence))
        if not excluded.isdisjoint(edges):
            continue
        excluded.update(edges)
        pending[sentence] = None
    for path in sorted(base.glob('*train.lines')):
        if path.name=='supplement.train.lines':
            continue
        with path.open() as f:
            for line in f:
                if line.count(' ')>=17:
                    pending.pop(line.strip(),None)
    count = above = 0
    with (base/'supplement.train.lines').open('w') as f, (base/'supplement.train.words').open('wb') as stream:
        for sentence in pending:
            ids = [vocab.get(term,1) for term in sentence.split()]
            if ids.count(1)>len(ids)*.15:
                continue
            print(sentence,file=f)
            stream.write(np.asarray([0,*ids],dtype='<u2').tobytes())
            count += 1
            above += len(ids)>32
    print('supplementary English training turns',count,'over 32 words',above)


def gather(cache,work):
    seen = set()
    rows = defaultdict(list)
    for split in ('valid','test'):
        previous = 0
        for i,s in turns(cache,split):
            edges = list(features(s))
            if previous==i or any(e in seen for e in edges):
                continue
            rows[split].append((i,s))
            previous = i
            seen.update(edges)
    # Reject matches even if they were assigned to another source.
    excluded = set()
    for path in sorted((work/'out/en').glob('*.lines')):
        with path.open() as f:
            for line in f:
                if line.count(' ')>=7:
                    excluded.update(e for e in features(line) if e in seen)
    for split,items in rows.items():
        yield split,[s for i,s in items if not any(e in excluded for e in features(s))]


def choose(s, rng):
    words = s.split()
    # Choose from the longest available bucket to avoid undersampling
    # the rarest cases.
    start = 32 if len(words)>32 else 24 if len(words)>24 else 17
    j = rng.randrange(start,len(words))
    section = {17:'17-23',24:'24-31',32:'32-63'}[start]
    return section,j,' '.join(words[:j]),words[j],''


def generate(cache,work):
    for split,items in gather(cache,work):
        out = work/('english-'+split)
        out.mkdir(exist_ok=True)
        rng = random.Random('en-long-94137/'+split)
        rng.shuffle(items)
        rows = []
        counts = Counter()
        for i,s in enumerate(items):
            x = choose(s,rng)
            if counts[x[0]]>=(2500 if split=='valid' else 9200):
                continue
            counts[x[0]]+=1
            rows.append(('soda-extra',i,*x))
        print(split,len(items),dict(counts))
        if split=='test':
            groups = conversation_ids(work/'test')['en']
            with (out/'clusters.tsv').open('w') as f:
                for name in ('general','diabla','oasst'):
                    stem = name+'.test'
                    lines = (work/'out/en'/(stem+'.lines')).read_text().splitlines()
                    random.Random(f'{SEED}/en/{stem}').shuffle(lines)
                    for i,s in enumerate(lines):
                        if s.count(' ')>=17:
                            rows.append((name,i,*choose(s,rng)))
                            if name=='diabla':
                                print('en',name,i,groups[name,str(i)],sep='\t',file=f)
        with (out/'en.tsv').open('w') as f:
            for row in rows:
                print(*row,sep='\t',file=f)


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache',type=Path)
    p.add_argument('work',type=Path)
    p.add_argument('--supplement',action='store_true')
    args = p.parse_args()
    if args.supplement:
        supplement(args.cache,args.work)
    else:
        generate(args.cache,args.work)
