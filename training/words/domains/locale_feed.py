"""Optional second catalog for PreludeInterests1. Never modifies the base language packs."""
from collections import defaultdict
from pathlib import Path
import re
import sys

from domain import digest, number, require, table as rows, MAX_VERSION
from stage_android import HEADER, BUNDLES, MAX_PACK, line, content

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT.parent / 'locale_domains'))
from library import Library, effective_zh_weight, spell, table
from adapter import identity

LOCALES = HEADER + '\tlocale\tzhTitle'
MAX_LOCALES = 512 * 1024
LANGS = ('zh', 'en', 'ja', 'ko', 'es', 'fr', 'de', 'pt', 'ru')


def language(key, scope):
    code = scope.split('-')[0]
    require(code in LANGS and key.startswith(code + '-') and
            re.fullmatch(r'(?:zh(?:-Hans)?|en|ja|ko|es|fr|de|pt|ru)(?:-[A-Z]{2}|-419)?', scope),
            'language binding: ' + key)
    return code


def weights(lib):
    # Exported by locale_domains/collision.py. A typo in a reading must not silently
    # apply a collision cap to a different homograph.
    valid = {(r['term'], r['reading']) for r in lib.by_lang['zh'] if r['type'] == 'word'}
    result = {}
    for pack, word, reading, weight in rows(ROOT, 'locale_weights', 'pack term reading weight'):
        k = word if pack == '*' else (pack, word)
        require(k not in result and (word, reading) in valid and
                (pack == '*' or lib.terms[k]['reading'] == reading), 'invalid weight ' + word)
        result[k] = number(weight, 100)
    return result


def inventory(code, terms, ja_pairs, ja_readings):
    """Keep native case and accents. A pair only pulls in its own component words."""
    words, links = {}, {}
    for r in terms:
        if r['type'] == 'word':
            w, k = r['term'], r['reading']
            words[identity(code, w, k)] = (w, k, int(r['tier']), r['note'] or '-')
    pairs = [(a, b, 2) for a, b in ja_pairs] if code == 'ja' else [
        (*r['term'].split(' '), int(r['tier'])) for r in terms if r['type'] == 'pair']
    for a, b, tier in pairs:
        for w in (a, b):
            k = ja_readings.get(w) if code == 'ja' else w.lower()
            if k:  # Japanese constituent may already be in the base dictionary.
                words.setdefault(identity(code, w, k), (w, k, 1, '-'))
        links[a, b] = max(links.get((a, b), 0), tier)
    return list(words.values()), links


def foreign(key, locale, version, words, links):
    header = line('PreludeInterest2', key, locale, version, len(words), len(links))
    body = [header] + [line(*row) for row in words]
    body.extend(line(a, b, tier) for (a, b), tier in links.items())
    result = ('\n'.join(body) + '\n').encode()
    require(len(result) <= MAX_PACK, key + ' too large')
    return result


def revisions(src=ROOT):
    versions = {}
    for key, raw in rows(src, 'locale_versions', 'pack version'):
        require(key not in versions, 'duplicate locale version: ' + key)
        versions[key] = number(raw, MAX_VERSION)
    return versions


