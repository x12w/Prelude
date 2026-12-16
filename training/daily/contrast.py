"""Author-written paired diagnostics. No training code imports this module.

Fifty situations, four distances each and one correction per situation.
The four distances are related variations, not 200 independent observations.
"""
import argparse
from collections import Counter
import csv
from pathlib import Path


def cases():
    file = Path(__file__).with_name('contrast.tsv')
    for i, line in enumerate(t for t in file.read_text().splitlines() if t and not t.startswith('#')):
        domain, a, b, suffix, x, y = line.split('\t')
        if set(x.split('|')) & set(y.split('|')):
            raise ValueError('overlapping answers')
        long = '，我原来以为要等到明天才能确定，刚刚才知道今天就可以安排好，'
        if i==0:
            long = '，行李已经全都收拾好了，明天早上你要是有空的话，'
        for kind, extra in [('direct','，'),('medium','，这事我刚才已经想过了，'),
                            ('far','，我先跟你说一声，省得一会儿忙起来就忘了，'),('long',long)]:
            tail = extra+suffix
            if kind=='long' and len(tail)<=32:
                tail = extra+'你看，'+suffix
            if kind=='long' and (len(tail)<=32 or max(len(a),len(b))+len(tail)>64):
                raise ValueError((i,tail))
            yield domain, kind, a+tail, b+tail, x, y
        yield domain,'correction',b+'，刚才说错了，其实'+a+'，'+suffix,a+'，刚才说错了，其实'+b+'，'+suffix,x,y


def write(path):
    path.mkdir(parents=True, exist_ok=True)
    with (path/'zh.tsv').open('w') as f:
        for i,(domain,kind,a,b,x,y) in enumerate(cases()):
            for j,(s,expected) in enumerate(((a,x),(b,y))):
                print(domain,2*i+j,kind,len(s.replace('，','')),s,expected,'',sep='\t',file=f)
    print('pairs', i+1)


def analyze(inputs, decoded, report):
    output = {}
    with decoded.open() as file:
        for line in file:
            row = line.rstrip('\n').split('\t')
            if len(row)!=11 or row[6]!='next' or int(row[2]) in output:
                raise ValueError('expected a probe replay')
            output[int(row[2])] = row[10].split('|')
    groups = {}
    with report.open('w',newline='') as out:
        fw = csv.writer(out,delimiter='\t',lineterminator='\n')
        fw.writerow(['topic','case','slice','left','expected','top5','rank','other_rank'])
        for i,(domain,kind,a,b,x,y) in enumerate(cases()):
            scores = groups.setdefault(kind,Counter())
            ranks, others = [], []
            for j,(s,expected,other) in enumerate(((a,x,y),(b,y,x))):
                words=output[2*i+j]
                def rank(answers):
                    return min((words.index(w)+1 for w in answers.split('|') if w in words),default=99)
                r,t = rank(expected),rank(other)
                ranks.append(r)
                others.append(t)
                fw.writerow([domain,i//5,kind,s,expected,'|'.join(words[:5]),r if r!=99 else 0,t if t!=99 else 0])
            scores['n']+=1
            scores['changed3']+=output[2*i][:3]!=output[2*i+1][:3]
            scores['flip5']+=all(r<t for r,t in zip(ranks,others))
            for k in (1,3,5):
                scores['hit'+str(k)]+=sum(r<=k for r in ranks)
                scores['both'+str(k)]+=max(ranks)<=k
    if len(output)!=2*(i+1) or len(inputs.read_text().splitlines())!=len(output):
        raise ValueError('incomplete replay')
    for k,x in groups.items():
        print(k,dict(x))


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder',type=Path)
    parser.add_argument('--run')
    parser.add_argument('--output',type=Path)
    args=parser.parse_args()
    if args.run:
        analyze(args.folder/'zh.tsv',args.folder/args.run/'zh.tsv',args.output)
    else:
        write(args.folder)
