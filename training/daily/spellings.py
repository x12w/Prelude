"""Long-context spelling regression, including multi-word compositions.

Replay with PredictionEval -Ddeferred=true. The engine must consume the full
input, including in abbreviated and mixed modes. A perfect prefix alone does
not count. Keep the same contexts and spellings across both source trees.
"""
import argparse
import csv
import hashlib
import random
import re
from pathlib import Path

from pypinyin import lazy_pinyin


def examples(line, rng, phrase, sentence=False):
    terms = line.split()
    choices = []
    n = 0
    for i,s in enumerate(terms):
        if s == '，':
            continue
        if n>=12:
            if not phrase:
                if 2<=len(s)<=5:
                    choices.append((i,s))
            else:
                tail = s
                for t in terms[i+1:]:
                    if t=='，' or len(tail)+len(t)>(16 if sentence else 8):
                        break
                    tail += t
                    if len(tail)>=(11 if sentence else 4):
                        choices.append((i,tail))
        n += len(s)
    if not choices:
        return
    i, word = rng.choice(choices)
    py = lazy_pinyin(word)
    if len(py)!=len(word) or not all(re.fullmatch('[a-z]+',p) for p in py):
        return
    left = ''.join(terms[:i])
    full = ''.join(py)
    shortened = ''.join(p[0] for p in py)
    mixed = ''.join(p[0] if i%2 else p for i,p in enumerate(py))
    yield 'full',left,full,word
    yield 't9_full',left,full,word
    if full!=shortened:
        yield 'initial',left,shortened,word
    if mixed not in (full,shortened):
        yield 'mixed',left,mixed,word
    if not phrase:
        yield 'half',left,full[:(len(full)+1)//2],word


def generate(work, split, dest, limit, sentence=False):
    from cases import SEED
    with dest.open('w') as f, dest.with_suffix('.indices').open('w') as indices:
        for name in ('lccc','travel','daily'):
            prefix = '' if name=='lccc' else name+'.'
            for phrase in ((True,) if sentence else (False,True)):
                group = name+('-sentence' if sentence else '-phrase' if phrase else '-word')
                rng = random.Random(f'zh/202612/{group}/{split}')
                lines = (work/(prefix+split+'.lines')).read_text().splitlines()
                # Record the row number used by cases.py for conversation-level
                # resampling. This independent shuffle must not affect examples.
                standard = list(lines)
                random.Random(f'{SEED}/zh/{prefix}{split}').shuffle(standard)
                position = {line:i for i,line in enumerate(standard)}
                if len(position)!=len(lines):
                    raise ValueError('non-unique spelling source')
                rng.shuffle(lines)
                count = 0
                for line in lines:
                    items = list(examples(line,rng,phrase,sentence))
                    if not items:
                        continue
                    for case in items:
                        print(group,*case,sep='\t',file=f)
                        print(name,position[line],sep='\t',file=indices)
                    count+=1
                    if count>=limit:
                        break
                print(group,count)
    print(hashlib.sha256(dest.read_bytes()).hexdigest())


def early(folder):
    """A separate test for one/two keys and direct single-character choices.

    Derive the rows from the existing frozen draws. Keep the originals and
    their indices untouched so the two studies are independently reproducible.
    """
    dest = folder/'early.tsv'
    with dest.open('w') as out, dest.with_suffix('.indices').open('w') as refs:
        def emit(group, task, left, code, word, name, i):
            for layout in ('','t9_'):
                print(group,layout+task,left,code,word,sep='\t',file=out)
                print(name,i,sep='\t',file=refs)

        with (folder/'typed.tsv').open() as src, (folder/'typed.indices').open() as ids:
            for line,ref in zip(src,ids,strict=True):
                group,task,left,full,word = line.rstrip('\n').split('\t')
                if not group.endswith('-word') or task!='full' or len(full)<3:
                    continue
                name,i = ref.strip().split('\t')
                for count in (1,2):
                    emit(group,'first'+str(count),left,full[:count],word,name,i)
        with (folder/'zh.tsv').open() as src:
            for name,i,part,n,left,word,full in csv.reader(src,delimiter='\t'):
                if name in ('lccc','travel','daily') and part=='long' and len(word)==1 and full:
                    emit(name+'-single','first1',left,full[0],word,name,i)
                    emit(name+'-single','full',left,full,word,name,i)
    print('early',hashlib.sha256(dest.read_bytes()).hexdigest())


def mistakes(folder):
    """Use the established four single-edit tasks on the same long prefixes.

    The older chat benchmark deliberately clips to ten characters. Reuse its
    key offsets, including the same QWERTY neighbour convention, here.
    """
    import sys
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from chat_eval import inputs
    dest = folder/'mistakes.tsv'
    with dest.open('w') as out, dest.with_suffix('.indices').open('w') as refs:
        with (folder/'typed.tsv').open() as src, (folder/'typed.indices').open() as ids:
            for line,ref in zip(src,ids,strict=True):
                group,task,left,full,word = line.rstrip('\n').split('\t')
                if task!='full' or len(full)<3:
                    continue
                phones = lazy_pinyin(word)
                if ''.join(phones)!=full:
                    raise ValueError('inconsistent reference spelling')
                seed = hashlib.sha256(line.encode()).digest()
                for kind,code in inputs('inside',phones,seed):
                    if kind in ('swap','miss','repeat','neighbor'):
                        print(group,kind,left,code,word,sep='\t',file=out)
                        refs.write(ref)
    print('mistakes',hashlib.sha256(dest.read_bytes()).hexdigest())


def summarize(inputs, before, after, dest):
    from report import conversation_ids, paired
    clusters = conversation_ids(inputs.parent).get('zh')
    membership = None
    if clusters:
        membership = {}
        with inputs.open() as src, inputs.with_suffix('.indices').open() as indices:
            for i,(line,ref) in enumerate(zip(src,indices,strict=True)):
                group = line.partition('\t')[0]
                name,row = ref.strip().split('\t')
                if group.partition('-')[0]!=name:
                    raise ValueError('spelling source mismatch')
                # MASSIVE provides utterances, not multi-turn conversations.
                membership[group,str(i)] = row if name=='daily' else clusters[name,row]
    rows = []
    errors = {}
    sentence = inputs.name == 'sentence.tsv'
    for path in (before,after):
        ranks = {}
        with inputs.open() as src, path.open() as pred:
            for i,(case,out) in enumerate(zip(src,pred,strict=True)):
                name,kind,left,_,word = case.rstrip('\n').split('\t')
                group,task,rank,shown,*extra = out.rstrip('\n').split('\t')
                if (group,task)!=(name,kind):
                    raise ValueError('case mismatch')
                if len(extra)!=int(sentence):
                    raise ValueError('11–16 character tests require -DpairedEdits=true')
                if sentence:
                    counts = errors.setdefault((group,task),[0,0,0])
                    if not rows:
                        counts[0] += len(word)
                    counts[1+len(rows)] += int(extra[0])
                key = ('zh',name,str(i),'long',str(len(left)),str(len(word)),kind)
                ranks[key] = (int(rank),0,0)
        rows.append(ranks)
    records = [{k:v for k,v in r.items() if not k.endswith('ms')}
               for r in paired(*rows,clusters=membership) if r['slice']=='long']
    if sentence:
        for r in records:
            chars,old,new = errors[r['corpus'],r['task']]
            r.update(chars=chars,edits_before=old,edits_after=new,
                     cer_before=round(100*old/chars,3),cer_after=round(100*new/chars,3))
    with dest.open('w',newline='') as f:
        writer = csv.DictWriter(f,fieldnames=list(records[0]),delimiter='\t',lineterminator='\n')
        writer.writeheader()
        writer.writerows(records)


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('work',type=Path)
    p.add_argument('cases',type=Path)
    p.add_argument('--split',choices=['valid','test'],default='valid')
    p.add_argument('--limit',type=int,default=500)
    p.add_argument('--sentence',action='store_true',help='11 to 16 uncommitted characters after at least 12 Han characters')
    p.add_argument('--report',nargs=3,type=Path,metavar=('BEFORE','AFTER','OUTPUT'))
    args = p.parse_args()
    if args.report:
        summarize(args.cases,*args.report)
    else:
        generate(args.work,args.split,args.cases,args.limit,args.sentence)
        if not args.sentence and args.cases.name=='typed.tsv' and (args.cases.parent/'zh.tsv').exists():
            early(args.cases.parent)
            mistakes(args.cases.parent)
