"""Small shared routines for the Chinese dialogue inventory (local files only)."""

import csv
import hashlib
import re
import unicodedata
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
HAN = re.compile('[一-鿿]+')
BLOCK = re.compile(
    (ROOT / 'prediction/exclusions.txt').read_text(encoding='utf-8').strip()
    + r'|[零〇一二三四五六七八九两兩幺壹贰叁肆伍陆柒捌玖]{3,}'
)
CHANT = re.compile(r'(.)\1\1')


def require(ok, why):
    if not ok:
        raise ValueError(why)


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda: f.read(1 << 20), b''):
            h.update(block)
    return h.hexdigest()


def read(path, header=None):
    with path.open('r', encoding='utf-8', newline='') as f:
        reader = csv.DictReader(f, delimiter='\t', quoting=csv.QUOTE_NONE)
        if header is not None:
            require(reader.fieldnames == header.split(), f'{path.name} header')
        for i, row in enumerate(reader, 2):
            require(None not in row and None not in row.values(), f'{path.name}:{i} columns')
            yield row


def write(path, header, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    fields = header.split() if isinstance(header, str) else header
    with path.open('w', encoding='utf-8', newline='\n') as f:
        if fields:
            print(*fields, sep='\t', file=f)
        for i, row in enumerate(rows, 2):
            parts = list(map(str, row))
            require(not fields or len(fields) == len(parts), f'{path.name}:{i} columns')
            require(not any(re.search(r'[\t\r\n\0]', s) for s in parts), f'{path.name}:{i} control')
            print(*parts, sep='\t', file=f)


def inventory():
    entries = {}
    for row in read(HERE / 'inventory.tsv', '主题 意图 位置 适用 语体 对象 语气 提示 写法'):
        forms = row.pop('写法').split(' ')
        require(all(row.values()), 'missing category')
        require(row['适用'] in ('日常', '轻松', '限场景', '仅分析'), 'invalid scope')
        require(
            row['位置'] in ('可独立', '常作开头', '句内', '句尾', '称呼', '原样输入'), 'invalid slot'
        )
        for w in forms:
            require(
                w and w == unicodedata.normalize('NFC', w) and not BLOCK.search(w),
                f'invalid form {w!r}',
            )
            require(row not in entries.setdefault(w, []), 'duplicate tag ' + w)
            entries[w].append(row)
    return entries
