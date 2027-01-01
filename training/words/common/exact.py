#!/usr/bin/env python3
"""Build the bounded full-spelling supplement (PXT1).

Use the source snapshots pinned by build_lexicon.py and subjects.py, and the
shipped word tables. Do not read evaluation cases, peer or user dictionaries.
"""
import argparse
from collections import Counter
import hashlib
import math
from pathlib import Path
import re
import struct
import sys
import zlib

if __package__:
    from .build import EXCLUDE, FRAGMENT, SKIP, frequency_delta, table
else:
    from build import EXCLUDE, FRAGMENT, SKIP, frequency_delta, table

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))
from training import build_lexicon as lex
from training.words.common import subjects
from platforms.words import canonical

DIGITS = str.maketrans(
    'abcdefghijklmnopqrstuvwxyz', (ROOT / 'prediction/t9.txt').read_text('ascii').strip()
)
BUCKETS = 65536
KNOWN, SUPPORTED, NOMINAL, TOPIC = 16, 32, 64, 128
DOMAINS = 'IT medical caijing car food law animal chengyu diming'.split()
HAN = re.compile('[一-鿿]{2,8}')
# Don't promote chat fragments or personal/abusive phrases simply because
# a single source records them. Ordinary typing remains available.
NOISE = re.compile('我[的家们]|你[的家们]|他们|她们|大家都|是不是|有一个|^[啊哦嗯]|^哈哈|[啊吧吗呢哦呀啦嘛了的]$|'
                   '傻比|蠢货|混蛋|废物|白痴|去死|妈逼|狗日|操他|滚开|弱智|智障|死妈|约炮|性爱|猥亵|肉体|小三')
ENTITY = ('nr', 'nz', 'ns', 'nt')
# Restrict uncorroborated terms to productive forms. In particular exclude
# dangling particles and combinations of pronouns and a verb.
EDGE = re.compile('^[我你他她这那它也都就要会很太想说去跟把被得让给请还在没哪俺咱谁按将才该且已需越从正最仍像由来每并却又曾其是更愿真总只几但您]'
                  '|^(可以|不要|没有|自己|是否|不敢|不能|准备|建议|继续|可能|能够|需要|一起|想要|比较|为了|欢迎|不会|应该|正在|无法|希望|看到|一些|如果|突然|感觉|其他|提供|非常|进行|很多|必须|因为)'
                  '|[了的呢啊吧呀嘛吗]|[我你他她它这那也将谁说有很多少得去来给与及和在从才能过想让们又都太要上下里前后会做看个时着么]$')
NEUTRAL = str.maketrans('', '', '巴鸡尿')
PLACES = re.compile('(自治县|自治州|自治区|县|市|区|旗)$')
# Productive noun endings. No free combination of stems and endings.
SUFFIX = frozenset('器体机计片罩栓剂醇锭酸酯烯酶胶酮钠盐素药症炎瘤癌病痛科率量度比制律解质法效值表管线组层带岩矿型态系群网图号板仪泵阀轮轴杆阱孔架化物种学式集差能模场论码束波纸膜环')


def bucket(code):
    h = 0
    for digit in code.translate(DIGITS):
        h = h * 31 + ord(digit)
    return (h * 0x9e3779b9 & 0xffffffff) >> 16


