"""Out-of-domain Mandarin requests. Neither RiSAWOZ split is used for fitting or selection.

Use unmodified user turns only. Slots define an extra whole-span test, without
access to the dialogue goal, annotation, previous turn or right context at replay.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import random

from pypinyin import lazy_pinyin

from cases import LETTERS, positions
import mandarin as zh
from sources import source


def spans(text, actions):
    # An annotated need does not imply the user literally typed it. Require an
    # exact match for a request field or an inform value, including unseen ones.
    answers = set()
    for act, _, field, value in actions:
        act = act.strip()
        if act not in ('Request', 'Inform'):
            continue
        word = (field if act == 'Request' else value).replace(' ', '')
        if len(word) < 2 or not zh.HAN.fullmatch(word):
            continue
        at = text.find(word)
        if at > 0 and text.count(word) == 1:
            answers.add((act.lower(), text[:at], word))
    return sorted(answers)


def examples(cache, work):
    pending, seen = {}, set()
    stats = Counter()
    # Pool the published development and test dialogues for an external check.
    for split in ('dev','test'):
        rows = json.loads(source(cache, 'risa-'+split+'.json').read_text())
        for dialog in rows:
            if dialog['dialogue_id'] in seen:
                raise ValueError('repeated dialogue')
            seen.add(dialog['dialogue_id'])
            group = len(seen)
            for turn in dialog['dialogue']:
                stats['turns'] += 1
                for text in zh.normalize(turn['user_utterance']):
                    key = text.replace('，','')
                    if key not in pending:
                        pending[key] = (group, text, spans(text, turn['user_actions']))
    stats['dialogues'] = len(seen)
    # Reject normalized duplicate sentences across every prepared split.
    for f in sorted(work.glob('*.lines')):
        with f.open() as lines:
            for sentence in lines:
                if pending.pop(sentence.strip().replace(' ','').replace('，',''), None):
                    stats['overlap'] += 1
    entries = list(pending.values())
    zh.jieba.dt.tmp_dir = str(work.resolve())
    words = zh.segment([t for _,t,_ in entries]).splitlines()
    print(dict(stats), 'sentences', len(entries), flush=True)
    return zip(entries, words, strict=True)


def emit(entries, dest):
    dest.mkdir(exist_ok=True, parents=True)
    rng, counts = random.Random(3491338), Counter()
    with (dest/'zh.tsv').open('w') as out, (dest/'clusters.tsv').open('w') as clusters:
        for row, ((unit, text, answers), segmented) in enumerate(entries):
            assert segmented.replace(' ','') == text
            def record(group, cases):
                written = False
                for case in cases:
                    counts[group,case[0]] += 1
                    print(group,row,*case,sep='\t',file=out)
                    written = True
                if written:
                    print('zh',group,row,unit,sep='\t',file=clusters)

            record('risa-user', positions('zh', segmented.split(), rng))
            for name in ('request','inform'):
                rows = []
                for label in ('all','long'):
                    cutoff = 12 if label == 'long' else 1
                    choices = [(left, word) for kind,left,word in answers if kind == name
                               and len(left.replace('，','')) >= cutoff]
                    if choices:
                        left, word = rng.choice(choices)
                        py = ''.join(lazy_pinyin(word))
                        rows.append((label,len(left.replace('，','')),left,word,py if LETTERS.fullmatch(py) else ''))
                record('risa-'+name, rows)
    print(dict(counts))


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache', type=Path)
    p.add_argument('work', type=Path)
    p.add_argument('dest', type=Path)
    args = p.parse_args()
    emit(examples(args.cache,args.work), args.dest)
