"""Corroborate academic terms using public NCL thesis titles.

Only the title column is cached. Neither the original records nor
examples of editor text are part of the index or the training output.
"""
from collections import Counter, defaultdict
import csv
import hashlib
import io
from pathlib import Path
import re
import urllib.request

from . import exact, subjects


def glossaries(args, chars):
    """A bit per source. Repeated translations within a glossary count once."""
    topics = {}
    sources = set()
    for manifest in ('naer.tsv', 'collocations.tsv'):
        previous = None
        for source, term in subjects.term_lists(args, manifest, '中文名稱', by_list=True):
            if source != previous:
                if source in sources:
                    raise ValueError('duplicate subject list')
                mask = 1 << len(sources)
                sources.add(source)
                previous = source
            word = term.translate(chars)
            if re.fullmatch('[一-鿿]{2,9}', word) and len(set(word)) > 1:
                topics[word] = topics.get(word, 0) | mask
    return topics


def extract(data):
    reader = csv.reader(io.StringIO(data.decode('utf-8-sig'), newline=''))
    fields = next(reader)
    if fields[0] == '論文名稱(中文)':
        fields[0] = '論文名稱'
    pos = fields.index('論文名稱')
    return '\n'.join(row[pos].replace('\r', ' ').replace('\n', ' ')
                     for row in reader if len(row) == len(fields)).encode('utf-8')


def titles(args, chars):
    with Path(__file__).with_suffix('.tsv').open(encoding='utf-8', newline='') as fp:
        for info in csv.DictReader(fp, delimiter='\t'):
            year = info['year']
            if not re.fullmatch('[0-9]{3}', year):
                raise ValueError('invalid NCL year')
            path = args.cache / f'ndltd-{year}.txt'
            fetch = not path.exists()
            if fetch:
                if not args.fetch:
                    raise SystemExit(f'缺少 {path}，加 --fetch 下载')
                url = f'https://ndltd.ncl.edu.tw/opendata/{year}ndltd.csv'
                with urllib.request.urlopen(url, timeout=120) as response:
                    data = response.read(64 << 20)
                if hashlib.sha256(data).hexdigest() != info['csv_sha256']:
                    raise ValueError(f'NCL {year} CSV differs from the training snapshot')
                data = extract(data)
            else:
                data = path.read_bytes()
            if hashlib.sha256(data).hexdigest() != info['titles_sha256']:
                raise ValueError(f'invalid NCL title cache for year {year}')
            if fetch:
                path.write_bytes(data)
            for line in data.decode('utf-8').splitlines():
                yield line.translate(chars)


# Track whether both left and right boundaries varied across titles.
# Two 16-bit contexts per key keep the temporary counts small.
EDGE, VARIED = 0x7ffe, 0xffff


def occurrences(lines, base, topics, readings=()):
    counts = {}
    for title in lines:
        seen = {}
        for span in re.findall('[一-鿿]{2,}', title):
            size = len(span)
            if size > 128:
                continue
            ends = [[] for _ in range(size + 1)]

            def remember(i, j):
                left = ord(span[i-1]) - 0x4e00 if i else EDGE
                right = ord(span[j]) - 0x4e00 if j < size else EDGE
                seen[span[i:j]] = (left, right)

            for i in range(size - 2, -1, -1):
                for j in range(i + 2, min(i + 8, size) + 1):
                    word = span[i:j]
                    if word in base:
                        ends[i].append(j)
                    if word in base or word in topics or word in readings:
                        remember(i, j)
            for i, cuts in enumerate(ends):
                for cut in cuts:
                    for j in ends[cut]:
                        if j - i > 8:
                            break
                        remember(i, j)
        for word, (left, right) in seen.items():
            previous = counts.get(word, 0)
            if previous:
                if left != (previous >> 16) & 65535:
                    left = VARIED
                if right != previous & 65535:
                    right = VARIED
            counts[word] = (((previous >> 32) + 1) << 32) | (left << 16) | right
    return counts


