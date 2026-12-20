"""Compile desktop spelling, symbol, emoji and kaomoji indexes from the Android release tables."""
from collections import defaultdict
import json
import re
import shutil

LANGS = 'zh en ja ko es fr de pt ru'.split()
FACES = 'kaixin xihuan weiqu haixiu shengqi jingya daqi richang'.split()
DIGITS = str.maketrans('abcdefghijklmnopqrstuvwxyz', '22233344455566677778889999')


def table(path):
    for row in path.read_text('utf-8').splitlines():
        if row and not row.startswith('# '):
            yield row.split('\t')


def calls(source, method):
    # These literal arrays are intentionally shared. Fail closed on a future
    # change to the Android format instead of packaging a partial table.
    found = re.findall(r'^\s*' + method + r'\((.*)\);$', source, re.M)
    if len(found) < 40:
        raise ValueError('expected Android symbol declarations')
    for args in found:
        yield json.loads('[' + args + ']')


def build(root, data, tmp):
    java = root / 'android/src/com/shurufa/ime'
    emoji = root / 'android/emoji'
    entries = defaultdict(dict)

    def record(kind, key, value):
        if not key or not value or any(c in key + value for c in '\t\r\n\0'):
            raise ValueError('bad desktop input entry')
        entries[kind, key][value] = None

    for symbol, *names in calls((java / 'SymbolCandidates.java').read_text('utf-8'), 'put'):
        for spelling in names:
            key = spelling.replace(' ', '')
            for name in [key, key.translate(DIGITS)]:
                record('symbol', name, spelling + '|' + symbol)
        record('menu', 'fh', symbol)
    for symbol, *names in calls((java / 'SymbolNames.java').read_text('utf-8'), 'add'):
        if len(names) != len(LANGS):
            raise ValueError('missing local symbol readings')
        for lang, words in zip(LANGS, names):
            for word in words.split():
                record('sym-' + lang, word, symbol)

    text = (java / 'Kaomoji.java').read_text('utf-8').split('CATS = {', 1)[1].split('};', 1)[0]
    cats = []
    for line in text.splitlines():
        if line.strip() == '{':
            cats.append([])
        elif line.strip().startswith('"'):
            cats[-1].extend(json.loads('[' + line.strip().rstrip(',') + ']'))
    if len(cats) != len(FACES) or min(map(len, cats)) < 8:
        raise ValueError('missing face category')
    for category, values in zip(FACES, cats):
        for value in values:
            record('menu', category, value)
            record('menu', 'ywz', value)

    for group, glyph, _, name, spelling in table(emoji / 'emoji-catalog.tsv'):
        record('menu', 'emoji' + group, glyph)
        if spelling:
            record('catalog', spelling, glyph)
    for word, values in table(emoji / 'emoji-en.tsv'):
        for glyph in values.split():
            record('en', word, glyph)

    # CLDR readings omit single characters, which are highly ambiguous.
    # Preserve their dictionary order, plus disambiguate common requests.
    for key, glyphs in [('zhu', '🐖 ㊗️ 🐷'), ('xiao', '😂 😄'),
                        ('ha', '😄 😂'), ('xin', '❤️'), ('bao', '🤗'), ('ku', '😭'),
                        ('zan', '👍'), ('gou', '🐶'), ('mao', '🐱')]:
        for glyph in glyphs.split():
            record('py', key, glyph)
    forms = dict(table(emoji / 'emoji.tsv'))
    for word, values in forms.items():
        for glyph in values.split():
            record('zh', word, glyph)
    for key, word in table(emoji / 'emoji-readings.tsv'):
        for glyph in forms[word].split():
            record('py', key, glyph)
    for word, spelling, _ in table(data / 'lexicon.tsv'):
        if word in forms and len(word) == 1:
            for glyph in forms[word].split()[:2]:
                record('py', spelling, glyph)
    for (kind, key), glyphs in list(entries.items()):
        if kind == 'catalog':
            for glyph in glyphs:
                record('py', key, glyph)
        elif kind == 'py' and key.isascii() and key.isalpha():
            for glyph in list(glyphs)[:4]:
                record('digits', key.translate(DIGITS), glyph)

    with (tmp / 'assist.tsv').open('w', encoding='utf-8', newline='\n') as out:
        out.write('PreludeAssist1\n')
        for (kind, key), glyphs in sorted(entries.items()):
            if kind == 'catalog':
                continue
            print(kind, key, *glyphs, sep='\t', file=out)
    shutil.copyfile(root / 'prediction/shapes.tsv', tmp / 'shapes.tsv')
    shutil.copyfile(root / 'prediction/hand-readings.tsv', tmp / 'hand-readings.tsv')
    if __package__:
        from .ink import build as build_ink
    else:
        from ink import build as build_ink
    build_ink(root / 'android/models', tmp / 'ink.bin')
