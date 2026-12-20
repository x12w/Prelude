#!/usr/bin/env python3
"""Fit the shared, read-only PDL1 short-phrase model. No free text enters the inventory."""
import argparse
from collections import Counter
import csv
import hashlib
from itertools import chain
import math
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib

import pypinyin
from pypinyin import lazy_pinyin, pinyin_dict

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
TABLES = HERE.parent / 'words/zh_dialogue'
for folder in ('daily', 'spoken', 'desktop'):
    sys.path.insert(0, str(HERE.parent / folder))
from sources import source, verify
from grammar import inventory
from chat_prior import dictionary
from train import sources

PIN = 'https://raw.githubusercontent.com/amzxyz/rime-wanxiang-data/aea2b289f60833f1a34c75a4cf16ecb42062802e/dicts/'
FILES = {
    'abbrev.dict.yaml': ('f393b0f89cbe9bcbc3501cf1edfd313712c82f8f008b334004adf41ad62ffb8a', PIN + 'abbrev.dict.yaml'),
    't9_abbrev.dict.yaml': ('ec1cab1527718a4c90c6d893ae0e68ee874636f7226aa60f4b44cbe3dbe2b35b', PIN + 't9_abbrev.dict.yaml')
}
BLOCK = re.compile((ROOT / 'prediction/exclusions.txt').read_text(encoding='utf-8').strip()
                   + r'|[零〇一二三四五六七八九两兩幺壹贰叁肆伍陆柒捌玖]{3,}|(.)\1\1')
HAN = re.compile('[一-鿿]{2,10}')
# The prior is deliberately distinct from the observed number of messages.
PATTERN, SHORTCUT, CURATED, DAILY, TREND, RECENT, JOIN, BRIEF = range(8)
# Avoid automatically recommending insults, stray templates and
# combinations that change meaning when glued across a word boundary.
REJECT = re.compile('死一边去|死了吗|还没死|丑八怪|小屁孩|你烦死了|睡你|哭死你|烦死了你|这么丑|去你$|脑子进水|^没脑子$')
BAD_JOIN = re.compile('傻|丑|死女人|死孩子|垃圾|胖子|脑子|讨厌你|智商|毛病|累死你|不想死|狗东西|猪哥哥|在床上')


def allowed(term):
    return bool(HAN.fullmatch(term) and not BLOCK.search(term))


def rows(name):
    with (TABLES / (name + '.tsv')).open(encoding='utf-8') as f:
        yield from csv.DictReader(f, delimiter='\t', quoting=csv.QUOTE_NONE)