# Exclude common connective phrases and boilerplate from newly segmented
# terms. A complete glossary headword goes through a separate filter.
FRAME = re.compile(
    '^(?:通过|基于|运用|采用|利用|结合|对于|有无|如何|不同|改良|针对|开发|探讨|影响|改善|建构|建立|台湾|台北|高雄|'
    '我国|国小|国中|国民|学生|国立|与|和|之|以|及|于|等|使|为|对|型|经由|透过|应用于)|'
    '(?:之间|相关|应用|应用于|关系|影响|探讨|研究|分析|台湾|台北|高雄|学生|效应|个案|初探|实证|比较|之|为|与|算|并|等|之于)$|'
    '[之的于与及和]|(?:台湾|台北|国小|国中|国民|运用|探讨|研究|中之|之中|高雄|实证|国立|地方政府|学年度|新北市)'
)


def related(word, counts, base, topics):
    """Require two known words in the same discipline and at least 8x
    their expected independent title co-occurrence (680k title sample).
    """
    count = counts[word] >> 32
    if count < 2 or counts[word] & 0xffffffff != 0xffffffff or FRAME.search(word):
        return False
    for i in range(2, len(word) - 1):
        left, right = word[:i], word[i:]
        if left == right or left not in base or right not in base:
            continue
        if topics.get(left, 0) & topics.get(right, 0):
            if 680000 * count >= 8 * (counts[left] >> 32) * (counts[right] >> 32):
                return True
    return False


def attested(word, base, lexicon, excluded, *, confirmed=False):
    if (word in base or word in excluded or word in lexicon or not exact.HAN.fullmatch(word)
            or exact.EDGE.search(word) or exact.refused(word) or exact.NOISE.search(word)
            or len(set(word)) < 2 or not all(ch in lexicon for ch in word)):
        return False
    # 过 can start a scientific noun as well as end a chat fragment.
    # Permit only complete, independently attested headwords. The same
    # fragment check still applies to the remainder of the word.
    if confirmed and len(word) >= 3 and word.startswith('过'):
        word = word[1:]
    return not exact.FRAGMENT.search(word)


def dictionary_readings(args, base, lexicon, excluded):
    general = ('jichu', 'duoyin')
    dictionaries = [(name, exact.lex.fetch(args, f'wanxiang-{name}.dict.yaml')) for name in general]
    readings = {}
    for source, path in dictionaries + list(subjects.special_dictionaries(args)):
        for word, py, mass in exact.lex.rime_rows(path):
            if (attested(word, base, lexicon, excluded, confirmed=True)
                    and exact.lex.good(word, py)):
                if word not in readings or mass > readings[word][0]:
                    readings[word] = mass, py, source not in general
    return readings


def title_match(word, context, base, specialist):
    # Do not add arbitrary recurring title fragments as dictionary words.
    if len(word) < 3 or not context or FRAME.search(word) or subjects.NAMES.search(word):
        return False
    if specialist:
        return True
    if context >> 32 < 2 or context & 0xffffffff != 0xffffffff:
        return False
    return (word[-1] in exact.SUFFIX or
            any(word[:i] in base and word[i:] in base for i in range(2, len(word)-1)))


