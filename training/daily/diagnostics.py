"""Pre-specified, author-written diagnostics. Never used as training examples.

The ordinary set accepts several natural choices in some cases. The distance
set measures whether a change beyond the last 32 characters changes *both*
predictions in the intended direction. Do not pool either set with corpora.
"""
import argparse
from collections import Counter
import csv
import hashlib
from pathlib import Path

HASH = {
    'common.tsv': '782eb05e0c639242f0b4532b8ca2d274feac5d3869cc23a7567e44546fa7c2a8',
    'distance.tsv': '5836eff5ce8f4a89ab53a3ab99560fe806f18043f37f1389addc24dcd33ba086',
    'scenarios.tsv': '00911b8bddc5077bc6477697c8ca60c5d893e27ed13e243893af36689bb86729',
}


def source(name):
    p = Path(__file__).with_name(name)
    if hashlib.sha256(p.read_bytes()).hexdigest() != HASH[name]:
        raise ValueError('the frozen diagnostics changed')
    for line in p.read_text().splitlines():
        if line and not line.startswith('#'):
            yield line.split('\t')


def prompts(extra=False):
    if not extra:
        for label, text, expected in source('common.tsv'):
            if len(text.replace('，','')) < 12:
                raise ValueError('short context')
            yield label, 'common', text, expected, ''
    for label, a, b, end, first, second in source('scenarios.tsv' if extra else 'distance.tsv'):
        if (set(first.split('|')) & set(second.split('|')) or len(end.replace('，',''))<=32
                or max(len(a),len(b))+len(end)>64):
            raise ValueError('invalid distance pair')
        yield label, 'distance', a+end, first, second
        yield label, 'distance', b+end, second, first


def input_rows(extra=False):
    return ''.join(f"{topic}\t{i}\t{group}\t{len(text.replace('，',''))}\t{text}\t{expected}\t\n"
                   for i,(topic,group,text,expected,_) in enumerate(prompts(extra)))


def score(directory, tag, report, extra=False):
    if (directory/'zh.tsv').read_text()!=input_rows(extra):
        raise ValueError('wrong inputs')
    with (directory/tag/'zh.tsv').open() as f:
        output = [line.rstrip('\n').split('\t') for line in f]
    totals = {'common': Counter(), 'distance': Counter()}
    with report.open('w',newline='') as f:
        writer = csv.writer(f,delimiter='\t',lineterminator='\n')
        writer.writerow(['id','topic','set','left','expected','top5','rank5','other5'])
        for i,(item,row) in enumerate(zip(prompts(extra),output,strict=True)):
            label, group, text, expected, opposite = item
            if len(row)!=11 or row[1]!=label or row[2]!=str(i) or row[3]!=group or row[6]!='next':
                raise ValueError('expected a matching -Dprobe=true replay')
            top = row[-1].split('|')
            def rank(values):
                return min((top.index(w)+1 for w in values.split('|') if w and w in top),default=99)
            r,t = rank(expected),rank(opposite)
            writer.writerow([i,label,group,text,expected,row[-1],r if r<=5 else 0,t if t<=5 else 0])
            counts = totals[group]
            counts['n'] += 1
            for k in (1,3,5):
                counts[f'hit{k}'] += r<=k
            if group=='distance':
                if i%2==0:
                    prev = r,t,top
                else:
                    counts['pairs'] += 1
                    counts['change3'] += prev[2][:3]!=top[:3]
                    counts['flip5'] += r<t and prev[0]<prev[1]
                    for k in (1,3,5):
                        counts[f'both{k}'] += max(r,prev[0])<=k
    for group, values in totals.items():
        if values:
            print(tag,group,dict(values))


def paired_report(directory):
    """Freeze the 30 original and 170 additional pairs separately. Report
    rank reversal only when both preferred answers outrank their alternatives.
    If neither answer is visible in the top five, it is a tie, never a win.
    """
    with (directory/'diagnostics-paired.tsv').open('w',newline='') as dst:
        fields=['version','slice','pairs','changed3','flip5','both1','both3','both5','hit1','hit3','hit5']
        writer=csv.DictWriter(dst,fields,delimiter='\t',lineterminator='\n',restval=0)
        writer.writeheader()
        for tag in ('before','clip32','after'):
            stats={}
            for name,source_name in [('diagnostics','distance.tsv'),('scenarios','scenarios.tsv')]:
                with (directory/f'{name}-{tag}.tsv').open() as f:
                    rows=[r for r in csv.DictReader(f,delimiter='\t') if r['set']=='distance']
                for (topic,a,b,end,x,y),u,v in zip(source(source_name),rows[::2],rows[1::2],strict=True):
                    if (u['left'],v['left'],u['expected'],v['expected'])!=(a+end,b+end,x,y):
                        raise ValueError('inconsistent pair order')
                    r,t = [(int(row['rank5']) or 99,int(row['other5']) or 99) for row in (u,v)]
                    direct = sum(any(w in stem for w in target.split('|')) for stem,target in [(a,x),(b,y)])
                    for group in ('all',name,('implicit','partial','repeated')[direct],'topic-'+topic):
                        c=stats.setdefault(group,Counter())
                        c['pairs']+=1
                        c['changed3']+=u['top5'].split('|')[:3]!=v['top5'].split('|')[:3]
                        c['flip5']+=r[0]<r[1] and t[0]<t[1]
                        for k in (1,3,5):
                            c[f'hit{k}']+=int(r[0]<=k)+int(t[0]<=k)
                            c[f'both{k}']+=max(r[0],t[0])<=k
            if stats['all']['pairs']!=200 or tag=='clip32' and stats['all']['changed3']:
                raise ValueError('bad paired count or unequal clipped prefixes')
            for group,counts in stats.items():
                writer.writerow(dict(version=tag,slice=group,**counts))


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('directory',type=Path)
    p.add_argument('--run')
    p.add_argument('--output',type=Path)
    p.add_argument('--extra',action='store_true')
    args = p.parse_args()
    if args.run:
        score(args.directory,args.run,args.output,args.extra)
    else:
        args.directory.mkdir(parents=True,exist_ok=True)
        (args.directory/'zh.tsv').write_text(input_rows(args.extra))
