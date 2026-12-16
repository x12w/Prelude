"""Hold out complete interviews from Corpus of Spoken Mandarin, DOI 10.17632/4nz3mv2bj7.1.

Unscripted speech transcripts are an independent stress test. No audio, speaker
labels, transcripts, predictions or interview identifiers go into the app.
"""
import argparse
from collections import Counter
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile

import mandarin
from long_cases import sample
from sources import SOURCES, source


def paragraphs(path):
    with zipfile.ZipFile(path) as z:
        xml = z.getinfo('word/document.xml')
        if xml.file_size > 32 << 20:
            raise ValueError('oversize XML')
        document = ET.fromstring(z.read(xml))
    for para in document.findall('.//{*}p'):
        text = ''.join(t.text or '' for t in para.findall('.//{*}t')).strip()
        if not text or para.find('.//{*}highlight') is not None:
            continue
        yield text


def examples(cache, work):
    groups, pending, first, last = 0, {}, set(), set()
    stats = Counter()
    for name in sorted(SOURCES):
        if not name.endswith('.docx'):
            continue
        groups += 1
        for text in paragraphs(source(cache, name)):
            if re.match(r'(?i)^(Interview\s*\d+|[A-Za-z0-9_.-]+\.txt)', text):
                groups += 1
                continue
            match = re.fullmatch(r'([一-鿿]{1,12})\s*[：:]\s*(.*)', text)
            if not match or match[1] in ('解说','旁白','画外音','字幕','导语'):
                continue
            stats['turns'] += 1
            for fragment in mandarin.SENTENCE.split(match[2].replace(' ', '')):
                if (re.search(r'[：:（()）【】]',fragment) or mandarin.PRIVATE.search(fragment)
                        or mandarin.NOISE.search(fragment)):
                    continue
                phrase = mandarin.OTHER.sub('，',fragment).strip('，')
                key = phrase.replace('，','')
                if not 34 <= len(key) <= 320:
                    continue
                if key[:14] in first or key[-14:] in last:
                    stats['similar'] += 1
                    continue
                first.add(key[:14])
                last.add(key[-14:])
                pending[key] = (groups,phrase)
    for f in sorted(work.glob('*.lines')):
        with f.open() as lines:
            for line in lines:
                if len(line) >= 34 and pending.pop(line.strip().replace(' ', '').replace('，', ''), None):
                    stats['overlap'] += 1
    ids, text = zip(*pending.values())
    mandarin.jieba.dt.tmp_dir = str(work.resolve())
    print(dict(stats), 'groups', len(set(ids)), 'long sentences', len(ids), flush=True)
    return list(zip(ids, mandarin.segment(text).splitlines(), strict=True))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('cache', type=Path)
    parser.add_argument('work', type=Path)
    parser.add_argument('dest', type=Path)
    args = parser.parse_args()
    args.dest.mkdir(exist_ok=True, parents=True)
    with (args.dest/'zh.tsv').open('w') as out, (args.dest/'interviews.tsv').open('w') as ids:
        sample(examples(args.cache, args.work), 'spoken', out, 10000, ids)