def authored():
    seen = set()
    for line in (HERE / 'phrases.txt').read_text(encoding='utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        tag, *items = line.split()
        for w in items:
            if not allowed(w) or w in seen:
                raise ValueError('invalid or duplicate dialogue form: ' + w)
            seen.add(w)
            yield w, {'daily': DAILY, 'trend': TREND, 'recent': RECENT}[tag]


def variants(roots):
    # Only these boundaries can be joined. The training stream votes for
    # complete hypotheses, never supplies text, a new name or a spelling.
    starts = """我 你 他 她 我们 你们 那 这 那我 那你 那就 这个 那个 现在 今天 明天 最近 刚刚
        其实 原来 所以 只是 不过 然后 还是 已经 怎么 为什么 真的 感觉 也是 就是 不是 可是 应该
        我也 我就 我还 我刚 我都 我想 我是 我没 我不 我在 我要 我觉得 我以为 我真的 我现在 我已经
        你也 你就 你还 你是 你不 你在 你说 你要 你怎么 你是不是 也 都 就 又 不 没 还 很 太 好 刚
        一直 终于 特别 那么 这么 可能 只能 还有 哈哈 好吧""".split()
    ends = """了 啊 呀 吧 嘛 哦 啦 呢 的 么 呗 吗 哈 诶 哇 了啊 了吧 了么 了吗 了呀 的啊 的吧 的呢
        你 我 一下 这个 这样 什么 怎么办 怎么说 什么时候 怎么样 是吗 也是 没有 哈哈""".split()
    for root in roots:
        if len(root) <= 5:
            for text in starts:
                yield text + root
            for text in ends:
                yield root + text
    for subject in '我 你 他 她 我们 你们 那你 那我 现在 今天 明天'.split():
        for action in '想 要 可以 不想 想要 要不要 还没 刚 先 准备 一起 打算 什么时候 还在'.split():
            for obj in '下班 上班 下课 回去 回来 出去 起床 睡觉 吃饭 吃什么 吃点什么 出发 出门 去哪里 过来 回家 到家 到了 喝奶茶 去吃饭 去看电影 一起去 过去 接你 找你 打游戏'.split():
                for end in ('', '啊', '吧', '了', '吗', '呢'):
                    yield subject + action + obj + end


def combinations():
    # Generate from pinned vocabulary IDs and closed grammatical frames.
    # The training text supplies votes, not the strings.
    daily = ROOT / 'prediction/daily-zh.bin'
    verify(daily, '10caa19a9b8aeb7f9e3a067db99bb5e9ff91192f5d2200540e5280c61306031d')
    with daily.open('rb') as f:
        if f.read(6) != b'PLW1zh':
            raise ValueError('missing Mandarin labels')
        words = f.read(int.from_bytes(f.read(4), 'big')).decode().splitlines()
    # Let the counter decide which known short words are actually used as
    # free-standing replies. Do not construct them from arbitrary glyphs.
    yield from (w for w in words if len(w) == 2)
    common = [w for w in words[:900] if not BLOCK.search(w) and len(w) <= 4]
    for left in common:
        for right in common:
            if len(left + right) >= 3:
                yield left + right
    subjects = """我 你 他 她 那 这 别 还 真 就 太 是 很 好 都 在 要 又 也 有 不 没 想 能 会 先 才
        我也 我都 我还 我会 我是 我不 我没 我想 我在 我就 我们 你们 你也 你还 你是 你就 你不 你要
        那我 那你 那就 那是 那还 怎么 真的 还是 可以 这么 什么 现在 今天""".split()
    endings = '了 的 啊 吗 呢 吧 呀 么 你 我'.split()
    for word in (w for w in words[:2400] if 2 <= len(w) <= 4 and not BLOCK.search(w)):
        for end in endings:
            yield word + end
        for start in subjects:
            yield start + word
            for end in endings:
                yield start + word + end


def candidates(cache, fetch):
    if pypinyin.__version__ != '0.55.0':
        raise ValueError('use pypinyin==0.55.0')
    verify(TABLES / 'inventory.tsv', 'ba9187f589846135fa568331e36b7481bac9e46658590e632489b7b64c573e4b')
    verify(TABLES / 'readings.tsv', '1d8df90b8e07b5a1910e0cbbe23dc6ed1336b6d223b958fc2a91df0dc7c9f1f3')
    selected, restricted, analysis = set(), set(), set()
    for row in rows('inventory'):
        if row['适用'] in ('日常', '轻松') and row['位置'] in ('可独立', '常作开头', '句内', '句尾'):
            selected.update(filter(allowed, row['写法'].split()))
        else:
            restricted.update(row['写法'].split())
            if row['适用'] == '仅分析':
                analysis.update(row['写法'].split())
    restricted -= selected
    # Use the lexical forms, not vendor-specific v/i/u shortcuts or order.
    # Keep only dictionary-backed, independently attested entries when scoring.
    shortcuts = set()
    for name in FILES:
        with source(cache, name, fetch, FILES).open(encoding='utf-8') as f:
            for line in f:
                word, tab, _ = line.partition('\t')
                if tab and allowed(word) and word not in restricted:
                    shortcuts.add(word)
    old = inventory()
    extra = dict(authored())
    roots = selected | {w for w, kind in old.items() if kind} | set(extra)
    forms = {w: PATTERN for w in chain(old, variants(roots)) if allowed(w) and w not in restricted}
    for word in combinations():
        if allowed(word) and word not in restricted:
            forms.setdefault(word, BRIEF if len(word) == 2 else JOIN)
    forms.update(dict.fromkeys((w for w in shortcuts if len(w) >= 3), SHORTCUT))
    forms.update(dict.fromkeys(selected, CURATED))
    forms.update({w: DAILY if kind == 1 else TREND for w, kind in old.items() if kind})
    forms.update(extra)
    for word in analysis - selected:
        forms.pop(word, None)
    print('proposed', len(forms), 'shortcuts', len(shortcuts), 'edited', Counter(extra.values()), flush=True)
    return forms


def measure(words, streams, cache):
    _, paths = sources(streams)
    heads = {}
    for cp in range(0x4e00, 0xa000):
        if cp in pinyin_dict.pinyin_dict:
            h = lazy_pinyin(chr(cp))[0][0]
            if 'a' <= h <= 'z':
                heads[chr(cp)] = h
    # The initial competition denominators use one canonical reading per
    # character for *both* the incoming data and the candidate.
    lookup = ''.join(ch + v + '\n' for ch, v in heads.items()).encode()
    keys = ''.join(w + '\t' + ''.join(heads[ch] for ch in w) + '\n' for w in words).encode()
    src = HERE.parent / 'spoken/count.rs'
    version = hashlib.sha256(src.read_bytes() + lookup + keys +
                              (ROOT / 'docs/daily-prediction/streams.sha256').read_bytes()).hexdigest()
    if cache and cache.exists():
        signature, _, counts = cache.read_bytes().partition(b'\n')
        if signature == version.encode() + hashlib.sha256(counts).hexdigest().encode():
            return counts.splitlines()
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp)
        (path / 'heads').write_bytes(lookup)
        # Keep the original PSR1 counter and its single-file interface.
        with (path / 'train').open('wb') as out:
            for stream in paths:
                with stream.open('rb') as f:
                    shutil.copyfileobj(f, out, 1 << 20)
        exe = path / 'count'
        subprocess.run(['rustc', '--edition=2021', '-O', src, '-o', exe], check=True)
        counts = subprocess.check_output([exe, path / 'heads', path / 'train', '--brief'], input=keys)
    if cache:
        cache.write_bytes(version.encode() + hashlib.sha256(counts).hexdigest().encode() + b'\n' + counts)
    return counts.splitlines()


