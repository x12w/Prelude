#!/usr/bin/env python3
"""Prepare locale additions against a verified PLP1 snapshot and/or English TSVs.

No network, learning records, signatures or publication. Use package.py on out/
and keep english/ (the temporary merged test data) separate from delta/en/.
"""
from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass
import gzip
import hashlib
import io
from pathlib import Path
import re
import struct
import unicodedata

from catalog import PARTS, public_der, verify
from reading import hira, romaji

SOURCE = Path(__file__).with_name("lexicon")
LIMIT = 60_000
CORE = 8190  # PLT2 and PLG1 word models use IDs 0..8191, including pad and unknown.
CAP = {"ko": 23, "de": 2, "es": 1, "fr": 1, "ru": 3}
CODES = ("ja", "ko", "es", "fr", "de", "pt", "ru", "en")
TAGS = {"culture", "ai", "social", "work", "mobile", "typing", "daily", "chat"}
LETTERS = {
    "es": "[a-záéíóúüñ]+", "fr": "[a-zàâäæçéèêëîïôöœùûüÿ]+",
    "pt": "[a-záàãâçéêíóôõúü]+", "de": "[a-zäöüß]+",
    "ko": "[가-힣]+", "ru": "[а-яё]+", "en": "[a-z]+",
    "ja": "[ぁ-ゖァ-ヶー一-龯々A-Z]+",
}


def check(ok, why):
    if not ok:
        raise ValueError(why)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def rows(path, width):
    for n, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line or line.startswith("#"):
            continue
        fields = line.split("\t")
        check(len(fields) == width and all(fields) and unicodedata.normalize("NFC", line) == line
              and all(c == "\t" or c.isprintable() for c in line), f"{path}:{n}: invalid row")
        yield fields


def save(path, records):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes("".join("\t".join(map(str, r)) + "\n" for r in records).encode())


@dataclass(frozen=True)
class Term:
    word: str
    reading: str
    topic: str
    tier: int


def terms(folder, code):
    seen = set()
    for topic, priority, raw in rows(folder / (code + ".tsv"), 3):
        check(topic in TAGS and priority in ("1", "2", "3"), f"bad category {topic} {priority}")
        for form in raw.split(" "):
            word, sep, reading = form.partition(":")
            key = word.lower()
            check(key not in seen, f"{code}: duplicate {word}")
            seen.add(key)
            check(1 <= len(word) <= 32 and re.fullmatch(LETTERS[code], word if code == "ja" else key),
                  f"{code}: untypeable surface {word!r}")
            if code == "ja":
                if not sep:
                    reading = hira(word)
                check(re.fullmatch("[ぁ-ゖー]{1,32}", reading) and romaji(reading),
                      f"missing or invalid reading {form}")
            else:
                check(not sep and (code != "en" or key == word), f"{code}: invalid spelling {form}")
                reading = key
            yield Term(word, reading, topic, int(priority))


def rules(folder, filename, width, code):
    for lang, *fields in rows(folder / filename, width):
        check(lang in CODES, f"unknown language {lang}")
        if lang == code:
            yield fields


def continuations(folder, code):
    seen = set()
    for a, b, n in rules(folder, "phrases.tsv", 4, code):
        key = a.lower(), b.lower()
        check(key not in seen and a != b and 1 <= int(n) <= 200, f"bad continuation {a} {b}")
        seen.add(key)
        yield a, b, int(n)


def unpack(blob, item):
    # catalog.verify has already validated the full header, lengths, model and signature.
    check(hashlib.sha256(blob).hexdigest() == item["sha256"], "changed PLP1 after verification")
    parts = {}
    with gzip.GzipFile(fileobj=io.BytesIO(blob)) as stream:
        stream.read(9 + len(item["code"]))
        for name in PARTS:
            size, = struct.unpack(">I", stream.read(4))
            parts[name] = stream.read(size)
    return parts


def review_file(out, code, candidates, before, after):
    changes = []
    for t in candidates:
        old = before.get(t.word.lower())
        w, r, n = after[t.word.lower()]
        status = "add" if old is None else ("case" if old[0] != w else "known")
        changes.append((code, t.topic, t.tier, t.word, w, r, n, status))
    save(out / "audit" / (code + ".tsv"),
         [("code", "topic", "tier", "requested", "word", "reading", "weight", "status")] + changes)


def parse_words(raw):
    words = []
    last = 1 << 31
    for row in raw.decode().splitlines():
        word, reading, count = row.split("\t")
        check(0 < int(count) <= last, f"bad frequency at {word}")
        last = int(count)
        words.append((word, reading, last))
    check(CORE <= len(words) <= LIMIT, "unsupported vocabulary size")
    return words


