"""Count only the closed inventory on the two local LCCC-base *training* views.

This is an optional refresh step. The build uses the checked-in aggregate bins.
It never needs a corpus download, raw utterances, users or the validation/test sets.
"""

import argparse
from collections import Counter
import gzip
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile

from common import BLOCK, HAN, HERE, ROOT, digest, inventory, require, write

STREAM = "279bdd9009854bf89d806fff3081bf3d97996eca46e807fc7ef1e0e89f2079b6"
RAW = "2162e0ed923fba62329cabf7e1493fbe59248afc94a62508e4abdea61e624627"
LABELS = '内含 词界 分句首 分句尾 整分句 整条消息 首段 末段'
KINDS = ('整条相邻', '末段到首段', '同条相邻分句')
PUNCT = '。！？!?…，,、；;—~～.·'
SPLIT = re.compile('[' + re.escape(PUNCT) + ']+')
NOISE = re.compile(
    r'[a-zA-Z@0-9#<>/\[\]]|微[信博]号|加我|链接|傻[逼比]|卧槽|妈的|他妈|去死|操你|尼玛|滚蛋|艹|屌|鸡巴|婊子'
)
TERMINAL = re.compile('[' + re.escape(PUNCT) + ']+$')


def bin_lower(n):
    return 0 if n < 8 else 1 << (n.bit_length() - 1)


def scan(keys, path, tmp):
    program = tmp / 'roles'
    subprocess.run(['g++', '-O3', '-std=c++17', HERE / 'positions.cpp', '-o', program], check=True)
    answer = subprocess.check_output([program, path], input='\n'.join(keys) + '\n', encoding='utf-8')
    meta, *stats = (tuple(map(int, l.split('\t'))) for l in answer.splitlines())
    for total, bound, start, end, whole in stats:
        require(
            total >= bound >= whole and total >= start >= whole and total >= end >= whole,
            'invalid role counts',
        )
    return meta, dict(zip(keys, stats, strict=True))


def parse_message(msg):
    """Do not bridge partial, filtered or intervening messages."""
    if not isinstance(msg, str):
        raise ValueError('invalid dialogue')
    msg = msg.replace(' ', '')
    if not msg or len(msg) > 96 or NOISE.search(msg) or BLOCK.search(msg):
        return
    clean = msg.strip(PUNCT)
    if not clean:
        return
    parts = SPLIT.split(clean)
    if not all(map(HAN.fullmatch, parts)):
        return
    return msg, parts


def end_mark(msg):
    tail = TERMINAL.search(msg)
    end = tail.group() if tail else ''
    if not end:
        mark = '无尾标'
    elif '?' in end or '？' in end:
        mark = '含问号'
    elif '!' in end or '！' in end:
        mark = '含叹号'
    elif '…' in end or '..' in end or '。。' in end:
        mark = '点列'
    elif '~' in end or '～' in end:
        mark = '波浪号'
    else:
        mark = '其他标点'
    return mark


def analyze(msg, vocabulary):
    parsed = parse_message(msg)
    if not parsed:
        return
    msg, parts = parsed
    clause = [p if p in vocabulary else '' for p in parts]
    whole = clause[0] if len(clause) == 1 else ''
    mark = end_mark(msg) if whole else ''
    return whole, clause, mark


def tally(dialogues, keys):
    votes = [Counter() for _ in range(3)]
    pairs = [Counter() for _ in KINDS]
    marks = Counter()
    count = total = accepted = 0
    for dialogue in dialogues:
        count += 1
        if count % 1_000_000 == 0:
            print('dialogues processed', count, flush=True)
        if not isinstance(dialogue, list):
            raise ValueError('invalid input')
        totals = [set() for _ in range(3)]
        edges = [set() for _ in KINDS]
        markings = set()
        prev = last = ''
        for msg in dialogue:
            total += 1
            info = analyze(msg, keys)
            if info is None:
                prev = last = ''
                continue
            accepted += 1
            w, parts, punctuation = info
            if w:
                totals[0].add(w)
                markings.add((w, punctuation))
                if prev:
                    edges[0].add((prev, w))
            if parts[0]:
                totals[1].add(parts[0])
                if last:
                    edges[1].add((last, parts[0]))
            if parts[-1]:
                totals[2].add(parts[-1])
            for p, q in zip(parts, parts[1:]):
                if p and q:
                    edges[2].add((p, q))
            prev, last = w, parts[-1]
        for i in range(3):
            if totals[i]:
                votes[i].update(totals[i])
            if edges[i]:
                pairs[i].update(edges[i])
        if markings:
            marks.update(markings)
    return (count, total, accepted), votes, pairs, marks


def key_hash(words):
    return hashlib.sha256('\n'.join(words).encode()).hexdigest()


def create(out, folder):
    out.mkdir(parents=True, exist_ok=False)
    raw = folder / 'raw/train.gz'
    stream = folder / 'out/zh/train.lines'
    require(digest(raw) == RAW and digest(stream) == STREAM, 'unknown training streams')
    forms = sorted(w for w in inventory() if HAN.fullmatch(w))
    with tempfile.TemporaryDirectory() as tmp:
        info, byword = scan(forms, stream, Path(tmp))
    print('normalized', info, len(forms), flush=True)
    with gzip.open(raw, 'rb') as f:
        lengths, votes, pairs, marks = tally(map(json.loads, f), set(forms))
    require(lengths[0] == 6_820_506 and info[0] == 13_947_852, 'training split size')
    write(
        out / 'counts.tsv',
        '写法 ' + LABELS,
        ([w] + list(map(bin_lower, (*byword[w], *(tab[w] for tab in votes)))) for w in forms),
    )
    write(
        out / 'adjacent.tsv',
        '来源 前段 后段 对话数下界',
        (
            (kind, a, b, bin_lower(n))
            for kind, table in zip(KINDS, pairs, strict=True)
            for (a, b), n in sorted(table.items())
            if n >= 16
        ),
    )
    write(
        out / 'marks.tsv',
        '写法 尾标 对话数下界',
        ((w, m, bin_lower(n)) for (w, m), n in sorted(marks.items()) if n >= 16),
    )
    summary = dict(
        keys=key_hash(forms),
        training_lines=info[0],
        clauses=info[1],
        han=info[2],
        dialogues=lengths[0],
        messages=lengths[1],
        accepted=lengths[2],
        normalized_sha256=STREAM,
        raw_train_sha256=RAW,
        terms=len(forms),
    )
    print(summary)
    (out / 'sample.json').write_text(
        json.dumps(summary, sort_keys=True, indent=2) + '\n', encoding='utf-8'
    )


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('out', type=Path)
    cli.add_argument('--folder', type=Path, default=ROOT / 'data/daily')
    args = cli.parse_args()
    create(args.out, args.folder)
