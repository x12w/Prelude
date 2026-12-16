"""Recheck source overlap and post-filter split membership independently of training."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path

from sources import LOCALES, source


def lccc(cache, output):
    def dialogues(split):
        with gzip.open(source(cache, split+'.gz'), 'rb') as f:
            for record in f:
                yield tuple(s.replace(' ','') for s in json.loads(record))
    partitions = {}
    for split in ('test','valid'):
        for conversation in dialogues(split):
            partitions.setdefault(conversation, split)
    pending = dict(partitions)
    with output.open('w') as f:
        print('train_rows','split','unique_dialogues','shared_dialogues',sep='\t',file=f)
        for n,conversation in enumerate(dialogues('train'),1):
            pending.pop(conversation,None)
            if n not in (120000,400000,600000,1500000,6820506):
                continue
            for which in ('valid','test'):
                total = sum(s==which for s in partitions.values())
                remainder = sum(s==which for s in pending.values())
                print(n,which,total,total-remainder,sep='\t',file=f)
        if n!=6820506:
            raise ValueError('different LCCC release')


def identity(code,line):
    # Match each language's text representation, independent of reading IDs.
    if code=='zh':
        return line.strip().replace(' ','').replace('，','')
    if code=='en':
        return line.strip()
    return ' '.join(term.partition(':')[0] for term in line.split()).lower()


def verify(root, output):
    leaks = []
    with output.open('w') as dst:
        print('code','train','valid','test','train_valid','train_test','valid_test',sep='\t',file=dst)
        for code in LOCALES:
            def lines(split):
                names = sorted((root/code).glob('*'+split+'.lines'))
                if not names:
                    raise ValueError('missing '+code+' '+split)
                for path in names:
                    # These Korean subsets are intentionally repeated for reporting.
                    if path.name.startswith('questions.') or path.stem.split('.')[-1]!=split:
                        continue
                    with path.open() as f:
                        for line in f:
                            yield identity(code,line)
            valid, test = set(lines('valid')), set(lines('test'))
            n = tv = tt = 0
            for item in lines('train'):
                tv += item in valid
                tt += item in test
                n += 1
            vt = len(valid & test)
            print(code,n,len(valid),len(test),tv,tt,vt,file=dst,sep='\t',flush=True)
            if tv or tt or vt or not (n and valid and test):
                leaks.append(code)
    if leaks:
        raise ValueError('overlapping or empty training/evaluation partitions for '+', '.join(leaks))


def manifest(root,dest):
    with dest.open('w') as out:
        for path in sorted(root.glob('??/*.lines')):
            with path.open('rb') as f:
                digest = hashlib.file_digest(f,'sha256').hexdigest()
            print(digest, ' '+path.relative_to(root).as_posix(),file=out)


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for key in ('cache','root','reports'):
        p.add_argument(key,type=Path)
    a = p.parse_args()
    a.reports.mkdir(exist_ok=True,parents=True)
    verify(a.root,a.reports/'split-overlap.tsv')
    manifest(a.root,a.reports/'streams.sha256')
    lccc(a.cache,a.reports/'mirror-overlap.tsv')
