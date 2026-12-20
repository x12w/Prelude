#!/usr/bin/env python3
"""Calibrate Chinese dictionary priors and build the offline handwriting labels.

Only the pinned *training* streams are read. Each line contributes at most
one vote for a dictionary word, and separately one for each character. The
cache contains aggregate counts for existing entries only, never input lines.
"""
import argparse
from collections import Counter
import hashlib
import json
import math
from pathlib import Path
import struct
import unicodedata
import zlib

ROOT = Path(__file__).resolve().parents[1]
LEXICON = ROOT / 'data/lexicon.tsv'
PINYIN = '5f294c01e6c6c0a1c8e329c79335a3f8e0b27d06bf1de7a99244b765892d1e5b'
LEX_SHA = 'bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c'


def read_checked(path, expected):
    raw = path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != expected:
        raise ValueError(f'Unexpected input {path}')
    return raw


def counts(path, words, cache):
    expected = dict(reversed(row.split()) for row in
                    (ROOT / 'docs/daily-prediction/streams.sha256').read_text().splitlines())
    signature = expected['zh/' + path.name]
    dest = cache / (path.name + '.json') if cache else None
    if dest and dest.exists():
        tag, terms, chars = json.loads(dest.read_text(encoding='utf-8'))
        if tag == [LEX_SHA, signature]:
            return Counter(terms), Counter(chars)
    terms, chars = Counter(), Counter()
    digest = hashlib.sha256()
    with path.open('rb') as src:
        for row in src:
            digest.update(row)
            text = row.decode('utf-8')
            for term in set(text.split()):
                if term in words:
                    terms[term] += 1
            for ch in set(text):
                if ch in words:
                    chars[ch] += 1
    if digest.hexdigest() != signature:
        raise ValueError(f'Unexpected training stream {path}')
    if dest:
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(json.dumps([[LEX_SHA, signature], terms, chars],
                                   ensure_ascii=False, sort_keys=True), encoding='utf-8')
    return terms, chars


def zone(ch):
    """The two GB2312 levels give a weak prior independent of tokenization."""
    raw = ch.encode('gb2312', 'ignore')
    if len(raw) != 2:
        return 0
    return 1 if raw[0] <= 0xd7 else 2


def common(ch, chat, general):
    a, b = chat[ch], general[ch]
    # Keep everyday interjections and characters normally used inside words.
    return zone(ch) == 1 or a >= 6000 or (a >= 1000 and b >= 14) or (a >= 200 and b >= 100)


def adjustment(word, prior, chat, chars, general, written):
    """Smoothed log-ratio against the existing independent word frequency."""
    hits, mentions = chat[word], general[word]
    if len(word) == 1:
        # The conversational stream is much larger. Cap the influence of a
        # single general-domain mention and of occurrences inside compounds.
        spoken = hits + min(.085 * chars[word], max(200, .8 * hits + 400))
        observed = .77 * spoken + min(30 * mentions + 2 * written[word], max(120, .95 * prior))
        gain = .55 * math.log((observed + 48) / (prior + 48))
        if common(word, chars, written):
            return min(1.36, max(-.62, gain))
        # Frequent conversational interjections often live outside the
        # first GB level (e.g. 呃, 囧). Require independent word evidence
        # and cap the lift to avoid over-promoting a name from one stream.
        if hits >= 1700 and hits >= 2 * prior:
            return min(.42, max(-.62, gain))
        # Some corrupted or variant forms have large dictionary counts, but
        # little or no independent support. Keep them available on exact input.
        support = chars[word] + 30 * written[word]
        penalty = min(3.2, 1.9 + .33 * math.log1p(400 / (support + 1)))
        if not zone(word):
            penalty += .8
        return max(-6., min(.2, gain) - penalty + min(.32, .20 * math.log1p(support / 1000)))
    if len(word) > 4:
        return 0
    if hits < 4 and not mentions:
        if any(not common(ch, chars, written) and chars[ch] < 40 and written[ch] < 4 for ch in word):
            return -1.5 if prior >= 10 else -.8
        # Absence from one segmenter's vocabulary alone is weak evidence.
        return -.35 if prior >= 70 and len(word) == 2 else 0
    observed = .85 * hits + min(45 * mentions, max(250, prior * 2))
    gain = .5 * math.log((observed + 56) / (prior + 56))
    return (1., .82, .67)[len(word) - 2] * min(1.8, max(-.28, gain))


