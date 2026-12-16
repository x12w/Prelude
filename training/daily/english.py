"""English SODA dialogue turns, attributed Tatoeba sentences and localized everyday requests."""
import argparse
import bz2
from collections import Counter
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import re
import unicodedata as ud

import pyarrow.parquet as parquet

from sources import external, massive, source


REJECT = re.compile(r"[\d#@/<>]|https?|www\.|\b(?:tom|mary|passwords?|phones?|email|accounts?|"
                    r"address|postcode|fuck\w*|shit\w*|bitch\w*|nigg\w*|cunt\w*|porn\w*|suicide)\b")
WORD = re.compile("[a-z]+(?:'[a-z]+)?")
SEP = re.compile(r'[.?!;…\n]+')
PRIMARY_TRAIN = 500000
PRIMARY_EVAL = 3500


def normalize(text):
    text = ud.normalize('NFC', text).lower().replace('’', "'")
    if not 3 <= len(text) <= 320 or REJECT.search(text):
        return
    for part in SEP.split(text):
        tokens = WORD.findall(part)
        if 2 <= len(tokens) <= 32 and max(map(len, tokens)) <= 24:
            yield ' '.join(tokens)


def soda(cache, split):
    data = parquet.ParquetFile(source(cache, 'soda-' + split + '.parquet'))
    limit = PRIMARY_TRAIN if split == 'train' else PRIMARY_EVAL
    i = 0
    for block in data.iter_batches(batch_size=1024, columns=['dialogue'], use_threads=False):
        for turns in block.column(0).to_pylist():
            if i >= limit:
                return
            yield from turns
            i += 1


def extract(cache, work):
    work.mkdir(exist_ok=True, parents=True)
    authors, seen, counts = set(), set(), Counter()
    with ExitStack() as stack:
        files = {}

        def write(name, line, author=None):
            digest = hashlib.blake2s(line.encode(), digest_size=12).digest()
            if digest in seen:
                return
            seen.add(digest)
            if name == 'general':
                bucket = int.from_bytes(digest, 'big') % 100
                name += '.test' if bucket == 0 else '.valid' if bucket == 1 else '.train'
                if name == 'general.train':
                    authors.add(author)
            if name not in files:
                files[name] = stack.enter_context((work / (name + '.lines')).open('w', encoding='utf-8'))
            print(line, file=files[name])
            counts[name] += 1

        with bz2.open(source(cache, 'eng.bz2'), 'rt', encoding='utf-8') as f:
            for row in f:
                fields = row.split('\t')
                if len(fields) == 6 and fields[1] == 'eng' and fields[3] not in ('', r'\N'):
                    for line in normalize(fields[2]):
                        write('general', line, fields[3])
        (work / 'NOTICE.txt').write_text(
            "English sentences from Tatoeba (downloaded 2026-12-16).\n"
            "https://downloads.tatoeba.org/exports/per_language/eng/\n"
            "CC BY 2.0 FR https://creativecommons.org/licenses/by/2.0/fr/\n"
            "Filtered, normalized, deduplicated and tokenized by Prelude. "
            "Only trained parameters and dictionary words are distributed.\n"
            "Training contributors:\n" + ', '.join(sorted(authors)) + '\n')
        print('general', counts, 'authors', len(authors), flush=True)
        for split in ('train', 'valid', 'test'):
            for text in soda(cache, split):
                for line in normalize(text):
                    write(split, line)
            print('soda', split, counts[split], flush=True)
        requests = list(massive(cache, 'en'))
        for split in ('train', 'valid', 'test'):
            for name, text in requests:
                if name == split:
                    for line in normalize(text):
                        write('daily.' + name, line)
        for name, text in external(cache, 'en'):
            for line in normalize(text):
                write(name + '.test', line)
    (work/'stats.json').write_text(json.dumps(counts, sort_keys=True) + '\n')
    print(counts, flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('cache', type=Path)
    p.add_argument('output', type=Path)
    a = p.parse_args()
    extract(a.cache, a.output / 'en')
