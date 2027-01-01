"""Keys are *input* alternatives. Never assign Mandarin readings to dialect-only samples."""

import re
import struct

import pypinyin
from pypinyin import lazy_pinyin

from common import HAN, HERE, ROOT, read, require

NINE = str.maketrans(
    'abcdefghijklmnopqrstuvwxyz', (ROOT / 'prediction/t9.txt').read_text('ascii').strip()
)
TYPES = ('组合', 'daily', 'casual')


def source_ids(path):
    items = []
    for line in path.read_text(encoding='utf-8').splitlines():
        word, syl, _ = line.split('\t')
        if re.fullmatch('[a-z ]+', syl):
            items.append((word, syl))
    return items


def checksum(text):
    n = 0
    for ch in text:
        n = (31 * n + ord(ch)) & 0xFFFFFFFF
    return n if n < 2**31 else n - 2**32


def decode(model, base):
    """Verify each row, including its reading, before reporting PSR1 coverage."""
    rows = {}
    with model.open('rb') as f:
        magic, n, count = struct.unpack('>4sII', f.read(12))
        require(magic == b'PSR1' and n == len(base) and 0 < count <= 8192, 'invalid PSR1 header')
        last = ''
        for _ in range(count):
            a, b, size, kind, *rest = struct.unpack('>ii9B', f.read(17))
            require(1 <= size <= 12 and 0 <= kind < len(TYPES), 'invalid PSR1 fields')
            ids = struct.unpack(f'>{size}I', f.read(size * 4))
            word = ''.join(base[i][0] for i in ids)
            syllables = ' '.join(base[i][1] for i in ids)
            require(
                (checksum(word), checksum(syllables)) == (a, b)
                and last < word
                and len(word) == len(syllables.split()),
                'invalid PSR1 row ' + word,
            )
            rows[word] = (TYPES[kind], syllables)
            last = word
        require(not f.read(1), 'trailing PSR1 bytes')
    return rows


def local_only(tags):
    return all(t['意图'] in ('粤语写法', '港台与闽南相关写法') for t in tags)


def syllables(forms):
    require(pypinyin.__version__ == '0.55.0', 'use pypinyin==0.55.0')
    fixes = {}
    for x in read(HERE / 'readings.tsv', '写法 原始标注 首选键序 备选键序 选择理由'):
        require(x['写法'] not in fixes and x['选择理由'], 'invalid reading note')
        fixes[x['写法']] = x
    for w, tags in forms.items():
        if not HAN.fullmatch(w) or local_only(tags):
            continue
        raw = ' '.join(lazy_pinyin(w))
        note = fixes.pop(w, None)
        if note:
            require(note['原始标注'] == raw, 'changed pinyin ' + w)
            choices = [note['首选键序']] + [r for r in note['备选键序'].split('|') if r]
            label = '改读' if choices[0] != raw else '已核对'
        else:
            choices, label = [raw], '自动'
        require(len(set(choices)) == len(choices), 'duplicate pronunciation ' + w)
        for syl in choices:
            require(
                len(w) == len(syl.split()) and re.fullmatch('[a-z]+(?: [a-z]+)*', syl),
                'unusable pinyin ' + w + ' ' + syl,
            )
        yield w, (choices, label, raw)
    require(not fixes, 'orphan readings ' + str(list(fixes)[:5]))


def codes(syllables):
    py = syllables.split()
    full = ''.join(py)
    initial = ''.join(s[0] for s in py)
    return dict(
        full=full,
        initial=initial,
        mixed=''.join(py[:-1]) + py[-1][0],
        first=py[0] + initial[1:],
        t9=full,
        t9_initial=initial,
    )


def normalized(syl):
    return ' '.join({'nv': 'nu', 'lv': 'lu'}.get(s, s) for s in syl.split())


def segmentable(word, syl, parts):
    reading = normalized(syl).split()
    ends = {0}
    for i in range(1, len(word) + 1):
        if any(
            j in ends and (word[j:i], ' '.join(reading[j:i])) in parts for j in range(max(i - 5, 0), i)
        ):
            ends.add(i)
    return len(word) in ends