def pack(rows, *, quantized=False):
    """Each (character, reading) fits a u16. T9 and letters share a
    bucket, never an equality test: both readers verify every syllable.
    """
    pairs = sorted({(ch, sy) for (word, py) in rows for ch, sy in zip(word, py.split(), strict=True)})
    syllables = sorted({py for _, py in pairs})
    if not 0 < len(pairs) <= 65535 or len(syllables) > 512:
        raise ValueError('PXT1 alphabet out of range')
    codes = {py: i for i, py in enumerate(syllables)}
    ids = {pair: i for i, pair in enumerate(pairs)}
    data = bytearray(struct.pack('>HH', len(syllables), len(pairs)))
    for s in syllables:
        data.extend(bytes([len(s)]) + s.encode('ascii'))
    for ch, sy in pairs:
        data.extend(struct.pack('>HH', ord(ch), codes[sy]))
    blocks = [[] for _ in range(BUCKETS)]
    for (word, py), (mass, flags) in rows.items():
        if not (HAN.fullmatch(word) and lex.good(word, py) and py == ' '.join(py.split()) and mass >= 1
                and not flags & 15 and 0 <= flags <= 255 and (not flags & TOPIC or flags & NOMINAL)):
            raise ValueError((word, py, mass))
        code = py.replace(' ', '')
        weight = mass if quantized else min(255, round(8 * math.log2(1 + mass)))
        body = struct.pack('>' + 'H' * len(word), *(ids[p] for p in zip(word, py.split(), strict=True)))
        # A topical tag can support a longer compound, but must not
        # move short homophones ahead merely to break a frequency tie.
        tie = flags if len(word) > 2 else flags & (KNOWN | SUPPORTED)
        blocks[bucket(code)].append((-weight, -tie, body, len(word) | flags))
    offsets, pool = [], bytearray()
    for block in blocks:
        offsets.append(len(pool))
        for neg, _, body, tag in sorted(block):
            pool.extend(bytes([tag, -neg]) + body)
        if len(pool) - offsets[-1] > 4096:
            raise ValueError('PXT1 bucket too large')
    offsets.append(len(pool))
    data.extend(struct.pack('>' + 'I' * len(offsets), *offsets))
    data.extend(pool)
    if len(data) + 12 > 12 << 20:
        raise ValueError('PXT1 vocabulary too large')
    return struct.pack('>4sII', b'PXT1', len(data), zlib.crc32(data)) + data


def refused(word, documented=False):
    # The active chat list excludes individual characters as a precaution.
    # In an attested noun, place, food or medical term the same
    # characters can be ordinary constituents (巴西、宫保鸡丁、尿酸).
    if EXCLUDE.search(word):
        return True
    if documented:
        word = word.translate(NEUTRAL)
    return bool(SKIP.search(word))


def sources(args):
    def get(name):
        return lex.fetch(args, name)

    formal = {}
    for line in get('jieba-dict.txt').read_text(encoding='utf-8').splitlines():
        w, n, tag = line.split()
        if HAN.fullmatch(w) and int(n) > 0:
            formal[w] = (int(n), tag)
    field, topics = Counter(), set()
    documented = {w for w, (freq, pos) in formal.items()
                  if ('巴' in w or '鸡' in w) and (pos == 'ns' or pos == 'n' and freq >= 25)}
    for category in DOMAINS:
        for line in get('THUOCL_' + category + '.txt').read_text(encoding='utf-8').splitlines():
            parts = line.split()
            if len(parts) == 2 and parts[-1].isdigit() and HAN.fullmatch(parts[0]):
                w = parts[0]
                field[w] = max(field[w], int(parts[-1]))
                if category not in ('diming', 'chengyu') and int(parts[-1]) >= 10:
                    topics.add(w)
                    if (category in ('food', 'animal') and '鸡' in w
                            or category == 'medical' and '尿' in w):
                        documented.add(w)
    return formal, field, topics, documented


def usage(path, floors):
    """Read original frequencies on the PFQ1 scale, preserving row IDs."""
    delta = frequency_delta(path, ROOT / 'prediction/frequency-zh.bin')
    existing = dict(floors)
    for (w, py, raw), d in zip(table(path), delta, strict=True):
        if len(w) > 1:
            n = max(int(raw), floors.get((w, py), 0))
            existing[w, py] = max(1, round(n * math.exp(d / 16)))
    return existing


def technical_terms(formal, topics, known):
    """Recognise specialist morphology, without inventing a word or its reading.

    Learn relative character and bigram rates in the subject dictionaries
    and in the active lexicon. Endings matter for longer terms, but an
    isolated suffix is weak evidence. A two-character word has to clear
    the higher bar since it competes with many common T9 readings.
    """
    nouns = topics | {w for w, (_, tag) in formal.items() if tag in ('n', 'nz', 'j', 'vn', 'an', 'b')}

    def contrast(units):
        def counts(source):
            return Counter(t for word in source for t in units(word))
        a, b = counts(nouns), counts(known)
        scale = b.total() / a.total()
        return {k: math.log2((a[k] + 2) * scale / (b[k] + 2)) for k in a.keys() | b.keys()}

    letters = contrast(iter)
    ends = contrast(lambda w: (w[-1],))
    pairs = contrast(lambda w: zip(w, w[1:]))

    def accept(w):
        n = len(w)
        mono = sum(letters.get(c, 0.) for c in w) / n
        bi = sum(pairs.get(k, 0.) for k in zip(w, w[1:])) / (n - 1)
        return mono + bi + .5 * ends.get(w[-1], 0.) >= (1.75 if n == 2 else 1.)

    return accept


