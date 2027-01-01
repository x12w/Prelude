#!/usr/bin/env python3
"""Build the read-only resources for the native IMEs. Python 3.9+, no network."""
import argparse
from collections import defaultdict, deque
import hashlib
import math
import os
from pathlib import Path
import shutil
import struct
import sys
import tempfile
import zlib
if __package__:
    from .prediction_files import INDEX, inventory
    from .words import canonical, pack, pack_dialogue, pack_initials
else:
    from prediction_files import INDEX, inventory
    from words import canonical, pack, pack_dialogue, pack_initials

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'prediction'
DESKTOP_SHA = 'ef00a8f97dc53ef1767a56d4afce1ec6abd249b0499efba9358e7691bec8afbb'
PHONE_SHA = 'deb8e5cc02039fddbdcbe2ca97bc36fd1ab305db16c77633c19840ef86f77c7a'
SPANS_SHA = '87a9524959825d60a2dc35ca5ae39cfbdd1e892d2f0cadb829579978a886defa'
RARE_SHA = '3e0de305ddbcbd517413b54cabcb519e9fe1cbeb997f0c19af9220423faccdb0'


def english(data, dest, pins):
    """Bundle v1 in the exact uncompressed PLE1 format consumed after a signed update."""
    sys.path.insert(0, str(ROOT / 'training/languages'))
    try:
        from english_pack import encode
    finally:
        sys.path.pop(0)
    models = ROOT / 'android/models'
    validate(models / 'en-slots.bin', pins['en-slots.bin'])
    validate(models / 'keys.onnx', pins['keys.onnx'])
    validate(BASE / 'daily-en.bin', pins['daily-en.bin'])
    validate(data / 'en_words.tsv', '82d314e7b1d23c6705e654e037a5b9a9f40944af388e482751c2c0fe63aa15e3')
    validate(data / 'en_bigram.tsv', '4676e00b3bda0deea71ccf976224393da381405f1eb474abb761b65f056d9329')
    raw = encode((data / 'en_words.tsv').read_bytes(), (data / 'en_bigram.tsv').read_bytes(),
                 (BASE / 'daily-en.bin').read_bytes(), (models / 'keys.onnx').read_bytes(),
                 (ROOT / 'THIRD_PARTY_NOTICES.md').read_bytes(), 1)
    dest.write_bytes(raw)


def rows(path, skip=0):
    with path.open(encoding='utf-8') as lines:
        for _ in range(skip):
            next(lines)
        for line in lines:
            yield line.rstrip('\n').split('\t')


def validate(path, sha):
    if hashlib.sha256(path.read_bytes()).hexdigest() != sha:
        raise ValueError(f'Unexpected version of {path}. Check the source snapshot before packaging.')


def chat_priors(path, lexicon):
    """Build optional PCS1 counts for the spelling, T9 and single-edit trie.
    Only the existing dictionary can provide text and pronunciations.
    """
    blob = path.read_bytes()
    if len(blob) < 12:
        raise ValueError('Truncated PCS1')
    magic, size, count = struct.unpack_from('>4sII', blob)
    if magic != b'PCS1' or size != len(lexicon) or not 1 <= count <= 65535:
        raise ValueError('PCS1 lexicon mismatch')
    pos = 12
    for _ in range(count):
        if pos + 3 > len(blob):
            raise ValueError('Truncated PCS1 row')
        overall, initial, n = struct.unpack_from('>BBB', blob, pos)
        pos += 3
        if not 1 <= n <= 5 or pos + 4*n > len(blob) or not overall or initial > overall:
            raise ValueError('Invalid PCS1 row')
        ids = struct.unpack_from('>' + 'I'*n, blob, pos)
        pos += 4*n
        if any(i >= size for i in ids):
            raise ValueError('Unknown PCS1 entry')
        word = ''.join(lexicon[i][0] for i in ids)
        key = tuple(' '.join(lexicon[i][1] for i in ids).split())
        if not 2 <= len(word) <= 5 or n not in (1, len(word)) or len(key) != len(word):
            raise ValueError('Invalid PCS1 term')
        # Same log-frequency bins and opening bonus as ChatSpellings.
        mass = math.exp(overall/16) + 4*math.expm1(initial/16)
        # This is a floor for rare paths. Keep high frequency complete
        # spellings ahead of colloquial repairs (e.g. wanshan -> 完善).
        yield word, key, min(math.exp(-10.5), mass * math.exp(1.5 - 18.6))
    if pos != len(blob):
        raise ValueError('Trailing PCS1 data')