def first_spelling(words):
    result = {}
    for row in words:
        result.setdefault(row[0].lower(), row)
    return result


def remap_pairs(raw, mapping, names, phrases, added_ids):
    normal, prompts = [], []
    for row in raw.decode().splitlines():
        x, y, n = row.split("\t")
        a, b = mapping[int(x.lstrip("@"))], mapping[int(y)]
        (prompts if x.startswith("@") else normal).append((a, b, int(n)))
    per_id = Counter(a for a, b, n in normal)
    prior = Counter(a for a, b, n in prompts)
    hints = {(a, b) for a, b, n in prompts}
    for left, right, n in phrases:
        a, b = names[left], names[right]
        check((a, b) not in hints and prior[a] < 4, f"duplicate or full context {left} → {right}")
        hints.add((a, b))
        prior[a] += 1
        prompts.append((a, b, n))
        # The longer-context scorer uses ordinary pairs, not short dialog hints.
        # Give only new left-hand words a backoff. Existing pair counts stay identical.
        if a in added_ids:
            normal.append((a, b, max(1, n // 4)))
            per_id[a] += 1
    check(len(prior) <= 1024 and max(per_id.values()) <= 20 and
          len(normal) + len(prompts) <= 130_000, "pair limits")
    return sorted(normal) + [("@" + str(a), b, n) for a, b, n in prompts]

def adapt_pack(parts, code, folder, out):
    check(parts["words.bin"][:4] in (b"PLT2", b"PLG1"), "requires the 8192-ID model")
    words = parse_words(parts["words.tsv"])
    candidates = list(terms(folder, code))
    phrases = list(continuations(folder, code))
    before = first_spelling(words)
    requested = {t.word.lower() for t in candidates}
    protected = requested | {w.lower() for a, b, _ in phrases for w in (a, b)}
    protected.update(s.split("\t")[0].lower() for s in parts["emoji.tsv"].decode().splitlines())
    referenced = {int(i.lstrip("@")) for l in parts["pairs.tsv"].decode().splitlines()
                  for i in l.split("\t")[:2]}
    # These weights are conservative ranking priors, not measured public frequencies.
    total = sum(row[2] for row in words)
    new = []
    for term in candidates:
        if term.word.lower() in before:
            continue
        rate = ((0, 1.6, 5.2, 9.0) if code == "ko" else (0, .42, 3.8, 6))[term.tier]
        count = max(1, min(words[CORE - 1][2], round(total * rate / 1_000_000)))
        new.append((term.word, term.reading, count))

    retired = {}
    for word, count, sibling in rules(folder, "retire.tsv", 4, code):
        other = before[sibling.lower()]
        check(code in CAP and word not in retired and word.lower() not in protected and
              before[word.lower()][0] == word and before[word.lower()][2] == int(count) <= CAP[code]
              and other[2] >= int(count) * 2 and other[0] == sibling
              and word.lower()[:2] == sibling.lower()[:2], f"unsafe retirement {code} {word}")
        retired[word] = sibling
    check(len(retired) == max(0, len(words) + len(new) - LIMIT), f"{code}: wrong replacement count")

    displays = {}
    for word, display in rules(folder, "display.tsv", 3, code):
        check(word not in displays and word != display and display.lower() == word.lower()
              and before[word.lower()][0] == word and word.lower() in requested, f"display {word}")
        displays[word] = display
    # Never reorder model IDs. Preserve the previous ordering of equal-count entries.
    numbered = []
    for i, row in enumerate(words, 2):
        word, reading, count = row
        if word in retired:
            check(i >= CORE + 2 and i not in referenced, f"protected ID {i} {word}")
            continue
        if word in displays:
            check(i >= CORE + 2, f"cannot edit model spelling {word}")
            row = (displays[word], reading, count)
        numbered.append((i, row))
    numbered += [(None, row) for row in new]
    numbered.sort(key=lambda entry: -entry[1][2])
    ordered = [row for _, row in numbered]
    check(ordered[:CORE] == words[:CORE] and len(ordered) == min(len(words) + len(new), LIMIT),
          f"{code}: broken core or capacity")
    mapping = {0: 0}
    names = {}
    added_ids = set()
    for idx, (old_id, row) in enumerate(numbered, 2):
        names.setdefault(row[0], idx)
        if old_id is None:
            added_ids.add(idx)
        else:
            mapping[old_id] = idx
    check(all(sibling in names for sibling in retired.values()), f"{code}: missing alternate")
    pairs = remap_pairs(parts["pairs.tsv"], mapping, names, phrases, added_ids)
    dest = out / "out" / code / "pack"
    save(dest / "words.tsv", ordered)
    save(dest / "pairs.tsv", pairs)
    for name in PARTS:
        if name not in ("words.tsv", "pairs.tsv"):
            value = parts[name]
            if name == "NOTICE.txt":
                value += (f"\nPrelude {code} · 2026-12-16. Curated additions, display forms and "
                          "continuations. Dictionary tail reselected, pair IDs remapped. "
                          "Keyboard and word model parameters unchanged.\n").encode()
            (dest / name).write_bytes(value)
        check(0 < (dest / name).stat().st_size <= PARTS[name], f"{code}: {name} too large")
    review_file(out, code, candidates, before, first_spelling(ordered))
    return (code, len(candidates), len(words), len(new), len(retired), len(displays), len(ordered),
            len(phrases), len(pairs) - len(phrases) - len(parts["pairs.tsv"].splitlines()))


def english(data, folder, out):
    base = data / "en_words.tsv"
    bigrams = data / "en_bigram.tsv"
    words = [(w, int(n)) for w, n in rows(base, 2)]
    pairs = [(x, y, int(n)) for x, y, n in rows(bigrams, 3)]
    before = {w: (w, w, n) for w, n in words}
    check(len(words) == len(before) and all(n > 0 for _, n in words), "invalid English base")
    candidates = list(terms(folder, "en"))
    added = [(t.word, (0, 640, 1300, 2600)[t.tier]) for t in candidates if t.word not in before]
    added.sort(key=lambda p: (-p[1], p[0]))
    merged = sorted(words + added, key=lambda p: -p[1])
    after = {w: (w, w, n) for w, n in merged}
    extra = list(continuations(folder, "en"))
    old_pairs = {(x, y) for x, y, n in pairs}
    counts = Counter(x for x, y, n in pairs + extra)
    for x, y, n in extra:
        check(x in after and y in after and (x, y) not in old_pairs and counts[x] <= 24,
              f"unknown English term, duplicate or full context {x} {y}")
    extra.sort(key=lambda p: (-p[2], p[0], p[1]))
    delta = out / "delta" / "en"
    save(delta / "en_words.tsv", added)
    save(delta / "en_bigram.tsv", extra)
    (delta / "base.sha256").write_text("".join(f"{sha(f)}  {f.name}\n" for f in (base, bigrams)))
    (delta / "SHA256SUMS").write_text("".join(
        f"{sha(delta / f)}  {f}\n" for f in ("en_words.tsv", "en_bigram.tsv", "base.sha256")))
    save(out / "english" / "en_words.tsv", merged)
    save(out / "english" / "en_bigram.tsv", sorted(pairs + extra, key=lambda p: -p[2]))
    review_file(out, "en", candidates, before, after)
    return ("en", len(candidates), len(words), len(added), 0, 0, len(merged), len(extra), 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out", type=Path)
    parser.add_argument("--source", type=Path, default=SOURCE)
    parser.add_argument("--catalog", type=Path, help="previous signed Beta snapshot")
    parser.add_argument("--pub", type=Path, help="pinned catalog public key")
    parser.add_argument("--english", type=Path, help="directory with the base en_words.tsv and en_bigram.tsv")
    a = parser.parse_args()
    if not (a.english or a.catalog) or bool(a.catalog) != bool(a.pub):
        parser.error("supply --english and/or both --catalog and --pub")
    a.out.mkdir(parents=True, exist_ok=True)
    check(not any(a.out.iterdir()), "choose an empty destination")
    stats = [("code", "reviewed", "base", "added", "retired", "case", "final", "phrases", "extra_pairs")]
    if a.catalog:
        doc = verify(a.catalog, public_der(a.pub), allow_expired=True)
        check(set(x["code"] for x in doc["packs"]) == set(CODES) - {"en"}, "unexpected languages")
        for item in doc["packs"]:
            code = item["code"]
            parts = unpack((a.catalog / (item["sha256"] + ".plp")).read_bytes(), item)
            stats.append(adapt_pack(parts, code, a.source, a.out))
    if a.english:
        stats.append(english(a.english, a.source, a.out))
    save(a.out / "stats.tsv", stats)
    print((a.out / "stats.tsv").read_text(), end="")


if __name__ == "__main__":
    main()