def plain(s):
    normalized = s.replace('ü', 'v').translate(str.maketrans('ǖǘǚǜ', 'vvvv'))
    return ''.join(c for c in unicodedata.normalize('NFD', normalized)
                   if unicodedata.category(c) != 'Mn')


# Repeated parts that the on-device CNN can recognize individually.
# Simplified 鱼/龙 are accepted as handwriting shortcuts to 鱻/龘.
REPEATS = {
    '垚': '3土', '犇': '3牛', '焱': '3火', '燚': '4火',
    '鱻': '3鱼', '龘': '3龙', '羴': '3羊', '骉': '3马',
    '畾': '3田', '皛': '3白', '劦': '3力', '叒': '3又', '叕': '4又',
    '掱': '3手', '猋': '3犬', '靐': '3雷', '麤': '3鹿', '舙': '3舌',
}


def labels(path, primary, readings, chars, written):
    tones = json.loads(read_checked(path, PINYIN))
    alphabet = set((ROOT / 'android/models/hwcnn_chars.txt').read_text(encoding='utf-8').strip())
    if any(key[1] not in alphabet for key in REPEATS.values()):
        raise ValueError('Unavailable repeat component')
    for ch in sorted(alphabet | REPEATS.keys()):
        # Labels can also help with infrequent first-level characters. Keep
        # this threshold separate from the much more conservative score prior.
        if ch not in REPEATS and common(ch, chars, written) and (chars[ch] >= 180 or written[ch] >= 8):
            continue
        values = tones[str(ord(ch))].split(',')
        # Prioritize the dictionary's main reading, then give a second
        # attested pronunciation if present. Do not list historic variants.
        main = primary.get(ch, '')
        options = sorted(values, key=lambda x: plain(x) != main)
        first = options[0]
        second = next((x for x in options[1:] if plain(x) != plain(first)
                       and plain(x) in readings.get(ch, ())), '')
        parts = '\t' + REPEATS[ch] if ch in REPEATS else ''
        yield ch + '\t' + first + ('/' + second if second else '') + parts + '\n'


def build(raw, corpora, pinyin, dest):
    rows = [s.split('\t') for s in raw.decode('utf-8').splitlines()]
    top, primary, readings = {}, {}, {}
    for w, py, f in rows:
        if int(f) > top.get(w, 0):
            top[w], primary[w] = int(f), py
        if len(w) == 1:
            readings.setdefault(w, set()).add(py)
    chat, chars, general, written = corpora
    alternatives = Counter(py for w, py, _ in rows if len(w) == 1)
    weights = bytearray()
    for word, py, f in rows:
        q = round(16 * adjustment(word, top[word], chat, chars, general, written))
        # An unusual alternative reading cannot borrow the full popularity
        # of the primary one. Never change the entry order or reading IDs.
        if int(f) * 10 < top[word]:
            q = min(0, q)
        # No common homophone to prefer. Do not trade away the only
        # whole-syllable character for a sequence of fragments (rua -> 挼).
        if len(word) == 1 and alternatives[py] == 1:
            q = max(q, 0)
        weights.append(q & 255)
    dest.mkdir(exist_ok=True, parents=True)
    header = struct.pack('>4sIII', b'PFQ1', len(weights), zlib.crc32(raw), zlib.crc32(weights))
    (dest / 'frequency-zh.bin').write_bytes(header + weights)
    hints = list(labels(pinyin, primary, readings, chars, written))
    (dest / 'hand-readings.tsv').write_bytes(''.join(hints).encode('utf-8'))
    print(f'{len(weights)} entries, {len(weights)-weights.count(0)} adjusted, {len(hints)} annotated')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('dest', type=Path)
    parser.add_argument('--work', type=Path, default=ROOT / 'data/daily/out/zh')
    parser.add_argument('--cache', type=Path)
    parser.add_argument('--pinyin-dict', type=Path, help='pypinyin 0.55.0 pinyin_dict.json')
    args = parser.parse_args()
    if not args.pinyin_dict:
        import pypinyin
        args.pinyin_dict = Path(pypinyin.__file__).with_name('pinyin_dict.json')
    raw = read_checked(LEXICON, LEX_SHA)
    words = {line.partition('\t')[0] for line in raw.decode('utf-8').splitlines()}
    train = counts(args.work / 'train.lines', words, args.cache)
    general = counts(args.work / 'general.train.lines', words, args.cache)
    build(raw, train + general, args.pinyin_dict, args.dest)


if __name__ == '__main__':
    main()
