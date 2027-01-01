"""Compile desktop spelling, symbol, emoji and kaomoji indexes from shared release tables."""
from collections import defaultdict
import shutil
import string

LANGS = 'zh en ja ko es fr de pt ru'.split()
FACES = 'kaixin xihuan weiqu haixiu shengqi jingya daqi richang'.split()


def table(path):
    for row in path.read_text('utf-8').splitlines():
        if row and not row.startswith('# '):
            yield row.split('\t')


def symbols(path, columns):
    rows = list(table(path))
    if not rows or len({row[0] for row in rows}) != len(rows):
        raise ValueError(f'{path}: missing or duplicate symbol')
    if any(len(row) < columns or not all(row) for row in rows):
        raise ValueError(f'{path}: incomplete row')
    return rows


def build(root, data, tmp):
    emoji = root / 'android/emoji'
    entries = defaultdict(dict)

    def record(kind, key, value):
        if not key or not value or any(c in key + value for c in '\t\r\n\0'):
            raise ValueError('bad desktop input entry')
        entries[kind, key][value] = None

    for symbol, *names in symbols(emoji / 'symbols-pinyin.tsv', 2):
        for spelling in names:
            key = spelling.replace(' ', '')
            record('symbol', key, spelling + '|' + symbol)
        record('menu', 'fh', symbol)
    # Keep literal ASCII punctuation available in the expression panel
    # even when its ordinary name inserts a localized Chinese mark.
    for char in string.punctuation:
        record('menu', 'fh', char)
        record('menu', char, char)
    for symbol, *names in symbols(emoji / 'symbols-local.tsv', 1 + len(LANGS)):
        if len(names) != len(LANGS):
            raise ValueError('missing local symbol readings')
        for lang, words in zip(LANGS, names):
            for word in words.split():
                record('sym-' + lang, word, symbol)

    cats = symbols(emoji / 'kaomoji.tsv', 9)
    if [row[0] for row in cats] != FACES:
        raise ValueError('invalid face categories')
    for category, *values in cats:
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
