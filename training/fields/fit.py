#!/usr/bin/env python3
"""Fit PFL1 to closed, reviewed phrases and the existing Chinese training splits."""
import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass, field
from hashlib import sha256
import json
import math
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import sys
import zlib

import pypinyin
from pypinyin import lazy_pinyin

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "training"))
from dialogue.fit import BLOCK, REJECT, BAD_JOIN, dictionary, measure, sources
from mandarin import NOISE

# In particular, never learn from the pilot packs, the master word list,
# publicly quoted messages, evaluation outcomes or the dev/test prompts.
INDUSTRY = "01-行业场景/用法明细.tsv"
DAILY = "02-日常与网聊/用法明细.tsv"
SCENES = "06-预测研究/场景续写/train.jsonl"
PAIRS = "06-预测研究/训练相邻对照.tsv"
HOLD = "07-试用词包/暂缓与原因.tsv"
PINS = {
    INDUSTRY: "f75659bfad10ed9ee1afacb407b04a037ff5d9b2c43fcad0d9e2c411565f8600",
    DAILY: "56a6ba89252160876390a68c36cc245dcfc71bcc5c5d5b58ebbb2366b72b8b97",
    SCENES: "a4dca3d8cf1a2c4459160bb6ef1d7fc476e9633664e6c846a7e8902014031dab",
    PAIRS: "2c48aee08cd24f91b7a7ef9a53fc150cbf9a8355346c139a2963cc72a0d6e0cc",
    HOLD: "398a87ac441882029c0e61b25e52307bc0c63b79e2b1f99401e02d2ed9342dbb",
}
BACKOFF, DOMAIN, CASUAL, OBSERVED, SCENE, ENDING = range(6)
# Joining two separately harmless labels must not introduce requests for
# identifiers, offensive messages, or unwanted highly personal suggestions.
UNSAFE_JOIN = re.compile(
    r"车牌|牌号|号码|快递单|告诉我家|身份证|身高体重|工资多少|借钱|转钱|加我|私信|发照片|发个照片"
    r"|死|杀|活不|不想活|跳楼|狗肉|活该|滚|放屁|神经病|有病|操你|小三|脑残|白痴|蠢|笨蛋|傻"
    r"|失身|约炮|啪啪|睡我|睡你|开房|包养|裸照|脱衣|摸你|抱紧我|老公|老婆"
)
NINE = str.maketrans(
    "abcdefghijklmnopqrstuvwxyz", (ROOT / "prediction/t9.txt").read_text("ascii").strip()
)


@dataclass
class Form:
    kind: int
    pronunciation: list
    cuts: set = field(default_factory=set)


def dialogue_words():
    """Reuse the curated closed vocabulary, never extract a message as a new term."""
    data = (ROOT / "prediction/dialogue-zh.bin").read_bytes()
    magic, _, alphabet, count, crc = struct.unpack_from(">4sIIII", data)
    if magic != b"PDL1" or crc != zlib.crc32(data[20:]):
        raise ValueError("invalid dialogue model")
    sounds = []
    offset = 20
    for _ in range(alphabet):
        _, char, size = struct.unpack_from(">IHB", data, offset)
        offset += 7
        sounds.append((chr(char), data[offset:offset+size].decode("ascii")))
        offset += size
    for _ in range(count):
        n = data[offset] & 15
        ids = struct.unpack_from(f">{n}H", data, offset+8)
        offset += 8 + n*2
        if n >= 4:
            yield "".join(sounds[i][0] for i in ids), [sounds[i][1] for i in ids]
    if offset != len(data):
        raise ValueError("trailing dialogue bytes")


def safe(word):
    return re.fullmatch("[一-鿿]{2,12}", word) and not (
        BLOCK.search(word) or REJECT.search(word) or BAD_JOIN.search(word) or NOISE.search(word))


def training_forms(root):
    for name, digest in PINS.items():
        if sha256((root / name).read_bytes()).hexdigest() != digest:
            raise ValueError("unexpected training snapshot: " + name)

    def rows(name):
        with (root / name).open(encoding="utf-8") as f:
            yield from csv.DictReader(f, delimiter="\t", quoting=csv.QUOTE_NONE)

    held = {r["写法"] for r in rows(HOLD)}
    forms = {}
    skipped = Counter()

    def offer(word, py, kind, left=""):
        if word in held or len(word) < 3 or not safe(word):
            skipped[kind] += 1
            return
        item = forms.setdefault(word, Form(kind, py))
        if kind > item.kind:
            item.kind = kind
            item.pronunciation = py
        if left and 2 <= len(left) <= 8 and 2 <= len(word) - len(left) <= 8:
            item.cuts.add(len(left))

    training = {}
    for line in (root / SCENES).read_text(encoding="utf-8").splitlines():
        r = json.loads(line)
        if r["text"] != r["prefix"] + r["continuation"]:
            raise ValueError("misaligned split")
        training[r["text"]] = r["prefix"]
    for term, py in dialogue_words():
        offer(term, py, BACKOFF)
    for section in (INDUSTRY, DAILY):
        for r in rows(section):
            word = r["写法"]
            if r["试用状态"] in {"地域原样", "暂缓"} or r["字音支持"] != "全":
                continue
            if r["本人前文"]:
                if training.get(word) == r["本人前文"]:
                    left = r["本人前文"]
                    py = r["普通话拼音"].split()
                    offer(word, py, SCENE, left)
                    # The left side also has to be typeable on its own.
                    # Only accept annotated boundaries on the train split.
                    if len(left) >= 3 and left not in forms and word not in held:
                        offer(left, py[:len(left)], DOMAIN if section == INDUSTRY else CASUAL)
            elif r["类型"] in {"专业词", "业内用语", "日常用词", "日常说法"}:
                offer(word, r["普通话拼音"].split(), DOMAIN if section == INDUSTRY else CASUAL)
    # These rows define the approved pairs, not the estimator. Recount from
    # the four pinned train streams instead of adding overlapping count bins.
    for r in rows(PAIRS):
        word = r["左段"] + r["右段"]
        py = forms[word].pronunciation if word in forms else lazy_pinyin(word)
        offer(word, py, OBSERVED, r["左段"])
    print("eligible", Counter(item.kind for item in forms.values()), "filtered", skipped, flush=True)
    return forms, held


