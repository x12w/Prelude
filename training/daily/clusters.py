"""Reconstruct conversation membership for paired resampling. No speaker IDs.

The row numbers in the replays refer to a shuffled copy of the prepared
sentences. Reproduce exactly that ordering. For recurring utterances the
cleaning stage kept the first eligible conversation. Indices have meaning
only within the same language, split and source.
"""
import argparse
import csv
import gzip
import json
from pathlib import Path
import random
import zipfile

import pyarrow.parquet as parquet

import english
import mandarin
from cases import SEED
from independent import normalized, tokenizer
from sources import source


def groups(cache, split):
    with gzip.open(source(cache,split+'.gz'),'rb') as f:
        for n,raw in enumerate(f):
            for message in json.loads(raw):
                for line in mandarin.normalize(message):
                    yield 'zh','lccc',n,line
    name = 'val' if split=='valid' else split
    with zipfile.ZipFile(source(cache,'cross-'+name+'.zip')) as f:
        for n,conv in enumerate(json.loads(f.read(name+'.json')).values()):
            for turn in conv['messages']:
                if turn['role']=='usr':
                    for line in mandarin.normalize(turn['content']):
                        yield 'zh','travel',n,line
    soda = parquet.ParquetFile(source(cache,'soda-'+split+'.parquet'))
    i = 0
    for block in soda.iter_batches(batch_size=1024,columns=['dialogue'],use_threads=False):
        for turns in block.column(0).to_pylist():
            if i>=3500:
                break
            for turn in turns:
                for line in english.normalize(turn):
                    yield 'en','soda',i,line
            i += 1
        if i>=3500:
            break
    if split=='test':
        dialogs = json.loads(source(cache,'DiaBLa.json').read_text())['dialogues']
        french = tokenizer('fr')
        for i,conv in enumerate(dialogs.values()):
            for u in conv['utterances'].values():
                code = {'english':'en','french':'fr'}.get(u['language'])
                if code and u['original_text']:
                    for line in normalized(code,u['original_text'],french):
                        yield code,'diabla',i,line


def write(cache, root, dest, split, task):
    source_ids = {}
    for code,name,n,line in groups(cache,split):
        source_ids.setdefault((code,name),{}).setdefault(line,n)
    with (dest/'clusters.tsv').open('w') as out:
        for (code,name),idx in sorted(source_ids.items()):
            if task!='standard' and code!='zh':
                continue
            stem = split if name in ('lccc','soda') else name+'.'+split
            rows = (root/code/(stem+'.lines')).read_text().splitlines()
            seed = {'standard':f'{SEED}/{code}/{stem}', 'inside':'887410/'+stem,
                    'lengths':'lengths/12373/'+name}[task]
            random.Random(seed).shuffle(rows)
            keys = [idx[line.replace(' ','') if code=='zh' else line] for line in rows]
            for i,key in enumerate(keys):
                print(code,name,i,key,sep='\t',file=out)
            print(code,name,'lines',len(rows),'conversations',len(set(keys)))
            if code=='zh':
                # Ensure the recovered indices match real decoder inputs.
                with (dest/'zh.tsv').open() as f:
                    for group,i,_,_,left,answer,_ in csv.reader(f,delimiter='\t'):
                        if group==name and not rows[int(i)].replace(' ','').startswith(left+answer):
                            raise ValueError('mismatched input order')


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for k in ('cache','root','dest'):
        p.add_argument(k,type=Path)
    p.add_argument('--split',choices=['test','valid'],default='test')
    p.add_argument('--task',choices=['standard','inside','lengths'],default='standard')
    a = p.parse_args()
    write(a.cache,a.root,a.dest,a.split,a.task)
