"""Independent, synthetic long user turns from OpenCSG's Chinese SmolTalk.

Use neither assistant text nor cross-turn context. Pick one contiguous sentence
per turn, keeping the dialogue number solely for clustered confidence intervals.
This source is evaluation only and must not enter the language or key models.
"""
import argparse
from collections import Counter
from pathlib import Path

import mandarin as zh
from long_cases import dialogue_sample
from sources import source


def sentence(message):
    text = message.replace(' ', '')
    if len(text)>320 or zh.PRIVATE.search(text) or zh.NOISE.search(text):
        return
    fragments = [zh.OTHER.sub('，', s).strip('，') for s in zh.SENTENCE.split(text)]
    return max((s for s in fragments if 35<=len(s.replace('，',''))<=192 and s.count('，')<=12),
               key=lambda s:len(s.replace('，','')), default=None)


def turns(cache,stats):
    import pyarrow.parquet as pq
    dataset = pq.ParquetFile(source(cache,'everyday.parquet'))
    for batch in dataset.iter_batches(512, columns=['conversations','system_prompt_key']):
        for row in batch.to_pylist():
            if row['system_prompt_key']!='everyday':
                raise ValueError('unexpected source subset')
            stats['dialogues'] += 1
            for turn in row['conversations']:
                if turn['role']!='user':
                    continue
                stats['user'] += 1
                yield stats['dialogues'],sentence(turn['content'])


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for name in ('cache','work','dest'):
        p.add_argument(name, type=Path)
    args = p.parse_args()
    stats = Counter()
    dialogue_sample(turns(args.cache,stats),args.work,args.dest,'smoltalk',stats)
