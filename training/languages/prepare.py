#!/usr/bin/env python3
"""Prepare independent per-language, deduplicated Tatoeba splits and compact IME lexicons."""
from __future__ import annotations

import argparse
import bz2
import collections
import csv
import hashlib
import json
import re
import unicodedata as ud
import urllib.request
from pathlib import Path

from reading import hira, keystrokes

ROOT = Path(__file__).resolve().parent
LANGS = dict(ja="jpn", ko="kor", fr="fra", es="spa", de="deu", pt="por", ru="rus")
LEX = 45000
PAIRS = 105000
URL = "https://downloads.tatoeba.org/exports/per_language/"
KOR = "https://raw.githubusercontent.com/songys/Chatbot_data/4cf20d13fc46f5037fd1c531cd566e2dd9f72974/"
CLDR = "https://raw.githubusercontent.com/unicode-org/cldr-json/49.0.0/cldr-json/"
PIN = {row.split()[1]: row.split()[0] for row in (ROOT / 'sources.sha256').read_text().splitlines()}


def fetch(directory, filename, url):
    path = directory / filename
    if not path.exists():
        directory.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(url, timeout=180) as stream:
            data = stream.read()
        if hashlib.sha256(data).hexdigest() != PIN[filename]:
            raise ValueError(f"{url} changed. Inspect and explicitly repin a newer snapshot.")
        path.write_bytes(data)
    if hashlib.sha256(path.read_bytes()).hexdigest() != PIN[filename]:
        raise ValueError(f"Checksum mismatch: {path}")
    return path


def write(path, *records):
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for rows in records:
            for row in rows:
                print(*row, file=handle, sep="\t")


# No addresses, numeric identifiers, long sentences or frequent artificial proper names.
EXCLUDE = re.compile(r"[\d@/<>]|https?|www\.|(?:\b(?:tom|toms|mary|мария|том(?:а|ом|у)?|мэри)\b|トム|メアリー|톰|메리)", re.I)
WORD = {
    "ko": re.compile(r"[가-힣]+"),
    "ru": re.compile(r"[а-яё]+", re.I),
    "es": re.compile(r"[a-záéíóúüñ]+", re.I),
    "fr": re.compile(r"[a-zàâéèêëîïôûùüÿçœæ]+", re.I),
    "de": re.compile(r"[a-zäöüß]+", re.I),
    "pt": re.compile(r"[a-zàáâãéêíóôõúüç]+", re.I)
}


def japanese(tagger, text):
    for term in tagger(text):
        s = term.surface
        if re.fullmatch(r"[ぁ-ゖァ-ヶ一-鿿々ー]+", s):
            reading = hira(term.feature.kana or s)
            if re.fullmatch(r"[ぁ-ゖー]{1,24}", reading) and len(s) <= 16:
                yield s, reading


def emoji(cache, code, tokenize):
    glyphs = {}
    catalog = ROOT.parents[1] / 'android/emoji/emoji-catalog.tsv'
    for row in catalog.read_text().splitlines():
        if row and not row.startswith("#"):
            _, g, base, *_ = row.split("\t")
            if g == base:
                glyphs[g.replace("\ufe0f", "")] = g
    entries = collections.defaultdict(list)
    for table, directory in (("annotations", "cldr-annotations-full"),
                             ("annotationsDerived", "cldr-annotations-derived-full")):
        url = f"{CLDR}{directory}/{table}/{code}/annotations.json"
        source = fetch(cache, f"{code}-{table}.json", url)
        for glyph, label in json.loads(source.read_text())[table]["annotations"].items():
            emoji = glyphs.get(glyph.replace("\ufe0f", ""))
            if not emoji:
                continue
            for suffix in label.get("tts", []) + label.get("default", []):
                terms = list(tokenize(suffix))
                if not terms:
                    continue
                q = "".join(r for word, r in terms)
                if len(q) <= 24 and emoji not in entries[q] and len(entries[q]) < 6:
                    entries[q].append(emoji)
    return sorted((q, g) for q, seq in entries.items() for g in seq)


