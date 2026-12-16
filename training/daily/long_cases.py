"""Length slices and long external translated instructions. These are test inputs only.

One target per sentence *within* a slice. Different slices can share sentences.
The separate 33plus-words slice selects a multi-character target before sampling.
All characters through the end of the prefix count for truncation, including commas.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import random

import mandarin
from sources import source


def external(cache, work):
    # Additional long prompts. Avoid keeping variants of an instruction with
    # identical openings or endings. No input, response or other metadata.
    prefixes, endings, pending = set(), set(), {}
    with source(cache, 'coig.jsonl').open() as src:
        for line in src:
            text = json.loads(line)['trans_instruction'].replace(' ', '')
            if len(text) > 256:
                continue
            for fragment in mandarin.SENTENCE.split(text):
                if mandarin.PRIVATE.search(fragment) or mandarin.NOISE.search(fragment):
                    continue
                phrase = mandarin.OTHER.sub('，', fragment).strip('，')
                key = phrase.replace('，','')
                if (not 35 <= len(key) <= 160 or phrase.count('，') > 8
                        or key[:11] in prefixes or key[-11:] in endings):
                    continue
                prefixes.add(key[:11])
                endings.add(key[-11:])
                pending[key] = phrase
                break
    for path in sorted(work.glob('*.lines')):
        with path.open() as f:
            for line in f:
                pending.pop(line.strip().replace(' ', '').replace('，', ''), None)
    mandarin.jieba.dt.tmp_dir = str(work.resolve())
    print('COIG distinct prompts',len(pending), flush=True)
    return mandarin.segment(pending.values()).splitlines()


def sample(rows, group, out, limit, clusters=None, code=None):
    rows = list(rows)
    rng = random.Random('lengths/12373/' + group)
    rng.shuffle(rows)
    sizes = Counter()
    for i, row in enumerate(rows):
        if clusters is not None:
            cluster, row = row
            print(*([code] if code is not None else []), group, i, cluster, sep='\t', file=clusters)
        left, options = '', {}
        for word in row.split():
            if left and word != '，':
                length = len(left.replace('，', ''))
                label = next(key for top, key in [(11,'1-11'),(19,'12-19'),(32,'20-32'),(48,'33-48'),
                        (64,'49-64'),(128,'65-128'),(1000,'129plus')] if length <= top)
                item = (length,left,word)
                if (group not in ('coig', 'spoken', 'smoltalk', 'cs-dialogue') and not group.startswith('overflow-')) or length > 32:
                    options.setdefault(label, []).append(item)
                if length >= 33 and len(word) >= 2:
                    options.setdefault('33plus-words', []).append(item)
            left += word
        for part, choices in options.items():
            if sizes[part] < limit:
                print(group, i, part, *rng.choice(choices), '', sep='\t', file=out)
                sizes[part] += 1
    print(group, dict(sizes), flush=True)


def dialogue_sample(turns, work, dest, group, stats):
    """One contiguous sentence per turn, from an external evaluation source."""
    pending, starts, ends = {}, set(), set()
    for speaker, text in turns:
        if not text:
            continue
        key = text.replace('，','')
        if key[:12] in starts or key[-12:] in ends:
            stats['similar'] += 1
            continue
        starts.add(key[:12])
        ends.add(key[-12:])
        pending[key] = (speaker,text)
    blocked = set()
    for path in sorted(work.glob('*.lines')):
        with path.open() as lines:
            for line in lines:
                if len(line)<12:
                    continue
                key = line.strip().replace(' ','').replace('，','')
                if key[:12] in starts:
                    blocked.add(key[:12])
                if key[-12:] in ends:
                    blocked.add(key[-12:])
    rows = [(unit,text) for k,(unit,text) in pending.items() if k[:12] not in blocked and k[-12:] not in blocked]
    stats.update(overlap=len(pending)-len(rows),selected=len(rows),groups=len(set(g for g,_ in rows)))
    print(group,dict(stats))
    mandarin.jieba.dt.tmp_dir = str(work.resolve())
    segments = mandarin.segment(t for _,t in rows).splitlines()
    samples = [(g,words) for (g,_),words in zip(rows,segments,strict=True)]
    dest.mkdir(parents=True,exist_ok=True)
    with (dest/'zh.tsv').open('w') as out, (dest/'clusters.tsv').open('w') as clusters:
        sample(samples,group,out,len(samples),clusters=clusters,code='zh')


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache', type=Path)
    p.add_argument('work', type=Path)
    p.add_argument('dest', type=Path)
    p.add_argument('--limit', type=int, default=4000)
    args = p.parse_args()
    args.dest.mkdir(exist_ok=True, parents=True)
    with (args.dest/'zh.tsv').open('w') as dst:
        for f in sorted(args.work.glob('*test.lines')):
            if f.stem.split('.')[-1] != 'test':
                continue
            kind = f.stem.split('.')[0] if '.' in f.stem else 'lccc'
            sample(f.read_text().splitlines(),kind,dst,args.limit)
        sample(external(args.cache, args.work), 'coig', dst, args.limit)