def adjacent(forms, ids, streams, cache):
    # This model can suggest a complete clause ending where a single-token
    # GRU is limited to the first word. Only dictionary words and reviewed
    # phrases are labels; the counter never acquires new strings.
    vocabulary = set(ids) | set(forms)
    vocabulary.update(w[i:] for w, f in forms.items() for i in f.cuts)
    words = sorted(w for w in vocabulary if 2 <= len(w) <= 6 and safe(w))
    table = "".join(w + "\n" for w in words).encode()
    _, paths = sources(streams)
    src = Path(__file__).with_name("endings.rs")
    pins = ROOT / "docs/daily-prediction/streams.sha256"
    version = sha256(src.read_bytes() + table + pins.read_bytes()).hexdigest().encode()
    data = None
    if cache and cache.exists():
        marker, _, cached = cache.read_bytes().partition(b"\n")
        if marker == version + sha256(cached).hexdigest().encode():
            data = cached
    if data is None:
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "endings"
            subprocess.run(["rustc", "--edition=2021", "-O", str(src), "-o", exe], check=True)
            data = subprocess.check_output([exe, *paths], input=table)
        if cache:
            cache.write_bytes(version + sha256(data).hexdigest().encode() + b"\n" + data)
    items = []
    for line in data.splitlines():
        x, y, a, b, c, d = map(int, line.split())
        # Give small general/daily/travel training splits a voice without
        # assigning them the prevalence of the main chat stream.
        support, total = a + 12*b, c + 12*d
        if not (0 <= a <= c and 0 <= b <= d and a + b >= 8):
            raise ValueError("invalid ending counts")
        rate = support / (total + 128)
        word = words[x] + words[y]
        if rate < .006 or not safe(word) or UNSAFE_JOIN.search(word):
            continue
        strength = rate ** .75 * math.log2(1 + support)
        items.append((strength, words[x], words[y], support, rate))
    return sorted(items, reverse=True)[:8192]


def confidence(support, rivals):
    """Smoothed share of competing closed forms and whole utterance spellings."""
    return max(1, round(255 * support / (support + 2 + max(0, rivals))))