def prepare(cache, work, code):
    iso = LANGS[code]
    source = fetch(cache, f"{iso}.bz2", f"{URL}{iso}/{iso}_sentences_detailed.tsv.bz2")
    out = work / 'pack'
    out.mkdir(exist_ok=True, parents=True)
    if code == "ja":
        import fugashi
        tagger = fugashi.Tagger()

        def tokenize(sentence):
            return japanese(tagger, sentence)
    else:
        def tokenize(sentence):
            for surface in WORD[code].findall(sentence):
                if len(surface) <= 24:
                    yield surface, surface.lower()

    authors, seen = set(), set()
    counts, surface_counts, phrases = (collections.Counter() for _ in range(3))
    samples = {s: 0 for s in ("train", "valid", "test")}
    starter = next(row.split("\t")[1] for row in (ROOT / "conversation.tsv").read_text().splitlines()
                   if row.startswith(code + "\t"))
    files = {s: (work / f"{s}.lines").open("w", encoding="utf-8") for s in samples}

    def observe(terms, weight):
        ids = []
        for i, (w, reading) in enumerate(terms):
            key = (w.lower(), reading)
            ids.append(key)
            counts[key] += weight
            if code == "de" and (i > 0 or weight > 1):
                surface_counts[w] += weight
            if code == "ja" and weight == 1:
                for n in (2, 3, 4):
                    if len(ids) >= n:
                        sub = ids[-n:]
                        text = "".join(s for s, _ in sub)
                        yomi = "".join(r for _, r in sub)
                        if 2 <= len(text) <= 12 and len(yomi) <= 18:
                            phrases[(text, yomi)] += 1

    for sentence in starter.split() if code == 'ja' else [starter]:
        # Preserve standard single words and common greetings. Not part of the test split.
        terms = list(tokenize(sentence))
        observe(terms, 220 if code == 'ko' else 600)
        if code == "ja":
            yomi = "".join(r for w, r in terms)
            if yomi:
                counts[(sentence, yomi)] += 1400
    if code == "ja":
        counts.update({("明日", "あした"): 3400, ("日本", "にほん"): 2400,
                       ("今日は", "きょうは"): 2000, ("こんにちは", "こんにちは"): 2600,
                       ("有難う", "ありがとう"): 200, ("大丈夫", "だいじょうぶ"): 2900,
                       ("私", "わたし"): 5000, ("東京", "とうきょう"): 2600,
                       ("日本語", "にほんご"): 2900, ("お早う", "おはよう"): 180,
                       ("こんにちは", "こんにちわ"): 2500, ("こんばんは", "こんばんわ"): 2500,
                       ("日本人", "にほんじん"): 1600, ("今日", "きょう"): 1500,
                       ("お疲れ様です", "おつかれさまです"): 1500, ("仕事", "しごと"): 1400,
                       ("今日の天気", "きょうのてんき"): 800, ("行ってきます", "いってきます"): 900,
                       ("また明日", "またあした"): 1150, ("昨日", "きのう"): 1900,
                       ("どういたしまして", "どういたしまして"): 1600})
    def lines():
        with bz2.open(source, 'rt', encoding='utf-8') as stream:
            for row in stream:
                fields = row.rstrip('\n').split('\t')
                if len(fields) == 6 and fields[1] == iso and fields[3] not in ('', r'\N'):
                    yield fields[2], fields[3]
        if code == "ko":
            with fetch(cache, "ko-ChatbotData.csv", KOR + "ChatbotData.csv").open(
                    encoding="utf-8-sig", newline="") as f:
                for pair in csv.DictReader(f):
                    yield pair['Q'], None
                    yield pair['A'], None

    for sentence, author in lines():
        text = ud.normalize("NFC", sentence)
        if not 2 <= len(text) <= 155 or EXCLUDE.search(text):
            continue
        terms = list(tokenize(text))
        if not 2 <= len(terms) <= 28:
            continue
        key = " ".join(w.lower() for w, _ in terms)
        # Split by the case/punctuation-normalized sentence, never by individual tokens.
        if key in starter.lower():
            continue
        digest = int.from_bytes(hashlib.blake2s(key.encode(), digest_size=8).digest(), "big")
        if digest in seen:
            continue
        seen.add(digest)
        bucket = digest % (25 if code == "ko" else 100)
        split = "test" if bucket == 0 else "valid" if bucket == 1 else "train"
        samples[split] += 1
        if split == "train":
            observe(terms, 1)
        if author:
            authors.add(author)
        print(*(w.lower() + ":" + r for w, r in terms), file=files[split])
    for f in files.values():
        f.close()
    if code == "ja":
        for key, freq in phrases.most_common(16500):
            if freq >= 5 and key not in counts:
                counts[key] = freq
    sorted_words = sorted(counts, key=lambda w: (-counts[w], w))[:LEX]
    # 0 is left padding (beginning of sentence), 1 is unknown.
    indices = {word: i for i, word in enumerate(sorted_words, 2)}

    def lexicon():
        for w, r in sorted_words:
            surface = w.title() if code == 'de' and surface_counts[w.title()] > surface_counts[w] else w
            yield surface, r, counts[w, r]
    write(out / "words.tsv", lexicon())
    pairs = collections.Counter()
    keys = "abcdefghijklmnopqrstuvwxyz-" if code == "ja" else (
        "абвгдежзийклмнопрстуфхцчшщъыьэюя" if code == "ru" else "abcdefghijklmnopqrstuvwxyz")
    (out / "alphabet.txt").write_text(keys, encoding="utf-8")
    kidx = {k: i for i, k in enumerate(keys, 2)}
    key_cache = {}

    for split in samples:
        import array
        targets = array.array('H')
        strokes = bytearray()
        with (work / f"{split}.lines").open(encoding="utf-8") as stream:
            for line in stream:
                sentence = [tuple(item.split(":")) for item in line.split()]
                values = [indices.get(word, 1) for word in sentence]
                if split == "train":
                    pairs.update((a, b) for a, b in zip(values, values[1:]) if min(a, b) >= 2)
                targets.append(0)
                targets.extend(values)
                strokes.append(0)
                for j, (_, r) in enumerate(sentence):
                    if j and code != 'ja':
                        strokes.append(1)
                    if r not in key_cache:
                        key_cache[r] = bytes(kidx[k] for k in keystrokes(code, r) if k in kidx)
                    strokes.extend(key_cache[r])
        if __import__('sys').byteorder != 'little':
            targets.byteswap()
        (work / f"{split}.words").write_bytes(targets.tobytes())
        (work / f"{split}.keys").write_bytes(strokes)
    kept = []
    per = collections.Counter()
    for (a, b), n in pairs.most_common():
        if n < 2 or len(kept) >= PAIRS:
            break
        if per[a] < 18:
            kept.append((a, b, n))
            per[a] += 1
    write(out / "pairs.tsv", sorted(kept))
    write(out / "emoji.tsv", emoji(cache, code, tokenize))
    notice = (f"Prelude · {code} · Tatoeba {iso} sentences, 2026-12-12 snapshot\n"
              f"https://tatoeba.org/ · {URL}{iso}/\n"
              "CC BY 2.0 FR https://creativecommons.org/licenses/by/2.0/fr/\n"
              "Filtered and tokenized. Word counts, pairs and model weights derived by Prelude.\n"
              "No audio or full source sentences included.\n"
              "Contributors: " + ", ".join(sorted(authors)) + "\n\n")
    if code == 'ja':
        import unidic_lite
        notice += "Japanese analysis: UniDic 2.1.2\n" + (Path(unidic_lite.DICDIR) / 'BSD').read_text() + "\n"
    if code == 'ko':
        notice += ("Plus daily conversation, tokenized as above. Youngsook Song (2018). "
                   "Chatbot_data_for_Korean v1.0. https://github.com/songys/Chatbot_data\n")
        notice += fetch(cache, "ko-LICENSE", KOR + "LICENSE").read_text() + "\n"
    notice += "Emoji annotations from Unicode CLDR 49.0.0. Indexed by language.\n"
    notice += (ROOT.parents[1] / 'licenses/Unicode-License-V3.txt').read_text()
    (out / 'NOTICE.txt').write_text(notice, encoding="utf-8")
    stats = dict(language=code, split=samples, vocabulary=len(sorted_words), pairs=len(kept),
                 contributors=len(authors), source=PIN[f"{iso}.bz2"])
    (work / 'stats.json').write_text(json.dumps(stats, sort_keys=True) + '\n')
    print(stats)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("cache", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("code", choices=LANGS)
    args = parser.parse_args()
    prepare(args.cache, args.output / args.code, args.code)
