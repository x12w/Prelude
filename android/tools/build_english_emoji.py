#!/usr/bin/env python3
"""Build exact English triggers for the bundled Emoji 18 repertoire.
python3 android/tools/build_english_emoji.py --cache /tmp/emoji --fetch --out android/emoji
"""
import argparse
from collections import defaultdict
from hashlib import sha256
import json
from pathlib import Path
import re
import unicodedata
from urllib.request import urlopen

BASE = "https://raw.githubusercontent.com/unicode-org/cldr-json/49.0.0/cldr-json/"
SOURCES = (
    ("annotations", "cldr-annotations-full", "6b6b6e0e5f211bc31cf3fa39f385d80dea6cd19ee19bbc6db9071fce3ae5d360"),
    ("annotationsDerived", "cldr-annotations-derived-full", "7aad034f689cb6553f8d7366bfee8c4ea2818c7776907bc5118aab575223dea3"),
)
# Prioritize common chat senses, then exact names, then other CLDR keywords.
COMMON = """
👋 hi hey hello wave bye goodbye cya
❤️ love heart ily luv
😂 lol lmao laugh laughing haha hahaha hehe tears
🤣 rofl lol lmao haha hahaha
😊 smile smiling happy blush
😆 hehe haha
🥰 love adore hugs
😍 love crush hearteyes
😘 kiss kisses xoxo
🤗 hug hugs hugging
🙏 thanks thankyou thx please pray praying
👍 yes like good great nice ok okay thumbsup approved
👌 ok okay perfect
👎 no dislike thumbsdown
👏 clap applause bravo
💪 strong strength flex
🎉 congrats congratulations yay party celebrate celebration
㊗️ congrats congratulations
🥳 party birthday yay
🎂 cake birthday hbd happybirthday
😎 cool sunglasses
😅 sweat oops
😢 sad cry crying
😭 sob cry crying
🥺 please pleading
🙄 eyeroll
😉 wink
😱 scream omg
😮 wow surprise
🤔 think thinking hmm
😠 angry mad
😴 sleep sleepy sleeping goodnight night
💤 sleep zzz
🔥 fire hot lit
💯 hundred perfect
✨ sparkle sparkles
🌟 star
✅ check done correct yes
❌ wrong cross no
🐖 pig hog pork piggy
🐷 pig piggy piglet
🐱 cat kitty kitten
🐶 dog doggy puppy
🐰 rabbit bunny
🐼 panda
☕ coffee cafe
🍻 cheers beers
🍕 pizza
🌹 rose
🌈 rainbow
☀️ sun sunny morning
🌙 moon night
💔 heartbreak brokenheart
🚀 rocket launch
💻 laptop computer
📱 phone mobile
🎵 music song
⚽ soccer football
"""
# Avoid stealing slots from common function words and half-typed prefixes.
STOP = set("a an and are at be but by for from had has have her him his how if in is it its "
           "let me my of on or our she so that the their them then there they this to too us "
           "was we were what when where which who why will with would you your".split())


def build(cache, fetch, catalog):
    bases = {}
    for row in catalog.read_text(encoding="utf-8").splitlines():
        if not row or row.startswith("#"):
            continue
        _, glyph, base, *_ = row.split("\t")
        if base == glyph:
            bases[glyph.replace("\ufe0f", "")] = glyph

    table = defaultdict(dict)

    def add(label, glyph, direct=False):
        label = unicodedata.normalize("NFD", label).lower()
        key = re.sub("[^a-z]", "", label)
        if 2 <= len(key) <= 40 and key not in STOP and (direct or len(key) >= 3):
            table[key][glyph] = None

    for row in COMMON.strip().splitlines():
        glyph, *aliases = row.split()
        if glyph != bases[glyph.replace("\ufe0f", "")]:
            raise ValueError(glyph)
        for label in aliases:
            add(label, glyph, True)
    entries = {}
    for table_name, folder, digest in SOURCES:
        file = cache / f"en-{table_name}.json"
        if not file.is_file() and fetch:
            data = urlopen(f"{BASE}{folder}/{table_name}/en/annotations.json", timeout=60).read()
            if sha256(data).hexdigest() != digest:
                raise ValueError(file)
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(data)
        data = file.read_bytes()
        if sha256(data).hexdigest() != digest:
            raise ValueError(file)
        for emoji, labels in json.loads(data)[table_name]["annotations"].items():
            glyph = bases.get(emoji.replace("\ufe0f", ""))
            if glyph:
                entries[glyph] = labels
    for name in ("tts", "default"):
        for glyph, labels in entries.items():
            for label in labels.get(name, []):
                add(label, glyph)
                if name == "tts" and label.startswith("flag: "):
                    add(label[6:], glyph)
    if len(table) < 3000 or len(entries) != len(bases):
        raise ValueError(f"unexpected coverage: {len(table)}, {len(entries)}/{len(bases)}")
    return {key: list(glyphs)[:48] for key, glyphs in sorted(table.items())}


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--cache", required=True, type=Path)
    p.add_argument("--fetch", action="store_true")
    p.add_argument("--out", required=True, type=Path)
    args = p.parse_args()
    catalog = Path(__file__).resolve().parents[1] / "emoji/emoji-catalog.tsv"
    table = build(args.cache, args.fetch, catalog)
    args.out.mkdir(parents=True, exist_ok=True)
    with (args.out / "emoji-en.tsv").open("w", encoding="utf-8", newline="\n") as file:
        file.write("# Unicode Emoji 18.0 / CLDR 49.0.0 en · Unicode License v3 · android/tools/build_english_emoji.py\n")
        for key, values in table.items():
            file.write(key + "\t" + " ".join(values) + "\n")
    print(f"{len(table)} English triggers, {len(set().union(*table.values()))} distinct emoji")


if __name__ == "__main__":
    main()
