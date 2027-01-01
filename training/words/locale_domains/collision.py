"""Select conservative prior weights for full-pinyin and T9 collisions.

Train on synthetic packs of collision-prone spellings. Re-evaluate *real* packs
separately. Both tasks use the same offline engine and overlap in targets.
"""
from collections import defaultdict
import csv
from adapter import check, save, ROOT
from library import domain, zh_weight
import qa

LEVELS = (1, 3, 7, 12, 18, 25, 35, 50, 70, 95)
DIGITS = str.maketrans(
    "abcdefghijklmnopqrstuvwxyz", (ROOT / "prediction/t9.txt").read_text("ascii").strip()
)


def keys(py):
    full = py.replace(" ", "")
    return full, full.translate(DIGITS)


def frequent(limit=15000):
    seen, lookup = set(), defaultdict(set)
    with (ROOT / "data/lexicon.tsv").open(encoding="utf-8") as f:
        for r in csv.reader(f, delimiter="\t"):
            w, py = r[:2]
            if w in seen or len(w) < 2:
                continue
            try:
                domain.row(w, py, "1")
            except ValueError:
                continue
            seen.add(w)
            for code in keys(py):
                lookup[code].add(w)
            if len(seen) == limit:
                break
    check(len(seen) == limit, "insufficient controls")
    return lookup


def workset(lib):
    index = frequent()
    candidates = {}
    for r in lib.by_lang["zh"]:
        if r["type"] != "word":
            continue
        w, py = r["term"], r["reading"]
        if any(index[x] - {w} for x in keys(py)):
            check(w not in candidates or candidates[w][0] == py, f"multiple calibration readings {w}")
            candidates[w] = (py, max(zh_weight(r), candidates.get(w, ("", 0))[1]))
    return candidates


def separate(entries):
    # A word from an unrelated pack must not consume the slot of a
    # homophone or of another word on the same nine-key combination.
    by_code = defaultdict(list)
    for w, (py, _) in entries.items():
        by_code[keys(py)[1]].append(w)
    size = max(map(len, by_code.values()))
    parts = [{} for _ in range(size)]
    i = 0
    for group in by_code.values():
        for w in group:
            parts[i][w] = entries[w]
            i = (i + 1) % size
    return parts


def completions(lib, entries):
    """Keep exact-key and longer completions from the same opt-in pack."""
    variants = defaultdict(dict)
    for k, meta in lib.catalog.items():
        if meta["lang"] != "zh":
            continue
        here = {r["term"]: (r["reading"], zh_weight(r)) for r in lib.by_pack[k] if r["type"] == "word"}
        codes = {w: keys(py)[1] for w, (py, _) in here.items()}
        for w in here:
            if w in entries:
                for other, code in codes.items():
                    if w != other and code.startswith(codes[w]):
                        variants[w][other] = here[other]
    return variants


def measure(entries, dest, cache, jobs, neighbors=None, first=None):
    parts, trials = separate(entries), []
    for i, part in enumerate(parts):
        extras = {}
        if neighbors:
            for head in part:
                for w, (py, default) in neighbors[head].items():
                    if w not in part:
                        extras[w] = (py, first[w][1] if w in first else default)
        fixed = [(w, py, n) for w, (py, n) in extras.items()]
        for n in LEVELS:
            data = domain.encode([(w, py, n) for w, (py, _) in part.items()] + fixed, 1)
            name = "prefix" if neighbors else "single"
            k = f"{name}-{i}-{n}"
            (dest / (k + ".tsv")).write_bytes(data)
            trials.append(dict(id=k, words=len(part)+len(fixed), file=k+".tsv", sha256=domain.digest(data)))
    folder, _ = qa.batch(trials, dest, cache, 0, 15000, jobs)
    options = defaultdict(list)
    for j, rec in enumerate(trials):
        part = parts[j // len(LEVELS)]
        n = LEVELS[j % len(LEVELS)]
        before, after = defaultdict(dict), defaultdict(dict)
        risk = defaultdict(lambda: [0, 0])
        for role, mode, w, code, old, new, _, _ in qa.result(folder / rec["cache"], rec):
            if role == "target":
                before[w][mode], after[w][mode] = old, new
            if role == "rival":
                risk[code][0] += int(old == 1 and new != 1)
                risk[code][1] += int(old > 0 and new == 0)
        for w, (py, start) in part.items():
            ranks = after[w]
            check(len(ranks) == 4, w)
            f, t = keys(py)
            a, b = risk[f], risk[t]
            # Keep existing completions. Give priority to full spelling and
            # avoid trading an ordinary top-five word for a new T9 variant.
            dropped = sum(before[w][m] > 0 and not ranks[m] for m in ("full", "t9"))
            lost_top = sum(before[w][m] == 1 and ranks[m] != 1 for m in ("full", "t9"))
            loss = (100 * (not ranks["full"]) + 20 * (not ranks["t9"])
                    + 120 * dropped + 5 * lost_top
                    + 42 * a[1] + 26 * b[1] + 6 * a[0] + 4 * b[0]
                    + 2 * (not ranks["mixed"]) + 2 * (not ranks["initial"])
                    + 3 * (ranks["full"] > 3) + (ranks["t9"] > 3))
            cost = loss + 0.1 * (n > start) + 0.1 * (n > 35)
            options[w].append((cost, n, *a, *b, ranks["full"], ranks["t9"]))
    return {w: min(options[w]) for w in entries}


def prefix_limits(lib, weights):
    """Avoid placing longer completions before a family of exact spellings.

    Only cap words without their own collision trial. The cap applies inside
    the affected pack. Check complete input for all words in the final replay.
    """
    for k, meta in lib.catalog.items():
        if meta["lang"] != "zh":
            continue
        forms = defaultdict(list)
        rows = [r for r in lib.by_pack[k] if r["type"] == "word"]
        for r in rows:
            forms[r["reading"]].append(r["term"])
        crowded = {p: names for p, names in forms.items() if len(names) >= 3 and
                   all(w in weights for w in names)}
        for r in rows:
            w = r["term"]
            if w in weights:
                continue
            eligible = [p for p in crowded if r["reading"].startswith(p + " ")]
            if eligible:
                p = min(eligible, key=lambda s: min(weights[t] for t in crowded[s]))
                limit = min(weights[t] for t in crowded[p])
                if limit < zh_weight(r):
                    yield (k, w, zh_weight(r), limit, p, " ".join(crowded[p]))


def tune(lib, dest, cache, jobs, audit):
    dest.mkdir()
    cache.mkdir(parents=True, exist_ok=True)
    entries = workset(lib)
    check(entries, "empty calibration")
    chosen = measure(entries, dest, cache, jobs)
    neighbors = completions(lib, entries)
    if neighbors:
        smaller = {w: val for w, val in entries.items() if w in neighbors}
        chosen.update(measure(smaller, dest, cache, jobs, neighbors, chosen))
    def rows():
        for w, rec in chosen.items():
            same = sum(keys(py)[1] == keys(entries[w][0])[1] for py, _ in neighbors.get(w, {}).values())
            yield (w, *entries[w], *rec[1:], len(neighbors.get(w, {})) - same, same)

    save(audit, "term reading default chosen lost1_full lost5_full lost1_t9 lost5_t9 full_rank t9_rank longer same_key",
         rows())
    weights = {w: rec[1] for w, rec in chosen.items()}
    caps = list(prefix_limits(lib, weights))
    save(audit.with_name("prefix_limits.tsv"), "pack word initial chosen reading variants", caps)
    weights.update({(k, w): value for k, w, _, value, _, _ in caps})
    return weights