def score(word, kind, line):
    seen, starts, whole, rivals, digits, *prefix = map(int, line.split())
    if not (len(prefix) == len(word) and seen == prefix[-1] and seen >= starts >= whole >= 0
            and digits >= rivals >= 0 and all(i >= j for i, j in zip(prefix, prefix[1:]))):
        raise ValueError('invalid occurrence counts')
    if kind == BRIEF:
        if whole < 60 or seen < 180 or BAD_JOIN.search(word):
            return
        kind = PATTERN
    if kind == JOIN:
        if whole < 8 or starts < 12 or seen < 18 or BAD_JOIN.search(word):
            return
        kind = PATTERN
    if kind == PATTERN and (whole < 4 and starts < 48 or seen < 10):
        return
    if kind == SHORTCUT and (whole < 6 or seen < 40):
        return
    # Stand-alone turns are stronger evidence than a substring. Independent
    # editorial priors make newly coined terms reachable before corpus refresh.
    prior = (0, 0, 4, 25, 14, 24)[kind]
    mass = whole + .10 * starts + .009 * seen + prior
    freq = min(255, round(12 * math.log2(1 + mass)))

    def confidence(total):
        return round(255 * mass / (mass + max(total - whole, 0) + 12))

    endings = []
    for size in range(1, 5):
        left = len(word) - size
        q = 0
        if 2 <= left <= 8:
            p = (seen + prior) / (prefix[left - 1] + 80 + 4 * prior)
            # Very small probabilities are still useful once a typed
            # syllable narrows the alternatives. Never use them unprompted.
            q = max(1, min(255, round(255 + 22 * math.log2(p))))
        endings.append(q)
    return bytes([kind * 16 + len(word), freq, confidence(rivals), confidence(digits), *endings])


def build(forms, counts, target):
    size, _, lexicon = dictionary(ROOT / 'data/lexicon.tsv')
    fixes = {row['写法']: row['首选键序'].split() for row in rows('readings')}
    symbols, packed, kinds = {}, [], Counter()
    for word, line in zip(sorted(forms), counts, strict=True):
        kind = forms[word]
        if REJECT.search(word):
            continue
        meta = score(word, kind, line)
        if not meta:
            continue
        syllables = fixes.get(word) or lazy_pinyin(word)
        parts = []
        for ch, py in zip(word, syllables, strict=True):
            # Legacy nu/lu in the character dictionary, not a change of label.
            base = {'nv': 'nu', 'lv': 'lu'}.get(py, py)
            if (ch, base) not in lexicon:
                break
            pair = lexicon[ch, base], ch, base
            parts.append(pair)
        if len(parts) != len(word):
            if DAILY <= kind <= RECENT:
                raise ValueError('unverified reading: ' + word)
            continue
        path = [symbols.setdefault(pair, len(symbols)) for pair in parts]
        kinds[kind] += 1
        packed.append(meta + struct.pack('>' + 'H' * len(path), *path))
    if not (0 < len(symbols) <= 8192 and 0 < len(packed) <= 65535):
        raise ValueError('size outside PDL1 limits')
    alphabet = b''.join(struct.pack('>IHB', i, ord(ch), len(py)) + py.encode('ascii')
                        for i, ch, py in symbols)
    payload = alphabet + b''.join(packed)
    header = struct.pack('>4sIIII', b'PDL1', size, len(symbols), len(packed), zlib.crc32(payload))
    target.write_bytes(header + payload)
    print('symbols', len(symbols), 'phrases', len(packed), 'by kind', dict(sorted(kinds.items())))
    print(target, target.stat().st_size, hashlib.sha256(target.read_bytes()).hexdigest())


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('output', type=Path)
    cli.add_argument('--raw', type=Path, default=ROOT / 'data/daily/raw')
    cli.add_argument('--fetch', action='store_true')
    cli.add_argument('--streams', type=Path, default=ROOT / 'data/daily/out')
    cli.add_argument('--counts', type=Path, help='temporary aggregate cache, never packaged')
    args = cli.parse_args()
    choices = candidates(args.raw, args.fetch)
    build(choices, measure(sorted(choices), args.streams, args.counts), args.output)