def compile_locales(lib=None, versions=None):
    lib = lib or Library()
    if versions is None:
        versions = revisions()
    require(versions.keys() <= lib.catalog.keys(), 'unknown version override')
    caps = weights(lib)
    ja_readings, links = {}, defaultdict(list)
    for r in lib.by_lang['ja']:
        if r['type'] == 'word':
            ja_readings.setdefault(r['term'], r['reading'])
    for pair in table('ja_pairs', lib.folder):
        links[pair['id']].append((pair['left'], pair['right']))
    # Preserve the original Chinese body, including its verified PreludeWords1 data.
    from types import SimpleNamespace
    zh = SimpleNamespace(entries={}, catalog={}, notes={})
    index, files = [LOCALES], {}
    total = 0
    for key, item in lib.catalog.items():
        scope = item['locale']
        code = language(key, scope)
        terms = lib.by_pack[key]
        version = number(str(versions.get(key, 1)), MAX_VERSION)
        if code == 'zh':
            words = [(r['term'], r['reading'], effective_zh_weight(r, caps))
                     for r in terms if r['type'] == 'word']
            zh.entries[key] = words
            zh.catalog[key] = dict(version=version)
            zh.notes.update({(key, r['term']): r['note'] for r in terms if r['note'] and
                             (key, r['term']) in lib.examples})
            data = content(zh, key)
        else:
            words, pairs = inventory(code, terms, links[key], ja_readings)
            data = foreign(key, scope, version, words, pairs)
        # Non-phonetic forms are deliberately separate from word IDs. Do not
        # promote them into a different keyboard, or learn them as corrections.
        shortcuts = [line(r['type'], r['term'], r['note'] or '-') for r in terms
                     if r['type'] in ('form', 'phrase')]
        if shortcuts:
            block = [line('PreludeShortcuts1', len(shortcuts)), *shortcuts]
            data += ('\n'.join(block) + '\n').encode('utf-8')
        require(len(data) <= MAX_PACK, 'oversize file ' + key)
        sha = digest(data)
        files[sha + '.pdi'] = data
        total += len(words)
        examples = '|'.join(w[0] + ':' + w[1] for w in words[:3])
        tags = ' '.join(dict.fromkeys([item['category'], *(r['scene'] for r in terms)]))
        index.append(line(key, item['category'], item['title'], item['usage'], tags, version,
                          len(words), len(data), sha, examples, scope, item['zh']))
    index.append(BUNDLES)
    for key, group in lib.groups.items():
        index.append(line(key, group['title'], ' '.join(group['members'])))
    raw = ('\n'.join(index) + '\n').encode()
    require(len(raw) <= MAX_LOCALES and len(files) == len(lib.catalog) <= 768
            and total <= 70000 and sum(map(len, files.values())) <= 6*1024*1024, 'locale catalog limits')
    return raw, files


def without_shortcuts(data):
    if b'\nPreludeShortcuts1\t' not in data:
        return data
    body, _, tail = data.partition(b'\nPreludeShortcuts1\t')
    require(tail.endswith(b'\n'), 'truncated shortcuts')
    n, *rows = tail[:-1].decode('utf-8').split('\n')
    require(number(n, 256) == len(rows), 'shortcut count')
    seen = set()
    for row in rows:
        kind, text, note = row.split('\t')
        require(kind in ('phrase', 'form') and 0 < len(text) <= 80 and text == text.strip()
                and text not in seen and 0 < len(note) <= 512 and text.isprintable() and note.isprintable()
                and (kind != 'phrase' or ' ' in text), 'invalid shortcut')
        seen.add(text)
    return body + b'\n'


def validate(key, meta, raw):
    code = language(key, meta['locale'])
    require(code != 'zh' and raw.endswith(b'\n') and not any(c in raw for c in (b'\r', b'\0')), 'foreign content')
    lines = raw.decode('utf8').split('\n')[:-1]
    header = lines[0].split('\t')
    require(header[:5] == ['PreludeInterest2', key, meta['locale'], str(meta['version']), str(meta['count'])]
            and len(header) == 6, 'foreign header')
    count = meta['count']
    pairs = len(lines)-count-1
    require(0 <= pairs <= 1024 and str(pairs) == header[5], 'foreign transitions')
    examples, words, links = [], set(), set()
    for row in lines[1:count+1]:
        w, r, tier, note = row.split('\t')
        spell(code, w, r)
        ident = identity(code, w, r)
        require(ident not in words and 0 < len(note) <= 512 and number(tier, 3), 'invalid foreign word')
        words.add(ident)
        if len(examples) < 3:
            examples.append(w + ':' + r)
    require('|'.join(examples) == meta['examples'], 'foreign examples')
    for row in lines[count+1:]:
        a, b, tier = row.split('\t')
        require((a, b) not in links and number(tier, 3), 'invalid transition')
        for part in (a, b):
            require(0 < len(part) <= 32 and all(c.isalpha() or c in "'-’ー・々" or c.isdigit()
                    for c in part), 'invalid pair token ' + part)
            if code == 'ja':
                require(re.fullmatch(r'[ぁ-ゖァ-ヶー一-龯々A-Z0-9・]+', part), 'Japanese pair')
            else:
                require(identity(code, part, part.lower()) in words, 'missing pair token')
        links.add((a, b))
