"""Outside-domain evaluation only: public, reviewed, non-synthetic user questions.

The source calls this partition train. This project never fits on OASST.
Reject matches against every local split before exposing the new test inputs.
"""
import argparse
from collections import defaultdict
from pathlib import Path
import unicodedata
import json

import pyarrow.parquet as parquet

import english
import mandarin
from extend import EXCLUDE, keystrokes, tokenizer
from sources import source, LOCALES


def normalized(code, text, tokenize):
    if code == 'zh':
        for phrase in mandarin.normalize(text):
            yield mandarin.segment([phrase]).strip()
    elif code == 'en':
        yield from english.normalize(text)
    else:
        text = unicodedata.normalize('NFC', text)
        if not 2 <= len(text) <= 155 or EXCLUDE.search(text):
            return
        row = list(tokenize(text))
        if 2 <= len(row) <= 28 and all(keystrokes(code, r) for _,r in row):
            yield ' '.join(s.lower() + ':' + r for s, r in row)


def identity(code, line):
    if code == 'zh':
        return line.replace(' ', '').replace('，', '')
    if code == 'en':
        return line
    return ' '.join(term.partition(':')[0] for term in line.split())


def collect(cache, out):
    fields = ['role','deleted','review_result','synthetic','lang','text','detoxify.toxicity']
    questions = defaultdict(list)
    for block in parquet.ParquetFile(source(cache,'oasst.parquet')).iter_batches(
            batch_size=1024,columns=fields,use_threads=False):
        for r in block.to_pylist():
            code = r['lang'].split('-')[0]
            if (code in LOCALES and r['role']=='prompter' and not r['deleted'] and
                    r['review_result'] and not r['synthetic'] and ((r['detoxify'] or {}).get('toxicity') or 0) < .4):
                questions[code].append(r['text'])
    for code, pool in questions.items():
        if len(pool)<50:
            print(code,'insufficient prompts',len(pool))
            continue
        work = out / code
        if code == 'zh':
            mandarin.jieba.dt.tmp_dir = str(work.resolve())
        tokenize = None if code in ('en','zh') else tokenizer(code)
        items = {}
        for q in pool:
            # At most one utterance per prompt, no speaker identifiers.
            s = next(normalized(code,q,tokenize),None)
            if s:
                items[identity(code,s)] = s
        n = len(items)
        for path in sorted(work.glob('*.lines')):
            if path.name == 'oasst.test.lines':
                continue
            with path.open(encoding='utf-8') as f:
                for line in f:
                    items.pop(identity(code,line.strip()),None)
        print(code,len(pool),n,len(items),flush=True)
        (work/'oasst.test.lines').write_text(''.join(s+'\n' for s in items.values()),encoding='utf-8')
        stats = json.loads((work/'stats.json').read_text())
        stats.get('split', stats)['oasst.test'] = len(items)
        (work/'stats.json').write_text(json.dumps(stats,sort_keys=True)+'\n')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache', type=Path)
    p.add_argument('out', type=Path)
    args = p.parse_args()
    collect(args.cache,args.out)
