"""Make the aggregate tables used in the daily prediction report.

Read only named evaluation summaries. Exclude prompts, candidate lists and
timings from concurrent JVM runs. The separate Android benchmark measures
timing under controlled conditions.
"""
import argparse
from collections import defaultdict
import csv
from pathlib import Path

LANGUAGES = ('zh','en','ja','ko','es','fr','de','pt','ru')
KEYS = ('n','before1','after1','before3','after3')
COUNTS = ('code','corpus','slice','task','n','clusters',
          'before1','after1','delta1','before3','after3','delta3','low3','high3',
          'before5','after5','delta5','gained1','lost1','gained3','lost3','gained5','lost5')


def read(folder, stem):
    with (folder/(stem+'.tsv')).open(encoding='utf-8') as f:
        yield from csv.DictReader(f,delimiter='\t')


def save(folder, stem, records):
    rows = list(records)
    if not rows:
        raise ValueError('empty table '+stem)
    with (folder/(stem+'.tsv')).open('w',encoding='utf-8',newline='') as dest:
        out = csv.DictWriter(dest,fieldnames=list(rows[0]),delimiter='\t',lineterminator='\n')
        out.writeheader()
        out.writerows(rows)


def paired(record):
    n = int(record['n'])
    for side in ('before','after'):
        a,b,c = [int(record[side+k]) for k in ('1','3','5')]
        if not 0 <= a <= b <= c <= n:
            raise ValueError('invalid top-k counts')
    for k in ('1','3','5'):
        old,new,won,lost = [int(record[name+k]) for name in ('before','after','gained','lost')]
        if not (old+won-lost==new and 0<=won<=n-old and 0<=lost<=old):
            raise ValueError('inconsistent pairs')
    return {key:(record.get(key) or '-') if key=='clusters' else record[key] for key in COUNTS}


def totals(folder):
    # Sum non-overlapping sources *within* an input mode. No pooling of
    # language keyboards, layouts, sampling schemes or first and later keys.
    sums = defaultdict(lambda:[0]*len(KEYS))
    for stem in ('test','key-switch-test','pack-first-before'):
        for r in read(folder,stem):
            code,task,part = r['code'],r['task'],r['slice']
            if (task.startswith('key-') and part=='keys' or
                    task in ('key','first-key') and part=='long'):
                row = sums[code,part,task]
                for j,k in enumerate(KEYS):
                    row[j] += int(r[k])
    if {k[0] for k in sums} != set(LANGUAGES):
        raise ValueError('incomplete key results')
    for key in sorted(sums,key=lambda x:(LANGUAGES.index(x[0]),*x[1:])):
        yield dict(zip(('code','slice','task',*KEYS),(*key,*sums[key]),strict=True))


def word_tables(folder):
    clips = ('','clip10','clip32','word10','word32')
    arch = ('gru32same-attention','gru64same-attention')
    for sample,variants in (
        ('test',(*clips,'clip1','clip8','clip16','no-tails',*arch)),
        ('overflow-test',(*clips,'unrelated','no-tails',*arch)),
        ('lengths',(*clips,'unrelated',*arch)),
        ('spoken',(*clips,'unrelated',*arch)),
        ('smoltalk',('','clip32','word32','unrelated')),
        ('transcript',('','clip32','word32','unrelated')),
        ('cloze',('','last3','clip10','continuous')),
        ('inside-test',('','no-tails')), ('closing-test',('','no-tails')),
        ('english-test',('','clip8','clip16')), ('japanese',('','continuous')),
        ('japanese-editor',('',)), ('japanese-segmentation',('',)),
        ('kdconv',('','clip10')), ('risa',('',)), ('ascend',('','cut')),
        ('message-test',('','cut','unrelated')), ('quantities-test',('','cut')),
        ('history',('',)),('contacts-test',('',))):
        for ref in variants:
            name = sample+('-'+ref if ref else '')
            for r in read(folder,name):
                if r['task']!='next':
                    continue
                if sample=='test' and (not ref or r['slice'] not in ('long','long-multi','long-single')):
                    continue
                if sample in ('overflow-test','lengths','spoken','smoltalk','transcript'):
                    if r['slice']!='33plus-words' and (ref or sample=='lengths'):
                        continue
                yield {'report':name,**paired(r)}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('reports',type=Path)
    p.add_argument('output',type=Path)
    args = p.parse_args()
    folder, dest = args.reports,args.output
    dest.mkdir(parents=True,exist_ok=True)
    if dest.resolve()==folder.resolve():
        p.error('summary output must be separate from the source reports')
    save(dest,'primary',(paired(r) for r in read(folder,'test')))
    save(dest,'words',word_tables(folder))
    save(dest,'keyboard',totals(folder))
    save(dest,'spelling',({'report':name,**paired(r),
         **{k:r.get(k) or '-' for k in ('chars','edits_before','edits_after','cer_before','cer_after')}}
         for name in ('early','typed','sentence','mistakes') for r in read(folder,name)))
    save(dest,'pool',({'report':name,**r}
         for name in ('cloze','test','overflow-test','lengths','spoken','inside-test','smoltalk','transcript')
         for r in read(folder,'pool-'+name)))
    save(dest,'context',({'reference':ref or 'before','dataset':r['dataset'],**paired(r)}
         for ref in ('','clip32','word32','unrelated')
         for r in read(folder,'strata'+('-'+ref if ref else ''))))
    save(dest,'agreement',({'reference':r['reference'],**paired(r)} for r in read(folder,'agreement')))
    save(dest,'first-keys',({'report':stem,**r} for stem in ('context-keys-zh','context-keys-en')
         for r in read(folder,stem) if r['slice']=='long' and r['position']=='first'))
    save(dest,'switching',(paired(r) for r in read(folder,'key-switch-test') if r['slice']=='keys'))
    for stem in ('saved-keys','continuity','diagnostics-paired','legacy-chat','letters','touch'):
        save(dest,stem,read(folder,stem))


if __name__=='__main__':
    main()
