"""Counterfactual reduction in letter taps on a fixed set of held-out targets.

Assume full pinyin or direct English, exact-match selection in the first
three for one tap, no cost to keep typing and no final commit cost. Report
both empty input alone and one optional second look halfway through typing.
This is an opportunity estimate, not a measurement of human typing speed.
"""
import csv
from collections import defaultdict
from pathlib import Path

from report import read


def savings(length, next_rank, prefix_rank):
    if 1 <= next_rank <= 3:
        net = max(length-1,0)
        return net,net
    if length >= 3 and 1 <= prefix_rank <= 3:
        return 0,length//2-1
    return 0,0


def measure(sample, destination):
    records = []
    for code in ('zh','en'):
        runs = [read(sample/tag/(code+'.tsv')) for tag in ('before','after')]
        groups = defaultdict(list)
        with (sample/(code+'.tsv')).open() as f:
            for corpus,ident,part,size,_,answer,raw in csv.reader(f,delimiter='\t'):
                if part!='long' or not raw or not raw.isascii() or not raw.isalpha():
                    continue
                key = (code,corpus,ident,part,size,str(len(answer)))
                values = [len(raw)]
                for ranks in runs:
                    nxt = ranks[key+('next',)][0]
                    half = ranks[key+('prefix',)][0] if len(raw)>=3 else 0
                    values.extend(savings(len(raw),nxt,half))
                groups[corpus,part].append(values)
                if code=='zh' and len(answer)>1:
                    groups[corpus,part+'-multi'].append(values)
        for (corpus,part),rows in sorted(groups.items()):
            letters,old,old_half,new,new_half = map(sum,zip(*rows))
            if not (0 <= old <= old_half <= letters and 0 <= new <= new_half <= letters):
                raise ValueError('invalid savings')
            records.append(dict(code=code,corpus=corpus,slice=part,n=len(rows),letters=letters,
                                before=old,after=new,before_with_half=old_half,after_with_half=new_half,
                                delta_per_100=round(100*(new-old)/letters,3),
                                delta_with_half_per_100=round(100*(new_half-old_half)/letters,3)))
    with destination.open('w',newline='') as f:
        writer = csv.DictWriter(f,fieldnames=list(records[0]),delimiter='\t',lineterminator='\n')
        writer.writeheader()
        writer.writerows(records)


if __name__=='__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('sample',type=Path)
    parser.add_argument('output',type=Path)
    a = parser.parse_args()
    measure(a.sample,a.output)
