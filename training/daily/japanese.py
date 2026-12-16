"""External stress test of Japanese editor recovery with UD token boundaries.

Keep exactly one contiguous Japanese span per UD sentence. Gold boundaries
select a target. In the editor condition the Java replay removes all spaces
before handing the prefix to the keyboard. No reading labels are supplied.
"""
import argparse
from pathlib import Path
import random
import re

from sources import source

JP = re.compile('[ぁ-ゖァ-ヶ一-鿿々ー]+')


def spans(path):
    for block in path.read_text().split('\n\n'):
        current, best = [], []
        for row in block.splitlines():
            if row.startswith('#') or not row:
                continue
            fields = row.split('\t')
            if not fields[0].isdigit():
                continue
            word = fields[1]
            if JP.fullmatch(word):
                current.append(word)
            else:
                if len(current)>len(best):
                    best = current
                current = []
        longest = max((best,current),key=len)
        if len(longest)>1:
            yield longest


def build(cache,work,output):
    output.mkdir(parents=True,exist_ok=True)
    seen = set()
    for path in sorted(work.glob('*.lines')):
        with path.open() as f:
            for line in f:
                seen.add(''.join(term.partition(':')[0] for term in line.split()))
    with (output/'ja.tsv').open('w') as dest:
        for split in ('test','dev'):
            path = source(cache,'ja_gsd-ud-'+split+'.conllu')
            rng = random.Random('gsd/712712/'+split)
            for i,words in enumerate(spans(path)):
                text = ''.join(words)
                if text in seen:
                    continue
                seen.add(text)
                for name,n in [('all',1),('long',8)]:
                    if len(words)>n:
                        j = rng.randrange(n,len(words))
                        print('gsd-'+split,i,name,j,' '.join(words[:j]),words[j],'',sep='\t',file=dest)


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('cache','work','output'):
        parser.add_argument(name,type=Path)
    a = parser.parse_args()
    build(a.cache,a.work,a.output)