def preferred_spellings(rows, additions, translations):
    """Cross-check one component of a title against parallel terminology.

    Both forms must already have the same complete dictionary reading.
    Count rows, not occurrences within a row, and never replace a word
    already present in the dictionary.
    """
    # Look only at new, unconfirmed two-word combinations. One half
    # must remain a known word (48 units is ~63 occurrences).
    pending = defaultdict(list)
    for word, reading in additions:
        syllables = reading.split()
        for i in range(2, len(word) - 1):
            a = word[:i], ' '.join(syllables[:i])
            b = word[i:], ' '.join(syllables[i:])
            for (old, py), other, start in ((a, b, 0), (b, a, i)):
                mass, tag = rows.get(other, (0, 0))
                if mass >= 48 and tag & exact.KNOWN and (old, py) in rows:
                    pending[old].append((py, word, reading, start))

    # The two fields may include explanations and multiple translations.
    # An explicit parallel spelling must be seen in at least two records.
    evidence = Counter()
    for source, target in translations:
        if not target or source == target:
            continue
        seen = set()
        for n in range(2, min(4, len(source), len(target)) + 1):
            for i in range(len(source) - n + 1):
                old = source[i:i + n]
                if old not in pending or old in target:
                    continue
                for j in range(len(target) - n + 1):
                    new = target[j:j + n]
                    if new not in source and sum(a != b for a, b in zip(old, new)) == 1:
                        seen.add((old, new))
        evidence.update(seen)

    variants = defaultdict(set)
    for (old, new), count in evidence.items():
        if count < 2:
            continue
        for py, word, reading, start in pending[old]:
            mass, tag = rows.get((new, py), (0, 0))
            # Require a known, frequent spelling with at least sixteen
            # times the frequency of this form (8 units per doubling).
            if tag & exact.KNOWN and mass >= max(64, rows[old, py][0] + 32):
                form = word[:start] + new + word[start + len(old):]
                variants[word, reading].add(form)
    for (_, reading), forms in variants.items():
        if len(forms) == 1:
            yield next(iter(forms)), reading


def supplement(args, lines, base, topics, rows, chars):
    from pypinyin import lazy_pinyin

    excluded = {word for line in Path(__file__).with_name('added.txt').read_text(encoding='utf-8').splitlines()
                if line.startswith('-') for word in line[1:].split()}
    with (exact.ROOT / 'data/lexicon.tsv').open(encoding='utf-8') as fp:
        lexicon = {line.partition('\t')[0] for line in fp}
    readings = dictionary_readings(args, base, lexicon, excluded)
    counts = occurrences(lines, base, topics, readings)
    added = set()
    unconfirmed = []
    for word in counts:
        if not 3 <= len(word) <= 8 or word in base:
            continue
        if word in topics:
            if word[0] in '和与型之及以对' or word[-1] in '之为与':
                continue
        elif not related(word, counts, base, topics):
            continue
        if not attested(word, base, lexicon, excluded):
            continue
        reading = ' '.join(exact.canonical(word, lazy_pinyin(word, v_to_u=False)))
        if exact.lex.good(word, reading):
            # The lowest mass, regardless of how often a subject is
            # researched. Title frequency is not typing frequency.
            flags = exact.TOPIC | exact.NOMINAL | (exact.SUPPORTED if word in topics else 0)
            added.add(word)
            if word not in topics and word not in readings and len(word) >= 4:
                unconfirmed.append((word, reading))
            yield (word, reading), (8, flags)

    # Supplement, never re-pronounce or upweight, existing headwords.
    # On short codes require both dictionary and glossary agreement.
    for word, (_, py, specialist) in readings.items():
        if word in added or (word not in topics and
                             not title_match(word, counts.get(word, 0), base, specialist)):
            continue
        reading = ' '.join(exact.canonical(word, py.split()))
        if exact.lex.good(word, reading):
            yield (word, reading), (6 if len(word) == 2 else 8,
                                    exact.TOPIC | exact.NOMINAL | exact.SUPPORTED)

    for word, mask in topics.items():
        if (len(word) < 3 or mask.bit_count() < 6 or word in added or word in readings
                or not attested(word, base, lexicon, excluded, confirmed=True)):
            continue
        reading = ' '.join(exact.canonical(word, lazy_pinyin(word, v_to_u=False)))
        if exact.lex.good(word, reading):
            yield (word, reading), (8, exact.TOPIC | exact.NOMINAL)

    # Retain the attested writing. Add a lightly preferred variant only
    # for otherwise unconfirmed titles, never for a dictionary headword.
    translations = (((row['中文名稱'] or '').translate(chars), row['中國大陸譯名'] or '')
                    for _, row in subjects.term_rows(args, 'naer.tsv'))
    for word, reading in preferred_spellings(rows, unconfirmed, translations):
        if (word not in added and word not in readings and word not in topics
                and attested(word, base, lexicon, excluded) and exact.lex.good(word, reading)):
            added.add(word)
            yield (word, reading), (12, exact.TOPIC | exact.NOMINAL)
