"""External speech check, using only the text files of CS-Dialogue.

All source partitions are evaluation only. Do not read audio, demographic
annotations, other speakers' text or concatenate across edited spans.
"""
import argparse
from collections import Counter
from pathlib import Path
import re

import mandarin as zh
from long_cases import dialogue_sample
from sources import source


def sentence(raw):
    # Speaker tags, redactions, numbers, names and language changes are
    # boundaries. No surrounding fragments are pasted together.
    text = raw.replace(' ', '').replace(',', '，')
    if zh.PRIVATE.search(text) or zh.NOISE.search(text) or re.search('我叫|名字叫|手机号|身份证号',text):
        return None
    pieces = (s.strip('，') for s in re.findall('[一-鿿，]+',text))
    han = lambda s: len(s.replace('，',''))
    return max((s for s in pieces if 35<=han(s)<=192 and s.count('，')<=12), key=han, default=None)


def turns(cache,stats):
    people = {}
    for split in ('dev','test','train'):
        with source(cache,'cs-'+split+'.txt').open() as lines:
            for line in lines:
                stats['turns'] += 1
                field = line.split(maxsplit=1)
                if len(field)<2:
                    continue
                tag, raw = field
                if not re.fullmatch(r'ZH-CN_U[0-9]{4}_S[0-9]_[0-9]+',tag):
                    raise ValueError('unexpected CS-Dialogue utterance key')
                speaker = tag.partition('_')[2].partition('_')[0]
                group = people.setdefault(speaker,len(people))
                yield group,sentence(raw)


if __name__=='__main__':
    p = argparse.ArgumentParser(description=__doc__)
    for name in ('cache','work','dest'):
        p.add_argument(name,type=Path)
    args = p.parse_args()
    stats = Counter()
    dialogue_sample(turns(args.cache,stats),args.work,args.dest,'cs-dialogue',stats)
