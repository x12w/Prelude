#!/usr/bin/env python3
"""Generate the offline keyboard and Chinese search tables from Emoji 18 / CLDR 49.
Usage: python3 android/tools/build_emoji.py --cache /tmp/emoji --fetch --out android/emoji
Only the Unicode fully-qualified sequences belong in the keyboard. A composite is
a single selection. Use the derived annotations for flags, families and skin tones.
"""
import argparse
from collections import defaultdict
import hashlib
import json
from pathlib import Path
import re
import urllib.request

from pypinyin import lazy_pinyin

CLDR = "https://raw.githubusercontent.com/unicode-org/cldr-json/49.0.0/cldr-json/"
SOURCES = {
    "current.txt": ("https://www.unicode.org/Public/18.0.0/emoji/emoji-test.txt",
                    "8f3735cda1f92a779d78af67cf86066bb1f07143dc22f2ac29394d9bc57ab21a"),
    "cldr-annotations-full.json": (CLDR + "cldr-annotations-full/annotations/zh/annotations.json",
                                   "7d49968f977021fefe6ceea2613e0313de5ea416d8f3c0a8fe3032c9b7f2ebfb"),
    "cldr-annotations-derived-full.json": (CLDR + "cldr-annotations-derived-full/annotationsDerived/zh/annotations.json",
                                           "1b86f6dd0b295e64efddaf6028151b6c5c95616b8c98c15f5727cff2b2429d48"),
}
GROUP = {"Smileys & Emotion": 1, "People & Body": 2, "Animals & Nature": 4,
         "Food & Drink": 5, "Activities": 6, "Travel & Places": 7, "Objects": 8,
         "Symbols": 9, "Flags": 10}
TONE = re.compile("[🏻-🏿]")
CJK = re.compile("[一-鿿]+")
DIGITS = str.maketrans("0123456789", "零一二三四五六七八九")


def key(g):
    return g.replace("\ufe0f", "")


def spelling(name):
    s = name.replace("#", "井号").replace("*", "星号").replace("18禁", "十八禁").replace("10", "十")
    term = "".join(re.findall("[一-鿿A-Za-z]+", s.translate(DIGITS)))
    code = "".join(lazy_pinyin(term)).lower()
    if not term or not re.fullmatch("[a-z]+", code):
        raise ValueError(name)
    return term, code


def generate(source):
    annotations = {}
    for filename, root in (("cldr-annotations-full.json", "annotations"),
                           ("cldr-annotations-derived-full.json", "annotationsDerived")):
        for e, a in json.loads(source[filename])[root]["annotations"].items():
            annotations[key(e)] = a
    glyphs = {}
    for line in source["current.txt"].splitlines():
        if line.startswith("# group: "):
            group = line.split(": ", 1)[1]
        if line.startswith("# subgroup: "):
            sub = line.split(": ", 1)[1]
        if "; fully-qualified " not in line:
            continue
        g = "".join(chr(int(c, 16)) for c in line.split(";")[0].split())
        if key(g) in glyphs:
            raise ValueError("duplicate glyph")
        cat = 3 if sub in ("heart", "emotion") else GROUP[group]
        glyphs[key(g)] = (g, cat, annotations[key(g)]["tts"][0])
    if len(glyphs) != 3963:
        raise ValueError("unexpected Emoji 18 repertoire")
    plain = {name: g for g, _, name in glyphs.values() if not TONE.search(g)}
    titles, synonyms = defaultdict(list), defaultdict(list)
    catalog = []
    for normalized, (g, cat, name) in glyphs.items():
        base = g
        if TONE.search(g):
            without = TONE.sub("", normalized)
            # Two-person sequences may use a different unmodified representation.
            base = glyphs[without][0] if without in glyphs else plain[name.split(":")[0]]
        term, code = spelling(name)
        catalog.append((cat, g, base, term, code))
        titles[term].append(g)
        if g != base:
            continue
        if name.startswith("旗: "):
            country = name.split(": ")[1]
            titles[country + "国旗"].append(g)
            titles[country + "旗"].append(g)
            if len(country) > 1:
                synonyms[country].append(g)
        for w in annotations[normalized].get("default", []):
            if CJK.fullmatch(w) and len(w) <= 10 and g not in synonyms[w]:
                synonyms[w].append(g)
        if "“" in name:
            for word in re.findall("“([一-鿿]+)”", name):
                synonyms[word].append(g)
    # Generic keywords are deliberately bounded. Full names and explicit variants
    # are never truncated or dropped, including those longer than six characters.
    table = {}
    for w in sorted(set(titles) | set(synonyms)):
        names = titles.get(w, [])
        related = synonyms.get(w, [])
        members = dict.fromkeys(names + (related if len(related) <= 12 else []))
        if members:
            table[w] = list(members)
    return catalog, table


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--cache", required=True, type=Path)
    p.add_argument("--fetch", action="store_true")
    p.add_argument("--out", type=Path, default=Path(__file__).resolve().parents[1] / "emoji")
    a = p.parse_args()
    a.cache.mkdir(parents=True, exist_ok=True)
    sources = {}
    for name, (url, digest) in SOURCES.items():
        path = a.cache / name
        if a.fetch and not path.exists():
            data = urllib.request.urlopen(url, timeout=45).read()
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError(url)
            path.write_bytes(data)
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(path)
        sources[name] = data.decode()
    catalog, table = generate(sources)
    a.out.mkdir(parents=True, exist_ok=True)
    header = "# Unicode Emoji 18.0 / CLDR 49.0.0 zh · Unicode License v3 · android/tools/build_emoji.py\n"
    with (a.out/"emoji-catalog.tsv").open("w", encoding="utf-8", newline="\n") as out:
        out.write(header)
        for row in catalog:
            print(*row, sep="\t", file=out)
    with (a.out/"emoji.tsv").open("w", encoding="utf-8", newline="\n") as out:
        out.write(header)
        for term, entries in table.items():
            print(term, " ".join(entries), sep="\t", file=out)
    # Country names and rare characters are often absent from the text lexicon.
    # Supply independent readings as a second route to the same trigger.
    with (a.out/"emoji-readings.tsv").open("w", encoding="utf-8", newline="\n") as out:
        out.write(header)
        for term in table:
            if len(term) < 2 or not CJK.fullmatch(term):
                continue
            code = spelling(term)[1]
            if len(code) >= 4:
                print(code, term, sep="\t", file=out)
    print(len(catalog), "fully qualified,", len({x[2] for x in catalog}), "base,", len(table), "triggers")


if __name__ == "__main__":
    main()
