"""Independent topical conversations. Only words left of the cursor in
the *current* message reach the input method. Prior messages are used
offline to tag a subset of multi-character targets for reporting only.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import random

from cases import positions
import mandarin as zh
from sources import source


def referenced(words, previous, rng):
    """One earlier-mentioned word after at least twelve visible Han."""
    length = 0
    eligible = []
    for i,word in enumerate(words):
        if word=='，':
            continue
        if length>=12 and len(word)>=2 and word in previous:
            eligible.append((i,length))
        length += len(word)
    if eligible:
        i,n = rng.choice(eligible)
        return 'referenced',n,''.join(words[:i]),words[i],''


def conversations(cache):
    for domain in ('film','music','travel'):
        for split in ('dev','test'):
            data = json.loads(source(cache,f'kd-{domain}-{split}.json').read_bytes())
            for chat in data:
                yield domain,[row['message'].replace(' ','') for row in chat['messages']]


def build(cache,work,dest):
    stats = Counter()
    pending = {}
    for group,(domain,messages) in enumerate(conversations(cache),1):
        stats['conversations'] += 1
        stats['messages'] += len(messages)
        previous = ''
        for message in messages:
            for text in zh.normalize(message):
                key = text.replace('，','')
                pending.setdefault(key,(domain,group,text,previous))
            # Keep prior turns out of both the scored text and the resulting TSV.
            previous += '\n'+message
    for path in sorted(work.glob('*.lines')):
        with path.open() as f:
            for line in f:
                if pending.pop(line.strip().replace(' ','').replace('，',''),None):
                    stats['overlap'] += 1
    zh.jieba.dt.tmp_dir = str(work.resolve())
    rows = list(pending.values())
    segments = zh.segment([text for _,_,text,_ in rows]).splitlines()
    dest.mkdir(exist_ok=True,parents=True)
    rng = random.Random(392184)
    with (dest/'zh.tsv').open('w') as out,(dest/'clusters.tsv').open('w') as clusters:
        for index,((domain,group,text,previous),sentence) in enumerate(zip(rows,segments,strict=True)):
            assert sentence.replace(' ','')==text
            tokens = sentence.split()
            cases = list(positions('zh',tokens,rng))
            repeated = referenced(tokens,previous,rng)
            if repeated:
                cases.append(repeated)
            if cases:
                print('zh','kdconv',index,group,sep='\t',file=clusters)
            for case in cases:
                stats[case[0]] += 1
                if case[0]=='long':
                    stats[domain] += 1
                print('kdconv',index,*case,sep='\t',file=out)
    print(dict(stats))


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ('cache','work','dest'):
        parser.add_argument(key,type=Path)
    args = parser.parse_args()
    build(args.cache,args.work,args.dest)