def build(args):
    from pypinyin import __version__, lazy_pinyin
    if __version__ != '0.55.0':
        raise ValueError('Use pypinyin 0.55.0')
    floors = {(w, py): int(n) for w, py, n in table(ROOT / 'prediction/common.tsv')}
    existing = usage(ROOT / 'data/lexicon.tsv', floors)
    formal, field, topics, documented = sources(args)
    known = {w for w, _ in existing}
    technical = technical_terms(formal, topics, known)

    def kind(w):
        if w in topics:
            return TOPIC | NOMINAL
        if formal.get(w, (0, ''))[1] in ('n', 'nz', 'vn', 'an', 'j', 'b', 'i'):
            return NOMINAL
        return 0

    # A term is always sourced as a whole. Require independent evidence
    # for the components before taking a single-source compound.
    nouns = {w for w, (_, tag) in formal.items() if tag.startswith(('n', 'j', 'vn', 'i'))
             and not tag.startswith(('nr', 'ns', 'nt'))}
    nouns.update(field)
    endings = Counter(w[-1] for w in nouns if len(w) > 2)
    prefixes = Counter(w[0] for w in nouns if len(w) > 2)

    rare = {}
    for py, words in table(ROOT / 'prediction/rare.tsv'):
        for w in words.split():
            if len(w) >= 2 and w not in known:
                rare[w] = py if w not in rare else None

    extended = set()

    def structured(w):
        if EDGE.search(w) or len(set(w)) == 1:
            return False
        if len(w) == 2:
            return w in rare or w[-1] in SUFFIX
        if w[-1] in SUFFIX:
            return True
        if len(w) == 3:
            return (w[:-1] in nouns and endings[w[-1]] >= 120
                    or w[1:] in nouns and prefixes[w[0]] >= 300 and w[0] not in '向为打再爱做可多看吃买卖带开走不找写')
        return any(w[:k] in nouns and w[k:] in nouns for k in range(2, len(w) - 1))

    rows = {}
    for (w, py), n in existing.items():
        if not HAN.fullmatch(w) or not lex.good(w, py) or refused(w, w in documented):
            continue
        j = formal.get(w, (0, ''))[0]
        supported = j > 3 or field[w] >= 10
        if supported:
            nouns.add(w)
        # Use a small written-language contribution for the standalone
        # reading only. Frequent replies keep their original beam scores.
        if j > 3:
            n = round(n ** .75 * max(n / 4, min(j * 2, 16 * n)) ** .25)
        py = ' '.join(canonical(w, py.split()))
        rows[w, py] = (max(n, 1), kind(w) | KNOWN | (SUPPORTED if supported else 0))
    blocked = {w for line in Path(__file__).with_name('added.txt').read_text(encoding='utf-8').splitlines()
               if line.startswith('-') for w in line[1:].split()}

    def eligible(w, place=False):
        return (w not in known and w not in blocked and HAN.fullmatch(w)
                and not refused(w, place or w in documented)
                and not NOISE.search(w) and not FRAGMENT.search(w))

    # Keep only one attested reading per new word, never infer a second
    # pronunciation for an existing word. WX weights are log-compressed.
    extras = {}
    regions = set()
    for source in ('jichu', 'duoyin', 'diming'):
        for w, py, n in lex.rime_rows(lex.fetch(args, 'wanxiang-' + source + '.dict.yaml')):
            if n < 1:
                continue
            if source == 'diming' and (ending := PLACES.search(w)) and lex.good(w, py):
                # Colloquial short form, without the administrative suffix.
                stem = w[:ending.start()]
                if 2 <= len(stem) <= 5 and eligible(stem, place=True):
                    regions.add(stem)
                    extras.setdefault(stem, (0, ' '.join(py.split()[:len(stem)])))
                if len(w) <= 6:
                    regions.add(w)
            if not eligible(w, place=w in regions) or not lex.good(w, py):
                continue
            j, _ = formal.get(w, (0, ''))
            df = field[w]
            attested = j > 0 or df > 0
            if not attested and w not in regions:
                if source == 'diming' or n < 10:
                    continue
                if not structured(w):
                    if EDGE.search(w) or len(set(w)) == 1 or not technical(w):
                        continue
                    extended.add(w)
            if w not in extras or n > extras[w][0]:
                extras[w] = (n, py)
    reviewed = dict(table(Path(__file__).with_name('readings.tsv')))
    for w in sorted(field.keys() | formal.keys()):
        j, _ = formal.get(w, (0, ''))
        if (w in extras or not eligible(w)
                or not (j >= 4 or field[w] >= 10 or w in rare and (j or field[w])
                        or len(w) >= 4 and j and structured(w))):
            continue
        py = reviewed.get(w) or rare.get(w) or ' '.join(lazy_pinyin(w, v_to_u=False)).replace('ü', 'v')
        if lex.good(w, py):
            extras[w] = (0, py)
    for w, (wx, py) in extras.items():
        j, tag = formal.get(w, (0, ''))
        df = field[w]
        # jieba gives many uncounted entries a nominal count of 3.
        # Treat that as a spelling source only. Compress document counts
        # so a specialist homophone cannot eclipse an everyday reading.
        strength = max(2 + wx / 100, 2 + math.sqrt(j) * 1.8 if j > 3 else 0, 1.2 * math.log2(1 + df))
        evidence = sum((bool(wx), j > 0, df > 0))
        if evidence >= 2:
            strength *= 1.75
        if tag.startswith(ENTITY) and not df:
            strength *= .6
        if w in regions:
            strength = max(strength, 16)
        supported = evidence >= 2 or df >= 200 or j >= 20 or w in regions
        py = ' '.join(canonical(w, py.split()))
        flags = kind(w) | (SUPPORTED if supported else 0)
        if w in extended:
            # Morphology alone cannot certify a reading or a topic. Keep
            # these low-frequency nouns out of the conversational beam.
            flags |= NOMINAL
            strength = min(strength, 5)
        rows[w, py] = (min(76, max(1, round(strength))), flags)
    # Subject nouns that are absent from the dictionary participate only
    # in direct lookups. Never change the reading of an existing record.
    useful = {w for (w, py), (mass, flags) in rows.items() if flags & NOMINAL or mass >= 3}
    seen = {w for w, _ in rows}
    singles = {w for w, py, n in table(ROOT / 'data/lexicon.tsv') if len(w) == 1}
    subjects_set = topics | {w for w, (_, tag) in formal.items() if tag in ('n', 'nz', 'vn', 'an', 'j', 'b')}
    subjects_set.update(w for w in useful if w[-1] in SUFFIX)

    def safe(w):
        return (w not in seen and eligible(w) and not EDGE.search(w) and len(set(w)) > 1
                and '脑残' not in w and all(ch in singles for ch in w))

    budget = subjects.BUDGET
    for w, (score, py, confirmed) in subjects.rank(args, subjects_set, useful, SUFFIX, safe):
        py = py or reviewed.get(w) or rare.get(w) or ' '.join(lazy_pinyin(w, v_to_u=False)).replace('ü', 'v')
        if not lex.good(w, py):
            continue
        budget -= 2 + 2 * len(w)
        if budget < 0:
            break
        py = ' '.join(canonical(w, py.split()))
        strength = min(6 if len(w) == 2 else 16, max(3, round(1.5 * score)))
        rows[w, py] = (strength, NOMINAL | TOPIC | (SUPPORTED if confirmed else 0))
    # The public terminology lists can corroborate a homophone without
    # changing its established reading. Add missing forms only to PXT1.
    terms = subjects.terminology(args)
    seen = set()
    for key, (mass, flags) in rows.items():
        w = key[0]
        seen.add(w)
        # On short, ambiguous readings a subject list adds a topic cue
        # for compounds but is not evidence of higher usage frequency.
        if w in terms:
            rows[key] = (mass if len(w) == 2 else max(mass, 14), flags | TOPIC | NOMINAL | SUPPORTED)
    for w in sorted(terms):
        if not safe(w):
            continue
        py = reviewed.get(w) or rare.get(w) or ' '.join(lazy_pinyin(w, v_to_u=False)).replace('ü', 'v')
        if lex.good(w, py):
            rows[w, ' '.join(canonical(w, py.split()))] = (6 if len(w) == 2 else 8, TOPIC | NOMINAL)
    return rows


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--cache', type=Path, required=True)
    cli.add_argument('--fetch', action='store_true')
    cli.add_argument('--out', type=Path, required=True)
    args = cli.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    entries = build(args)
    data = pack(entries)
    args.out.write_bytes(data)
    print(len(entries), Counter(flags & (KNOWN | SUPPORTED) for _, flags in entries.values()), len(data), hashlib.sha256(data).hexdigest())


if __name__ == '__main__':
    main()