def frequency_prior(lexicon):
    """One signed log-prior per pinned row. Bake it into PYP1/PYP2 once."""
    model = (BASE / 'frequency-zh.bin').read_bytes()
    if len(model) < 16:
        raise ValueError('Truncated PFQ1 prior')
    header, payload = model[:16], model[16:]
    magic, size, source_crc, check = struct.unpack('>4sIII', header)
    if (magic != b'PFQ1' or len(payload) != size or zlib.crc32(payload) != check
            or zlib.crc32(lexicon.read_bytes()) != source_crc):
        raise ValueError('PFQ1 does not match the base dictionary')
    deltas = memoryview(payload).cast('b')
    if not deltas or min(deltas) < -96 or max(deltas) > 32:
        raise ValueError('Invalid PFQ1 adjustment')
    return deltas


def build_dictionary(data, out, chat=True, frequency=True, common=True):
    # Compact breadth-first trie. Each node points to the first child and to
    # a slice of the word pool. The next node gives both exclusive upper bounds.
    entries = defaultdict(dict)
    chars = set()
    total = 0

    def add(word, py, count):
        key = tuple(py.split())
        if not (0 < len(key) == len(word) <= 16 and count > 0
                and all(x.isascii() and x.isalpha() and x.islower() for x in key)):
            raise ValueError(f'Invalid entry: {word!r}, {py!r}')
        entries[key][word] = entries[key].get(word, 0) + count
        chars.update(key)
        # Preserve legacy input, but also accept nv/lv and both nue/nve
        # and lue/lve. Do not count an alias towards the corpus total.
        if any(s in ('nu', 'lu', 'nve', 'lve') for s in key):
            regular = canonical(word, key)
            for alias in {regular, tuple({'nve': 'nue', 'lve': 'lue'}.get(s, s) for s in regular)}:
                if alias != key:
                    chars.update(alias)
                    entries[alias][word] = max(entries[alias].get(word, 0), entries[key][word])

    # Minimum counts for everyday words. The base rows stay pinned, and the
    # corpus total below is unchanged, so no other word is rescaled.
    floors = {(w, py): int(n) for w, py, n in rows(BASE / 'common.tsv')} if common else {}
    lexicon = []
    source = data / 'lexicon.tsv'
    deltas = frequency_prior(source) if frequency else None
    count = 0
    for count, (w, py, raw) in enumerate(rows(source), 1):
        weight = int(raw)
        raised = max(weight, floors.pop((w, py), 0))
        if deltas is not None:
            if count > len(deltas):
                raise ValueError('PFQ1 entry count mismatch')
            # Native search already scores individual characters with its
            # sentence model. Temper routine character adjustments to avoid
            # crowding out full words on ambiguous nine-key paths, while
            # retaining the full discount for clearly unsupported outliers.
            gain = deltas[count - 1] / 16
            if len(w) == 1 and gain > -1:
                gain *= .5
            weight = max(1, round(weight * math.exp(gain)))
            raised = max(weight, round(raised * math.exp(gain)))
        add(w, py, raised)
        total += weight
        if chat:
            lexicon.append((w, py))
    if deltas is not None and count != len(deltas):
        raise ValueError('PFQ1 entry count mismatch')
    for (w, py), weight in floors.items():
        add(w, py, weight)
    boosts = defaultdict(dict)
    if chat:
        for word, key, prior in chat_priors(BASE / 'chat-spellings.bin', lexicon):
            delta = max(1, round(total * prior)) - entries[key].get(word, 0)
            if delta > 0:
                boosts[key][word] = max(boosts[key].get(word, 0), delta)
        del lexicon

    # The two recommendation lists overlap. Bound their combined prior if
    # an established two-syllable homophone dominates the base dictionary
    # (e.g. 打字 vs 搭子). Use the original counts regardless of row order.
    overlay = defaultdict(int)
    for name in ['words.tsv', 'official.tsv']:
        for w, py, weight, *_ in rows(BASE / name, 1):
            prior = math.exp(-10.0 - 1.75 * (len(w) - 2))
            overlay[w, py] += max(1, round(total * prior * float(weight) / 30))
    for (w, py), value in overlay.items():
        known = entries.get(tuple(py.split()), {})
        if len(w) == 2:
            common = max(known.values(), default=0)
            current = known.get(w, 0)
            if common >= max(2, total * math.exp(-12.7)) and current * 3 < common:
                overlay[w, py] = min(value, common // 2 - current)
    for (w, py), value in overlay.items():
        add(w, py, value)
    for w, py, alternative, _, _ in rows(BASE / 'spellings.tsv', 1):
        normal = entries.get(tuple(py.split()), {}).get(w, 0)
        if normal:
            add(w, alternative, max(1, normal // 3))

    # Some entries only occur as prefixes of the longer dictionary words.
    children = defaultdict(set)
    for key in entries:
        for i, syl in enumerate(key):
            children[key[:i]].add(syl)
    syllables = sorted(chars)
    ids = {sy: i for i, sy in enumerate(syllables)}
    queue = deque([()])
    index, pool = bytearray(), bytearray()
    while queue:
        key = queue.popleft()
        child = len(index) // 10 + 1 + len(queue)
        index += struct.pack('<HII', ids[key[-1]] if key else 0, child, len(pool))
        queue.extend(key + (syl,) for syl in sorted(children.get(key, ())))
        # PYP2 stores a sorted union. An unchanged word is written once.
        # The high bits of its byte length select baseline or chat-only
        # records. This leaves long numeric and mixed input independent of
        # frequency adjustments intended for a short ambiguous spelling.
        base = entries.get(key, {})
        extra = boosts.get(key, {})
        records = [(-n, w, 64 if w in extra else 0) for w, n in base.items()]
        records.extend((-(base.get(w, 0) + n), w, 128) for w, n in extra.items())
        for negative, word, flag in sorted(records):
            encoded = word.encode()
            if len(encoded) > 63:
                raise ValueError('Oversize pinyin word')
            pool += struct.pack('<fB', math.log(-negative / total), flag | len(encoded)) + encoded
    size = len(index) // 10
    index += struct.pack('<HII', 0, size, len(pool))
    with (out / 'pinyin.bin').open('wb') as dest:
        header = ' '.join(syllables).encode('ascii')
        dest.write(struct.pack('<4sII', b'PYP2' if chat else b'PYP1', len(header), size))
        dest.write(header)
        dest.write(index)
        dest.write(pool)


def build_tables(data, out):
    # Sorted, replaceable data. Do not bake Wubi or any user state into the library.
    with (out / 'wubi.tsv').open('w', encoding='utf-8', newline='\n') as dest:
        for code, weight, word in sorted((c, -int(n), w) for w, c, n in rows(data / 'wubi.tsv')):
            dest.write(f'{code}\t{word}\t{-weight}\n')
    links = defaultdict(dict)
    for key, word, n in rows(BASE / 'context.tsv'):
        links[key][word] = int(n)
    for key, word, n in rows(data / 'bigram.tsv'):
        links[key].setdefault(word, min(24, int(n)))
    with (out / 'links.tsv').open('w', encoding='utf-8', newline='\n') as dest:
        for key, bucket in sorted(links.items()):
            for word, n in sorted(bucket.items(), key=lambda x: (-x[1], x[0]))[:24]:
                dest.write(f'{key}\t{word}\t{n}\n')


def build_supplement(out, phrases):
    # Exact lookups only. A bit at each syllable boundary preserves explicit
    # separators without generating every possible combination of apostrophes.
    t9 = str.maketrans('abcdefghijklmnopqrstuvwxyz', (BASE / 't9.txt').read_text('ascii').strip())
    items = []
    for reading, words in rows(BASE / 'rare.tsv'):
        parts = reading.split()
        if len(parts) > 1 and not phrases:
            continue
        key = ''.join(parts)
        mask = offset = 0
        for part in parts[:-1]:
            offset += len(part)
            mask |= 1 << offset
        for word in words.split():
            items.append((key, word, mask))
            if len(parts) == 1:
                items.append((key.translate(t9), word, 0))
    items.sort(key=lambda row: row[0])
    with (out / 'rare.tsv').open('w', encoding='utf-8', newline='\n') as dest:
        for key, word, mask in items:
            dest.write(f'{key}\t{word}\t{mask}\n')


def stage(data, dest, desktop=None, transformer=True, spelling=None, initials=True, chat=True, nine=False,
          frequency=True, utilities=False, common=True, phone=False):
    data, dest = data.resolve(), dest.resolve()
    if dest in (data, BASE, ROOT, ROOT / 'android/models'):
        raise ValueError('Choose a separate output directory, outside the source dictionaries')
    dest.mkdir(parents=True, exist_ok=True)
    pins = {name: sha for sha, name in (line.split() for line in
            (ROOT / 'android/models/prediction.sha256').read_text().splitlines())}
    for name in ['sentence.bin', 'context.tsv', 'words.tsv']:
        validate(BASE / name, pins[name])
    validate(data / 'lexicon.tsv', pins['lexicon.tsv'])
    if frequency:
        validate(BASE / 'frequency-zh.bin', pins['frequency-zh.bin'])
    if chat:
        validate(BASE / 'chat-spellings.bin', pins['chat-spellings.bin'])
        validate(BASE / 'dialogue-zh.bin', pins['dialogue-zh.bin'])
        validate(BASE / 'fields-zh.bin', pins['fields-zh.bin'])
        validate(BASE / 'dialogue-next.bin', pins['dialogue-next.bin'])
        validate(BASE / 'classics.bin', pins['classics.bin'])
    validate(BASE / 'rare.tsv', RARE_SHA)
    if common:
        validate(BASE / 'common.tsv', pins['common.tsv'])
        validate(BASE / 'exact-zh.bin', pins['exact-zh.bin'])
    utilities = bool(utilities or desktop)
    if nine and (not transformer or not initials):
        raise ValueError('--nine requires initials and transformer support')
    if nine:
        validate(BASE / 'nine-initials.bin', pins['nine-initials.bin'])
        validate(BASE / 'nine-order.bin', pins['nine-order.bin'])
        validate(BASE / 'nine-short.bin', pins['nine-short.bin'])
        validate(BASE / 'nine-phrases.bin', pins['nine-phrases.bin'])
    if phone:
        if desktop or not nine:
            raise ValueError('--phone requires --nine and excludes --desktop')
        validate(BASE / 'phone.bin', PHONE_SHA)
        validate(BASE / 'nine-spans.bin', SPANS_SHA)
    if desktop:
        validate(desktop, DESKTOP_SHA)
    words = transformer and bool(desktop or phone)
    if words:
        validate(BASE / 'daily-zh.bin', pins['daily-zh.bin'])
    keys = chat and initials and (spelling or nine or (utilities and transformer))
    letters = initials and (spelling or keys)
    if letters:
        validate(BASE / 'aligned-zh.bin', pins['aligned-zh.bin'])
    if keys:
        validate(BASE / 'dialogue-split.onnx', pins['dialogue-split.onnx'])
    if spelling:
        if not words:
            raise ValueError('--spelling requires --desktop or --phone and the word predictor')
        # Training on different GPUs can change individual weights. Check the
        # format and character ID mapping here, and every layer at load time.
        with spelling.open('rb') as inp:
            if (spelling.stat().st_size != 2366058 or inp.read(4) != b'PSP1'
                    or hashlib.sha256(inp.read(8190)).hexdigest() !=
                    '97af9fece49bb6e73f534d0d153e19a5c20a3de1469b03e056bf67fb7d922753'):
                raise ValueError('Unexpected desktop spelling model')
    with tempfile.TemporaryDirectory(dir=dest) as directory:
        tmp = Path(directory)
        if utilities:
            if __package__:
                from .assist import build
            else:
                from assist import build
            build(ROOT, data, tmp)
        english(data, tmp / 'english.bin', pins)
        build_dictionary(data, tmp, chat, frequency, common)
        if common:
            shutil.copyfile(BASE / 'exact-zh.bin', tmp / 'exact-zh.bin')
        if chat:
            shutil.copyfile(BASE / 'dialogue-zh.bin', tmp / 'dialogue-zh.bin')
            shutil.copyfile(BASE / 'fields-zh.bin', tmp / 'fields-zh.bin')
            shutil.copyfile(BASE / 'dialogue-next.bin', tmp / 'dialogue-next.bin')
            shutil.copyfile(BASE / 'classics.bin', tmp / 'classics.bin')
        build_tables(data, tmp)
        build_supplement(tmp, desktop is not None)
        model = desktop or BASE / ('phone.bin' if phone else 'sentence.bin')
        shutil.copyfile(model, tmp / 'sentence.bin')
        if phone:
            shutil.copyfile(BASE / 'nine-spans.bin', tmp / 'nine-spans.bin')
        if words:
            pack(BASE / 'daily-zh.bin', data / 'lexicon.tsv', tmp / 'words.bin')
        if nine:
            pack_initials(BASE / 'nine-initials.bin', tmp / 'nine-initials.bin', nine=True)
            shutil.copyfile(BASE / 'nine-order.bin', tmp / 'nine-order.bin')
            shutil.copyfile(BASE / 'nine-short.bin', tmp / 'nine-short.bin')
            if words:
                shutil.copyfile(BASE / 'nine-phrases.bin', tmp / 'nine-phrases.bin')
        if spelling:
            shutil.copyfile(spelling, tmp / 'spelling.bin')
        if letters:
            pack_initials(BASE / 'aligned-zh.bin', tmp / 'initials.bin')
        if keys:
            pack_dialogue(BASE / 'aligned-zh.bin', BASE / 'dialogue-split.onnx', tmp / 'dialogue-keys.bin')
        for name in ('LICENSE', 'THIRD_PARTY_NOTICES.md'):
            shutil.copyfile(ROOT / name, tmp / name)
        (tmp / 'licenses').mkdir()
        for path in (ROOT / 'licenses').glob('*.txt'):
            shutil.copyfile(path, tmp / 'licenses' / path.name)
        groups = {'base', 'rare'}
        groups.update(group for group, enabled in (
            ('common', common), ('short', nine), ('clauses', nine and words), ('spans', phone),
            ('chat', chat), ('words', words), ('spelling', spelling),
            ('letters', letters), ('keys', keys), ('nine', nine)) if enabled)
        index = inventory(tmp, groups, phone=phone)
        for file in sorted(tmp.rglob('*')):
            if file.is_file():
                path = dest / file.relative_to(tmp)
                path.parent.mkdir(exist_ok=True)
                os.replace(file, path)
        for name, magic, enabled in [('words.bin', b'PWW1', words),
                                     ('dialogue-zh.bin', b'PDL1', chat),
                                     ('fields-zh.bin', b'PFL1', chat),
                                     ('exact-zh.bin', (b'PXT1', b'PXT2'), common),
                                     ('dialogue-next.bin', b'PDC1', chat),
                                     ('classics.bin', b'PCL1', chat),
                                     ('spelling.bin', b'PSP1', spelling),
                                     ('initials.bin', b'PIN1', letters),
                                     ('dialogue-keys.bin', b'PDK1', keys),
                                     ('nine-spans.bin', b'P9G1', phone),
                                     ('nine-initials.bin', b'P9N1', nine),
                                     ('nine-order.bin', (b'P9R2', b'P9R3'), nine),
                                     ('nine-short.bin', b'P9S3', nine),
                                     ('nine-phrases.bin', (b'P9C1', b'P9C2'), nine and words)]:
            old = dest / name
            if not enabled and old.is_file():
                with old.open('rb') as src:
                    ours = src.read(4).startswith(magic)
                if ours:
                    old.unlink()
        # A reader observing a partially rebuilt directory must reject it.
        # Replace the manifest only after the last file has been published.
        (tmp / INDEX).write_bytes(index)
        os.replace(tmp / INDEX, dest / INDEX)
    model = '5-gram' if desktop or phone else '3-gram'
    if words:
        model += ' + words'
    if spelling:
        model += ' + spelling'
        if initials:
            model += ' + initials'
    if nine:
        model += ' + nine-key initials'
    if chat:
        model += ' + dialogue + fields' + (' + mixed keys' if keys else '')
    print(f'{dest} ({model})')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('dest', type=Path)
    cli.add_argument('--data', type=Path, default=ROOT / 'data')
    cli.add_argument('--desktop', type=Path, help='WX05 model from training/desktop/train.py')
    cli.add_argument('--spelling', type=Path, help='PSP1 model from training/desktop/spelling.py')
    cli.add_argument('--nine', action='store_true', help='Include the nine-key initials model')
    cli.add_argument('--phone', action='store_true', help='Use the pruned 5-gram and the word model with --nine')
    cli.add_argument('--utilities', action='store_true', help='Include desktop tables even with WX01')
    cli.add_argument('--no-transformer', action='store_true', help='Stage WX05 alone for comparison')
    cli.add_argument('--no-initials', action='store_true', help='Omit the aligned initials model (PIN1 or P9N1)')
    cli.add_argument('--no-chat-priors', action='store_true', help='Disable whole-spelling chat priors')
    cli.add_argument('--no-common', action='store_true', help='Compare without the supplementary everyday words')
    cli.add_argument('--no-frequency', action='store_true', help='Compare with uncalibrated dictionary counts')
    args = cli.parse_args()
    stage(args.data, args.dest, args.desktop, not args.no_transformer, args.spelling,
          not args.no_initials, not args.no_chat_priors, nine=args.nine, frequency=not args.no_frequency, utilities=args.utilities,
          common=not args.no_common, phone=args.phone)
