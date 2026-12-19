"""Offline adapter for interest data. Work on temporary copies of signed snapshots.

There is no signing or publication path here. Core IDs and all old transitions stay
frozen. When a dictionary is full, sample the *cost* of making room, in a sandbox
that never becomes part of the exports. A delta is not a standalone language pack.
"""
from collections import Counter, defaultdict
import csv
import gzip
import hashlib
import io
from pathlib import Path
import struct
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
LANG = ROOT / "training/languages"
sys.path.insert(0, str(LANG))
import adapt_lexicon as lex
import catalog as manifest
import english_pack
import reading

INDEX = ROOT / "server/words/releases/languages-beta-6"
PUBLIC = ROOT / "server/words/words-signing-pub.pem"
CODES = ("ja", "ko", "es", "fr", "de", "pt", "ru", "en")
EN_PARTS = ("en_words.tsv", "en_bigram.tsv", "labels.tsv", "wordweights", "keyweights", "NOTICE.txt")


def check(ok, problem):
    if not ok:
        raise ValueError(problem)


def read(path):
    with path.open(encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t", quoting=csv.QUOTE_NONE))


def save(path, headers, lines):
    path.parent.mkdir(parents=True, exist_ok=True)
    head = headers.split() if isinstance(headers, str) else headers
    with path.open("w", encoding="utf-8", newline="") as f:
        w = csv.writer(f, delimiter="\t", quoting=csv.QUOTE_NONE, quotechar=None, lineterminator="\n")
        if head:
            w.writerow(head)
        for row in lines:
            check(not head or len(row) == len(head), (path, row))
            w.writerow(row)


def tab(lines):
    return "".join("\t".join(map(str, row)) + "\n" for row in lines).encode()


def split(data):
    return [tuple(row.split("\t")) for row in data.decode().splitlines()]


def key(code, s):
    if code == "ko":
        return reading.two_set(s)  # preserve Shift, including double consonants
    if code == "en":
        return s.lower()
    return reading.keystrokes(code, s)


def initials(code, s):
    if code != "ko":
        return ""
    return "".join(reading.LEAD[(ord(ch) - 0xac00) // 588] for ch in s)


def identity(code, w, r):
    return w.lower(), r if code == "ja" else ""


def load_index():
    # Verify the pinned historical reference, including signatures and content.
    # No network, private key or local user dictionary is needed.
    doc = manifest.verify(INDEX, manifest.public_der(PUBLIC), allow_expired=True)
    return {x["code"]: x for x in manifest.items(doc)}


def unpack(item):
    code = item["code"]
    blob = (INDEX / (item["sha256"] + ".plp")).read_bytes()
    stream = io.BytesIO(gzip.decompress(blob))
    head = stream.read(42 if code == "en" else 9 + len(code))
    names = EN_PARTS if code == "en" else tuple(manifest.PARTS)
    data = {}
    for name in names:
        length, = struct.unpack(">I", stream.read(4))
        data[name] = stream.read(length)
        check(length == len(data[name]), name)
    check(not stream.read(), "archive trailer")
    return blob, head, data


def compose(item, head, parts, temp):
    """Round-trip through the normal format validator, without issuing anything."""
    payload = b"".join(struct.pack(">I", len(v)) + v for v in parts.values())
    data = gzip.compress(head + payload, compresslevel=6, mtime=0)
    check(len(data) <= manifest.LIMIT, item["code"] + " preview exceeds archive cap")
    temp.write_bytes(data)
    info = dict(item, size=len(data), sha256=hashlib.sha256(data).hexdigest())
    manifest.inspect(temp, info)


def candidates(code, entries):
    """Derive headwords and allow only editorial two-word continuations."""
    words, pairs = {}, {}
    for row in entries:
        if row["type"] != "word":
            continue
        w, r = row["term"], row["reading"]
        k = identity(code, w, r)
        v = words.setdefault(k, [w, r, 0, "entry", set()])
        v[2] = max(v[2], int(row["tier"]))
        v[4].add(row["id"])
    if code == "ja":
        combined = {x["id"] for x in entries}
        for row in read(HERE / "ja_pairs.tsv"):
            check(row["id"] in combined, row["id"])
            a, b = row["left"], row["right"]
            check((a, b) not in pairs, (a, b))
            pairs[a, b] = (2, {row["id"]})
        return words, pairs
    for row in entries:
        if row["type"] != "pair":
            continue
        a, b = row["term"].split(" ")
        for w in (a, b):
            r = w.lower()
            k = identity(code, w, r)
            v = words.setdefault(k, [w, r, 1, "member", set()])
            v[4].add(row["id"])
        k = a.lower(), b.lower()
        if k not in pairs:
            pairs[k] = [int(row["tier"]), set()]
        pairs[k][0] = max(pairs[k][0], int(row["tier"]))
        pairs[k][1].add(row["id"])
    return words, pairs


def integer_prior(code, tier, total, ceiling):
    if code == "en":
        return (0, 640, 1300, 2600)[tier]
    ppm = (0, 1.6, 5.2, 9) if code == "ko" else (0, .42, 3.8, 6)
    return max(1, min(ceiling, round(total * ppm[tier] / 1_000_000)))


def reference(code):
    # A curated vocabulary check independent of this batch of interests.
    return {t.word.lower() for t in lex.terms(LANG / "lexicon", code)}


def slots(code, parts, words, needed, protected):
    if not needed:
        return set()
    check(code in lex.CAP, "unexpected need for space")
    used = {int(v.lstrip("@")) for a, b, n in split(parts["pairs.tsv"]) for v in (a, b)}
    protected = protected | {row[0].lower() for row in split(parts["emoji.tsv"])}
    # Exclude capitalized forms and marked orthography, including Russian ё.
    options = []
    for i, (w, r, n) in enumerate(words, 2):
        if i < lex.CORE + 2 or i in used or w.lower() in protected or w != r:
            continue
        if code != "ko" and w != key(code, r):
            continue
        options.append((n, -len(w), -i, i))
    check(len(options) >= needed, (code, "insufficient test-only slots", needed, len(options)))
    return {i for *_, i in sorted(options)[:needed]}


def continuations(code, pairs, before, names, mapping, extras, index, protect=True):
    """Keep every old transition. Log skipped proposals; do not silently truncate."""
    en = code == "en"
    old = set()
    visible = set()
    used = Counter()
    for a, b, n in split(before):
        if not en:
            if not a.startswith("@"):
                continue
            a, b = mapping[int(a[1:])], mapping[int(b)]
        if used[a] < (24 if en else 4):
            visible.add((a, b))
        used[a] += 1
        old.add((a, b))
    reserved = set(used)
    decisions, selected = [], []
    limit = 24 if en else 4
    ordered = sorted(pairs.items(), key=lambda x: (-x[1][0], -len(x[1][1]), x[0]))
    for (a, b), (tier, src) in ordered:
        check(a in index and b in index, (code, a, b))
        left, right = index[a], index[b]
        x, y = names[left], names[right]
        n = ((0, 75, 140, 200) if en else (0, 60, 85, 108))[tier]
        if (x, y) in old:
            mode = "existing" if (x, y) in visible else "outside_window"
        elif x == y:
            mode = "repeat"
        elif used[x] >= limit or (not en and x not in used and len(used) >= 1024):
            mode = "capacity"
        elif protect and x in reserved:
            mode = "reserved"
        else:
            mode = "added"
            used[x] += 1
            old.add((x, y))
            selected.append((left, right, n))
        decisions.append((left, right, n, mode, " ".join(sorted(src))))
    if en:
        rows = [(a, b, int(n)) for a, b, n in split(before)] + selected
        raw = tab(sorted(rows, key=lambda x: -x[2]))
    else:
        raw = tab(lex.remap_pairs(before, mapping, names, selected, extras))
    return raw, selected, decisions


def synthesize(item, entries, work, export, protect=True, *, scale=1.0, calibrated=None):
    """Prepare additive TSV deltas and a non-distributable archive under work/."""
    code, ver = item["code"], item["version"]
    en = code == "en"
    work.mkdir(parents=True, exist_ok=True)
    blob, head, parts = unpack(item)
    (work / "base").write_bytes(blob)
    wf, pf = EN_PARTS[:2] if en else ("words.tsv", "pairs.tsv")
    if en:
        base = [(w, w, int(n)) for w, n in split(parts[wf])]
    else:
        base = lex.parse_words(parts[wf])
    old = {}
    for w, r, n in base:
        old.setdefault(identity(code, w, r), (w, r, n))
    words, pairs = candidates(code, entries)
    total = sum(n for w, r, n in base)
    ceiling = base[lex.CORE - 1][2]
    # Avoid displacing low-ranked homophones at already crowded Japanese
    # readings. Korean exact two-stroke hits currently get a 0.4x multiplier.
    readings = Counter(r for w, r, n in base) if code == "ja" else {}
    short = {key(code, r): int(n * .38) for w, r, n in base
             if code == "ko" and len(key(code, r)) == 2 and n >= 540}
    check(en or (scale == 1 and calibrated is None), "English weights only")
    new, inventory, target = [], [], {}
    for k, (w, r, tier, origin, src) in words.items():
        added = k not in old
        if added:
            n = integer_prior(code, tier, total, ceiling)
            if en:
                n = calibrated[w.lower()] if calibrated is not None else max(1, round(n * scale))
            elif code == "ja" and readings.get(r, 0) >= 4:
                n = 1
            elif code == "ko":
                n = min(n, short.get(key(code, w)[:2], n))
            actual = (w.lower() if en else w, r, n)
            new.append(actual)
        else:
            actual = old[k]
        display, spell, weight = actual
        target[k] = actual
        mode = ("new" if added else "old") + ("_member" if origin == "member" else "")
        inventory.append((w, display, spell, key(code, spell), initials(code, spell),
                          weight, mode, " ".join(sorted(src))))
    protected = reference(code)
    extra = 0 if en else max(0, len(base) + len(new) - lex.LIMIT)
    keep = protected | {k[0] for k in words} | {x.lower() for ab in pairs for x in ab}
    removed = slots(code, parts, base, extra, keep)
    entries_by_id = [(i, row) for i, row in enumerate(base, 2) if i not in removed]
    new.sort(key=lambda x: (-x[2], x[0], x[1]))
    entries_by_id += [(None, row) for row in new]
    entries_by_id.sort(key=lambda pair: -pair[1][2])
    mapping = {0: 0}
    index, names, extras = {}, {}, set()
    ordered = []
    for i, (prior, row) in enumerate(entries_by_id, 2):
        w, r, count = row
        names.setdefault(w, w if en else i)
        index.setdefault(w.lower(), w)
        if prior is None:
            extras.add(i)
        else:
            mapping[prior] = i
        ordered.append(row)
    check(en or ordered[:lex.CORE] == base[:lex.CORE], "changed model IDs")
    check(len(ordered) == len(base) + len(new) - len(removed), "word count")
    check(len(ordered) <= (90000 if en else lex.LIMIT), "preview capacity")
    check(len(removed) == extra and all(i >= 8192 for i in removed), "unsafe preview ID")
    for old_id, new_id in mapping.items():
        check(old_id == 0 or base[old_id - 2] == ordered[new_id - 2], "unexpected remap")
    original_pairs = split(parts[pf])
    parts[pf], linked, plan = continuations(code, pairs, parts[pf], names, mapping, extras, index, protect)
    parts[wf] = tab((w, n) for w, r, n in ordered) if en else tab(ordered)
    parts["NOTICE.txt"] += b"\nLocal interest replay. Temporary vocabulary. Do not distribute.\n"
    if en:
        english_pack.check_text(parts[wf], parts[pf], parts["labels.tsv"], parts["NOTICE.txt"])
    compose(item, head, parts, work / "preview")

    out = export / "delta" / code
    save(out / wf, None, ((w, n) for w, r, n in new) if en else new)
    save(out / ("en_bigram.tsv" if en else "phrases.tsv"), None, linked)
    save(out / "inventory.tsv", "requested display reading keys initials weight status packs", inventory)
    save(out / "transitions.tsv", "left right weight status packs", plan)
    sandbox = export / "qa" / code
    save(sandbox / "temporary_slots.tsv", "old_id term reading weight",
         [(i, *base[i-2]) for i in sorted(removed)])
    queries = [(status, w, r, key(code, r), initials(code, r)) for _, w, r, _, _, _, status, _ in inventory]
    hints = [(status, a, b) for a, b, _, status, _ in plan]
    if en:
        # EnglishEngine loads the first 24 successors for every head. Exercise
        # the old window for all contexts with an eligible proposal.
        touched = {a for a, _, _, status, _ in plan if status in ("added", "reserved")}
        hints.extend(("prior_pairs", a, b) for a, b, _ in original_pairs if a in touched)
    else:
        # Positive context IDs only. @0 serves as an empty-context default.
        hints.extend(("prior_pairs", base[int(a[1:])-2][0], base[int(b)-2][0])
                     for a, b, _ in original_pairs if a.startswith("@") and a != "@0")
    # Separate existing hotwords and ordinary vocabulary. Keep every displaced
    # spelling as a negative control to show why the simulation cannot ship.
    for i, (w, r, n) in enumerate(base, 2):
        if i in removed:
            label = "slot_cost"
        elif w.lower() in protected:
            label = "prior_lexicon"
        elif (i - 2) % 37 == 0 and identity(code, w, r) not in target:
            label = "sample"
        else:
            continue
        queries.append((label, w, r, key(code, r), initials(code, r)))
    save(work / "words", None, queries)
    save(work / "pairs", None, hints)
    spellings = {s for s, _ in old}
    return {
        "code": code, "version": ver, "sha256": item["sha256"],
        "base": len(base), "new": len(new), "members_new": sum(x[6] == "new_member" for x in inventory),
        "new_readings": sum(w.lower() in spellings for w, r, n in new) if code == "ja" else 0,
        "temporary_slots": len(removed), "preview": len(ordered), "probes": len(queries),
        "pairs": dict(Counter(x[3] for x in plan)), "preview_bytes": (work / "preview").stat().st_size,
    }
