"""Extra, non-official LCCC length stress test. Never pass this to the fitter.

The mirror calls this split 'train'. These individual messages could not enter
the training streams at all (they exceed preprocessing limits). Other turns in
the same dialogue might have entered them, so split those cases off explicitly.
Use one utterance per dialogue and identify duplicates before choosing targets.
"""
import argparse
from collections import Counter, defaultdict
import gzip

import json
from pathlib import Path

import mandarin as zh
from long_cases import sample
from sources import source


def collect(cache, work):
    seen, beginnings, endings, skipped = set(), set(), set(), Counter()
    pending = {}
    def add(turn, index):
        candidates = []
        for i, message in enumerate(turn):
            text = message.replace(' ', '')
            if len(text) < 65 or len(text) > 384:
                continue
            if zh.PRIVATE.search(text) or zh.NOISE.search(text):
                continue
            # Reject the entire message if training could see even one sentence of it.
            if next(zh.normalize(message), None) is not None:
                continue
            for item in zh.SENTENCE.split(text):
                phrase = zh.OTHER.sub('，', item).strip('，')
                key = phrase.replace('，', '')
                if 65 <= len(key) <= 192 and phrase.count('，') <= 15:
                    candidates.append((i,key,phrase))
        if not candidates:
            return
        i,key,phrase = max(candidates, key=lambda a:len(a[1]))
        if key in seen or key[:16] in beginnings or key[-16:] in endings:
            skipped['near'] += 1
            return
        seen.add(key)
        beginnings.add(key[:16])
        endings.add(key[-16:])
        if index < 1500000:
            skipped['prior'] += 1
            return
        related = any(next(zh.normalize(s),None) for j,s in enumerate(turn) if j!=i)
        pending[key] = (related,phrase)

    for split in ('test','valid','train'):
        with gzip.open(source(cache,split+'.gz'),'rb') as stream:
            for i,line in enumerate(stream):
                # A qualifying turn must contain at least 65 Han characters.
                if len(line) >= 3*65:
                    add(json.loads(line), i if split=='train' else -1)
    # Also remove long matching beginnings/endings from the actual streams.
    forbidden = set()
    for path in sorted(work.glob('*.lines')):
        with path.open() as f:
            for line in f:
                if len(line)<16:
                    continue
                key = line.strip().replace(' ','').replace('，','')
                if key[:16] in beginnings:
                    forbidden.add(key[:16])
                if key[-16:] in endings:
                    forbidden.add(key[-16:])
    valid, test = defaultdict(list), defaultdict(list)
    for key,(related,phrase) in pending.items():
        if key[:16] in forbidden or key[-16:] in forbidden:
            skipped['match'] += 1
            continue
        name = 'overflow-turn' if related else 'overflow-dialogue'
        # A fixed new validation partition for comparisons between context lengths.
        split = valid if zh.fingerprint(key) % 5 == 0 else test
        split[name].append(phrase)
    print('removed',dict(skipped),flush=True)
    return valid, test


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for name in ('cache','work','dest'):
        p.add_argument(name,type=Path)
    args = p.parse_args()
    zh.jieba.dt.tmp_dir = str(args.work.resolve())
    for suffix,groups in zip(('valid','test'), collect(args.cache,args.work)):
        dest = args.dest / ('overflow-'+suffix)
        dest.mkdir(exist_ok=True,parents=True)
        with (dest/'zh.tsv').open('w') as out:
            for name, phrases in sorted(groups.items()):
                print(suffix,name,len(phrases),flush=True)
                sample(zh.segment(phrases).splitlines(),name,out,5000)