def build(forms, counts, target, streams, cache, held):
    size, ids, lexicon = dictionary(ROOT / "data/lexicon.tsv")
    alpha, numeric, prefixes = Counter(), Counter(), Counter()
    features = {}
    for word, raw in zip(sorted(forms), counts, strict=True):
        f = forms[word]
        seen, starts, whole, rivals, digit_rivals, *prefix = map(int, raw.split())
        if not (len(prefix) == len(word) and seen == prefix[-1] and seen >= starts >= whole >= 0
                and digit_rivals >= rivals >= 0 and all(a >= b for a, b in zip(prefix, prefix[1:]))):
            raise ValueError("bad frequency observations")
        if f.kind == OBSERVED and seen < 32:
            continue
        # The base trie spells 女/绿 with u. Do not change the key labels or
        # conflate their actual reading with pinyin nu/lu in input handling.
        path = []
        for ch, sound in zip(word, f.pronunciation, strict=True):
            py = {"nv": "nu", "lv": "lu"}.get(sound, sound)
            if (ch, py) not in lexicon:
                raise ValueError(f"unverified character in {word}: {ch} {py}")
            path.append((lexicon[ch, py], ch, py))
        key = "".join(py[0] for _, _, py in path)
        nine = key.translate(NINE)
        # Small authored priors keep novel technical terms available without
        # mistaking the number of example rows for a frequency of use.
        prior = (0, 6, 8, 0, 10)[f.kind]
        support = prior + .38 * seen + .62 * starts + 2 * whole
        mass = prior + min(1200, 2 * whole + .18 * starts + .05 * seen)
        alpha[key] += mass
        numeric[nine] += mass
        for cut in f.cuts:
            prefixes[word[:cut]] += 1
        features[word] = (path, support, mass, key, nine, seen, whole, rivals, digit_rivals, prefix)
    # Train a small context-only backoff for productive endings, including
    # multiword tails that were absent from the short-phrase inventory.
    learned = defaultdict(dict)
    for strength, left, tail, support, rate in adjacent(forms, ids, streams, cache):
        word = left + tail
        if held.intersection((left, tail, word)):
            continue
        if word not in features:
            py = lazy_pinyin(left) + lazy_pinyin(tail)
            path = [(ch, {"nv": "nu", "lv": "lu"}.get(sound, sound))
                    for ch, sound in zip(word, py, strict=True)]
            if any(pair not in lexicon for pair in path):
                continue
            path = [(lexicon[pair], *pair) for pair in path]
            forms[word] = Form(ENDING, py)
            features[word] = (path, support, 0, "", "", 0, 0, 0, 0, [0] * len(word))
        learned[word][len(tail)] = min(254, round(118 + 110 * math.sqrt(rate) + 6 * strength))
    alphabet, records = {}, []
    kinds, lengths = Counter(), Counter()
    vocabulary = set(forms) | set(ids)
    for word, values in sorted(features.items()):
        path, support, mass, key, nine, seen, whole, rivals, digit_rivals, prefix = values
        f = forms[word]
        letter = confidence(mass, alpha[key] - mass + rivals - whole)
        number = min(letter, confidence(mass, numeric[nine] - mass + digit_rivals - whole))
        frequency = min(255, max(1, round(12 * math.log2(1 + support))))
        endings = bytearray(8)
        # A near-complete technical term can leave only one character,
        # e.g. 产品路线 → 图. Reserve this for short curated expressions.
        if (f.kind in (DOMAIN, CASUAL) and 4 <= len(word) <= 9
                and word[-1] not in "啊吧呗呀吗呢啦哦了的是在还就我你他她又那有个把很想要"):
            endings[0] = 120
        cuts = () if f.kind == ENDING else range(2, min(len(word) - 1, 9))
        for cut in cuts:
            left, tail = word[:cut], word[cut:]
            if len(tail) > 8:
                continue
            # Back off only to a real word boundary. Skip mechanical splits
            # where the proposed tail is neither a word nor an approved chunk.
            explicit = cut in f.cuts
            if not explicit and not (left in vocabulary and tail in vocabulary):
                continue
            occurrences = prefix[cut-1]
            # Conditional strength is smoothed toward the supervised
            # examples. Penalize prolific prefixes and competing continuations.
            prior = 12 if explicit and f.kind == SCENE else 2 if explicit else .5
            rate = (seen + prior) / (occurrences + prior * max(1, prefixes[left]) + 3)
            if explicit:
                score = 100 + 8 * math.log2(1 + seen) + 62 * math.sqrt(rate)
                score -= 8 * math.log2(prefixes[left])
            elif f.kind in (DOMAIN, CASUAL):
                score = 55 + 5 * math.log2(1 + seen) + 55 * math.sqrt(rate)
            elif (seen >= 24 and rate >= .005 or whole >= 8 or seen >= 4 and rate >= .03):
                score = 38 + 7 * math.log2(1 + seen) + 70 * math.sqrt(rate)
            else:
                continue
            endings[len(tail)-1] = min(255, max(1, round(score)))
        for length, score in learned.get(word, {}).items():
            endings[length-1] = max(endings[length-1], score)
        for length, score in enumerate(endings, 1):
            if score:
                lengths[length] += 1
        if f.kind == BACKOFF and not any(endings):
            continue
        indices = [alphabet.setdefault(t, len(alphabet)) for t in path]
        meta = bytes([f.kind << 4 | len(word), frequency, letter, number]) + endings
        records.append(meta + struct.pack(f">{len(word)}H", *indices))
        kinds[f.kind] += 1
    if not (0 < len(alphabet) <= 8192 and 0 < len(records) <= 65535):
        raise ValueError("PFL1 dimensions")
    table = b"".join(struct.pack(">IHB", idx, ord(ch), len(py)) + py.encode("ascii")
                     for idx, ch, py in alphabet)
    body = table + b"".join(records)
    header = struct.pack(">4sIIII", b"PFL1", size, len(alphabet), len(records), zlib.crc32(body))
    target.write_bytes(header + body)
    print("characters", len(alphabet), "rows", len(records), "by kind", sorted(kinds.items()))
    print("splits", sum(lengths.values()), "by tail", sorted(lengths.items()))
    print(len(body)+20, sha256(header + body).hexdigest(), target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--streams", type=Path, default=ROOT / "data/daily/out")
    parser.add_argument("--counts", type=Path, help="optional local aggregate cache")
    args = parser.parse_args()
    if pypinyin.__version__ != "0.55.0":
        raise ValueError("use pypinyin 0.55.0")
    forms, held = training_forms(args.snapshot)
    counts = measure(sorted(forms), args.streams, args.counts)
    cache = args.counts.with_name(args.counts.name + ".endings") if args.counts else None
    build(forms, counts, args.output, args.streams, cache, held)


if __name__ == "__main__":
    main()
