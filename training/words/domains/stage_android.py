#!/usr/bin/env python3
"""Stage only the browseable seed. The signed interest feed uses exactly the same index."""
import sys
from pathlib import Path

from domain import Lexicons, digest, encode, require

HEADER = 'id\tcategory\ttitle\tintro\ttags\tversion\tcount\tsize\tsha256\texamples'
BUNDLES = 'id\ttitle\tmembers'
MAX_CATALOG = 256 * 1024
MAX_PACK = 512 * 1024


def line(*fields):
    fields = list(map(str, fields))
    require(all(field and not any(c in field for c in '\r\n\t\0') for field in fields), '兴趣目录字段有误')
    return '\t'.join(fields)


def content(lib, key):
    """Each download is self-contained, including the definitions for its own entries."""
    words = lib.entries[key]
    data = encode(words, lib.catalog[key]['version'])
    notes = ''.join(line(word, lib.notes[key, word]) + '\n'
                    for word, _, _ in words if (key, word) in lib.notes)
    head = line('PreludeInterest1', key, len(data)) + '\n'
    body = head.encode('ascii') + data + notes.encode('utf-8')
    require(len(body) <= MAX_PACK, f'{key} exceeds interest file limit')
    return body


def compile_feed(lib):
    index = [HEADER]
    files = {}
    for key, item in lib.catalog.items():
        words = lib.entries[key]
        data = content(lib, key)
        sha = digest(data)
        files[sha + '.pdi'] = data
        # A few examples, without weights or definitions, allow preview before download.
        examples = '|'.join(word + ':' + reading for word, reading, _ in words[:3])
        index.append(line(key, item['category'], item['title'], item['intro'], ' '.join(item['tags']),
                          item['version'], len(words), len(data), sha, examples))
    index.append(BUNDLES)
    for key, group in lib.bundles.items():
        index.append(line(key, group['title'], ' '.join(group['members'])))
    data = ('\n'.join(index) + '\n').encode('utf-8')
    require(len(data) <= MAX_CATALOG and len(files) == len(lib.catalog) <= 512
            and sum(map(len, files.values())) <= 8*1024*1024
            and sum(map(len, lib.entries.values())) <= 100000, '兴趣目录超出上限')
    return data, files


def stage(destination, locales=False):
    # Both catalogs can fit their own limits but overflow the client's combined
    # directory, or reuse a bundle ID. Run the feed check before creating assets.
    from interest_feed import combined
    index, _ = compile_feed(Lexicons())
    doc = dict(size=len(index), sha256=digest(index), revoked=[])
    assets = {'catalog.tsv': index}
    if locales:
        from locale_feed import compile_locales
        more, _ = compile_locales()
        doc.update(localesSize=len(more), localesSha256=digest(more))
        assets['locales.tsv'] = more
    combined(doc, list(assets.values()))
    destination.mkdir(parents=True, exist_ok=False)
    for name, data in assets.items():
        (destination / name).write_bytes(data)


if __name__ == '__main__':
    if len(sys.argv) != 2 and not (len(sys.argv) == 3 and sys.argv[2] == '--locales'):
        sys.exit('Usage: stage_android.py NEW_ASSET_FOLDER [--locales]')
    stage(Path(sys.argv[1]), len(sys.argv) == 3)
