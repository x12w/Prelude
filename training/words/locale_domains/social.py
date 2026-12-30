"""Validate the dated social index against both interest catalogs and export offline TSVs."""
import argparse
from collections import Counter, defaultdict
import csv
from datetime import date
import json
from pathlib import Path
import re
import tempfile
from unicodedata import normalize

from adapter import HERE, check, save
from library import LANG, TYPES, SNAPSHOT, Library, checked_site, domain, effective_zh_weight
import locale_feed

FOLDER = HERE / "social"
HEADERS = {
    "segments": "segment pack locale category title zh usage",
    "items": "segment term kind",
    "reuse": "segment term owners kind scene note url",
    "events": "date event subject segment term note url",
    "recent": "segment term observed url basis",
    "uses": "segment term observed url basis position context",
    "compare": "scene a first b second note",
    "continuations": "segment prefix target",
    "dialogues": "segment term cue reply note",
    "reuse_dialogues": "segment term cue reply note",
    "shortcuts": "segment term key",
    "collection_keys": "term key",
    "collection_notes": "term note url",
}
KINDS = {"网文术语", "日常口语", "圈内行话", "缩写", "梗与流行语", "俚语"}
UNSAFE = re.compile(r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff]")
INDEX = ("语言 地区 主题ID 包ID 主题 类型 词条 场景 释义 词形 读音或拼写 中文权重 "
         "用法场景 常见对象 提示 例证年份 位置1 匹配1 出处1 位置2 匹配2 出处2 "
         "例证日期 取时依据 位置3 匹配3 出处3 例证语境").split()


def read_table(name, folder):
    fields = HEADERS[name].split()
    with (folder / (name + ".tsv")).open(encoding="utf-8", newline="") as f:
        rows = csv.reader(f, delimiter="\t", quoting=csv.QUOTE_NONE)
        check(next(rows, None) == fields, name + " header")
        for n, cells in enumerate(rows, 2):
            check(len(cells) == len(fields) and all(
                s and s.strip() == s and "  " not in s and not UNSAFE.search(s) and s[0] not in "-=+@"
                and normalize("NFC", s) == s for s in cells), (name, n))
            yield dict(zip(fields, cells))


def check_date(value, annual=False):
    """Keep year-only evidence at its original precision."""
    if annual and value in {"2025", "2026"}:
        return
    check(len(value) == 10 and "2025-01-01" <= value <= SNAPSHOT
          and date.fromisoformat(value).isoformat() == value, ("bad observation date", value))


def identity(text):
    """Compare written forms within a language, keeping accents and different scripts."""
    return "".join(ch for ch in normalize("NFKC", text).casefold() if ch.isalnum())


def unique(rows, fields):
    result = {}
    for row in rows:
        key = tuple(row[k] for k in fields.split())
        check(key not in result, ("duplicate", key))
        result[key] = row
    return result


class Social:
    def __init__(self, base=None, lib=None, folder=FOLDER):
        self.base = base if base is not None else domain.Lexicons()
        self.lib = lib if lib is not None else Library()
        self.weights = locale_feed.weights(self.lib)
        tables = {name: list(read_table(name, folder)) for name in HEADERS}
        self.segments = {r["segment"]: r for r in tables["segments"]}
        check(len(self.segments) == len(tables["segments"]) ==
              len({r["pack"] for r in self.segments.values()}), "duplicate segment or pack")
        for k, r in self.segments.items():
            pack = r["pack"]
            check(domain.SLUG.fullmatch(k) and (pack in self.base.catalog) != (pack in self.lib.catalog),
                  ("missing or ambiguous pack", k, pack))
            expected = "zh-Hans-CN" if pack in self.base.catalog else self.lib.catalog[pack]["locale"]
            check(expected == r["locale"], ("wrong locale", k))
        self.base_rows = {}
        for pack, terms in self.base.entries.items():
            for w, spelling, weight in terms:
                self.base_rows[pack, w] = ("word", spelling, weight, self.base.meta[pack, w][0])
            for w, scene, _ in self.base.extras.get(pack, []):
                self.base_rows[pack, w] = ("phrase" if " " in w else "form", "", "", scene)

        # Older packs can legitimately share a term. New entries must not repeat one of
        # those spellings, even when the other pack belongs to another regional variant.
        owners = defaultdict(set)
        self.forms = defaultdict(list)
        for source in (self.base_rows, self.lib.terms):
            for pack, w in source:
                lang = "zh" if pack in self.base.catalog else self.lib.catalog[pack]["lang"]
                owners[lang, identity(w)].add((pack, w))
                self.forms[lang, w.lower()].append((pack, w))
        self.items = unique(tables["items"], "segment term")
        self.reuse = unique(tables["reuse"], "segment term")
        self.events = tables["events"]
        self.sections = [*self.base.bundles["novel-all"]["members"], "zh-snovel"]
        self.recent = unique(tables["recent"], "segment term")
        check({i for i, _ in self.items} == self.segments.keys(), "segment coverage")
        for (k, w), r in self.items.items():
            lang, pack = self.location(k)
            check(identity(w) and owners[lang, identity(w)] == {(pack, w)}, ("repeat", lang, w))
            entry = self.entry(pack, w)
            check(r["kind"] in KINDS and entry["note"] and 1 <= len(entry["refs"]) <= 2,
                  ("missing gloss or source", k, w))
            for _, _, url in entry["refs"]:
                checked_site(url)
        for (k, w), r in self.reuse.items():
            lang, _ = self.location(k)
            check(r["kind"] in KINDS and (k, w) not in self.items and
                  r["owners"].split() == sorted({p for p, _ in self.forms[lang, w.lower()]}),
                  ("missing or repeated owner", k, w))
            checked_site(r["url"])
        for (k, w), r in self.recent.items():
            check_date(r["observed"], annual=True)
            check((k, w) in self.items and
                  r["url"] in {url for _, _, url in self.entry(self.location(k)[1], w)["refs"]},
                  ("detached example", k, w))
        # A separate usage may illustrate a more recent context than the
        # catalog references. Keep the catalog sources intact for comparison.
        self.uses = unique(tables["uses"], "segment term")
        for key, r in self.uses.items():
            check_date(r["observed"])
            check(key in self.items and r["observed"].startswith("2026-")
                  and r["position"] in {"标题", "正文", "评论"} and 10 <= len(r["context"]) <= 90
                  and r["url"].startswith("https://"), ("bad usage example", key))
            checked_site(r["url"])
        self.cross_year = {k: r for k, r in self.recent.items()
                           if k in self.uses and r["observed"].startswith("2025")}
        check(all(row["url"] != self.uses[key]["url"] for key, row in self.cross_year.items()),
              "two-year evidence requires separate links")
        self.recent.update(self.uses)
        unique(self.events, "date subject")
        for r in self.events:
            check(date.fromisoformat(r["date"]) <= date.fromisoformat(SNAPSHOT)
                  and (r["segment"], r["term"]) in self.items, ("event", r["subject"]))
            checked_site(r["url"])

        # Select both sides from the actual inventories. A regional spelling can be
        # shared, but we still need one precise pack and one citation on each side.
        by_pack = {s["pack"]: k for k, s in self.segments.items()}
        self.comparisons = []
        seen = set()
        for source, extra in ((self.lib.contrasts, False), (tables["compare"], True)):
            for row in source:
                left = (row["a"] if extra else by_pack.get(row["a"]), row["first"])
                right = (row["b"] if extra else by_pack.get(row["b"]), row["second"])
                if not extra and (left not in self.items or right not in self.items):
                    continue
                pair = frozenset((left, right))
                check(len(pair) == 2 and pair not in seen and pair <= self.items.keys(),
                      ("invalid comparison", left, right))
                self.comparisons.append((row["scene" if extra else "theme"], left, right, row["note"]))
                seen.add(pair)
        # The public link attests to the spelling. The two turns are written
        # specifically for this release, never attributed to the source author.
        self.dialogues = unique(tables["dialogues"], "segment term")
        self.reuse_dialogues = unique(tables["reuse_dialogues"], "segment term")
        check({k for k, _ in self.dialogues} == self.segments.keys()
              and self.dialogues.keys() <= self.items.keys(), "dialogue coverage")
        check(self.reuse_dialogues.keys() == self.reuse.keys(), "reuse dialogue coverage")
        turns = set()
        for (k, w), row in {**self.dialogues, **self.reuse_dialogues}.items():
            cue, reply = row["cue"], row["reply"]
            pair = identity(cue), identity(reply)
            check(pair not in turns, ("duplicate dialogue", k, w))
            turns.add(pair)
            check(identity(w) not in identity(cue)
                  and reply.count(w) == 1 and identity(reply).count(identity(w)) == 1
                  and identity(reply) != identity(w)
                  and max(len(v) for v in row.values()) <= 90,
                  ("dialogue target", k, w))
        self.continuations = []
        unique(tables["continuations"], "prefix target")
        for row in tables["continuations"]:
            k, start, end = row["segment"], row["prefix"], row["target"]
            w = start + end
            lang, pack = self.location(k)
            check(lang == "zh" and (k, w) in self.items, ("detached split", k, start, end))
            r = self.entry(pack, w)
            syl = r["reading"].split()
            check(r["type"] == "word" and len(syl) == len(w), ("syllable mismatch", k, w))
            self.continuations.append((pack, start, end, w, " ".join(syl[:len(start)]),
                                       " ".join(syl[len(start):]), r["refs"][0][2], r["scene"], r["note"]))
        self.shortcuts = self.prepare_shortcuts(tables["shortcuts"])
        self.collections = list(self.chinese_collections())
        self.collection_keys, self.collection_notes = self.complete_shortcuts(tables)

    def location(self, segment):
        check(segment in self.segments, ("unknown segment", segment))
        r = self.segments[segment]
        return r["locale"].split("-")[0], r["pack"]

    def entry(self, pack, w):
        key = pack, w
        if pack in self.base.catalog:
            kind, reading, weight, scene = self.base_rows[key]
            refs = [(pos, how, self.base.sources[sid][3])
                    for sid, pos, how in self.base.evidence.get(key, [])]
            return dict(type=kind, term=w, reading=reading, weight=weight, scene=scene,
                        note=self.base.notes.get(key, ""), refs=refs)
        r = self.lib.terms[key]
        weight = effective_zh_weight(r, self.weights) if pack.startswith("zh-") and r["type"] == "word" else ""
        refs = [(x["position"], x["match"], self.lib.src[x["source"]]["url"])
                for x in self.lib.examples.get(key, [])]
        return dict(r, weight=weight, refs=refs)

    def record(self, segment, term):
        s = self.segments[segment]
        pack = s["pack"]
        r = self.entry(pack, term)
        usage = self.lib.usage.get((pack, term), {})
        recent = self.recent.get((segment, term), {})
        links = list(r["refs"])
        if "context" in recent:
            links = [(recent["position"], "原样", recent["url"])] + [
                link for link in links if link[2] != recent["url"]]
        if recent:
            links.sort(key=lambda x: x[2] != recent["url"])
        proof = [v for link in links for v in link] + [""] * (3 * (3 - len(links)))
        observed = recent.get("observed", "")
        row = [LANG[self.location(segment)[0]], s["locale"], segment, pack, s["zh"],
               self.items[segment, term]["kind"], term, r["scene"], r["note"], TYPES[r["type"]],
               r["reading"], r["weight"], usage.get("activity", ""), usage.get("audience", ""),
               usage.get("guidance", ""), observed[:4], *proof[:6]]
        return row + [observed if len(observed) == 10 else "", recent.get("basis", ""),
                      *proof[6:], recent.get("context", "")]

    def novel(self):
        """The optional import includes direct terms first, then one row per shared word."""
        glossary, words = {}, {}
        for source in (self.base_rows, self.lib.terms):
            for pack, w in source:
                if pack not in self.sections:
                    continue
                r = self.entry(pack, w)
                check(r["note"] and r["refs"] and identity(w) not in glossary, ("web fiction", pack, w))
                glossary[identity(w)] = (w, self.segments[pack]["zh"], r["scene"], r["note"],
                                         r["reading"], r["weight"], "分包", pack, r["refs"][0][2])
                if r["type"] == "word":
                    words[w] = w, r["reading"], r["weight"]
        core = list(words.values())
        for (k, w), r in self.reuse.items():
            if k not in self.sections or identity(w) in glossary:
                continue
            choices = [self.entry(*key) for key in self.forms["zh", w.lower()]]
            options = [a for a in choices if a["type"] == "word"]
            check(len({a["reading"] for a in options}) <= 1, ("check reading", w))
            picked = max(options, key=lambda a: a["weight"]) if options else choices[0]
            glossary[identity(w)] = (w, self.segments[k]["zh"], r["scene"], r["note"],
                                     picked["reading"], picked["weight"], "借用原词", r["owners"], r["url"])
            if options:
                words[w] = w, picked["reading"], picked["weight"]
        return core, list(words.values()), list(glossary.values())

    def comparison_rows(self, novel_only=False):
        for scene, left, right, note in self.comparisons:
            if novel_only and left[0] not in self.sections and right[0] not in self.sections:
                continue
            result = [scene]
            for k, w in (left, right):
                s = self.segments[k]
                result += [s["locale"], k, s["zh"], w, self.entry(s["pack"], w)["refs"][0][2]]
            yield result + [note]

    def dialogue_rows(self, novel_only=False):
        for (k, w), row in self.dialogues.items():
            if novel_only and k not in self.sections:
                continue
            s = self.segments[k]
            yield (s["locale"], k, s["pack"], s["zh"], self.items[k, w]["kind"], w, row["cue"],
                   row["reply"], row["note"], self.entry(s["pack"], w)["refs"][0][2])

    def prepare_shortcuts(self, rows):
        """Pin abbreviations across exports. Do not derive them again as packs grow."""
        japanese = {(r["id"], r["form"]) for r in self.lib.ja_examples}
        required = set()
        for k, w in self.items:
            _, pack = self.location(k)
            if self.entry(pack, w)["type"] != "word" or (pack, w) in japanese:
                required.add((k, w))
        by_title = {self.segments[k]["zh"]: k for k in self.sections}
        self.novel_forms = {}
        for r in self.novel()[2]:
            if not r[4]:
                key = by_title[r[1]], r[0]
                self.novel_forms[key] = r
                required.add(key)
        keys = set()
        result = {}
        for (k, w), r in unique(rows, "segment term").items():
            code = self.location(k)[0]
            method = "pinyin" if code == "zh" else code
            key = r["key"]
            normalized = method, key.lower()
            check(re.fullmatch(r"zz[a-zA-Z]{1,62}", key) and normalized not in keys
                  and (code == "ko" or key == key.lower()) and len(w.encode()) <= 256,
                  ("shortcut collision or invalid key", method, key, w))
            keys.add(normalized)
            result[k, w] = method, key
        check(result.keys() == required, ("shortcut coverage", sorted(required ^ result.keys())[:3]))
        return result

    def write_shortcuts(self, work, records):
        book, all_rows = [], []
        by_method = defaultdict(list)
        for (k, w), (method, key) in self.shortcuts.items():
            section = self.segments[k]
            if (k, w) in records:
                r = records[k, w]
                note, url = r[8], r[18]
            else:
                r = self.novel_forms[k, w]
                note, url = r[3], r[8]
            line = (method, key, w, section["locale"], k, section["zh"], note, url)
            all_rows.append(line)
            by_method[method].append(line[:3])
            if (k, w) in self.novel_forms:
                book.append(line)
        for method, data in by_method.items():
            save(work / "桌面短语" / (method + ".tsv"), [], sorted(data))
        for dest, data, path in [(work, all_rows, "桌面短语/全部.tsv"), (work / "中文网文", book, "桌面短语.tsv")]:
            save(dest / "桌面简码对照.tsv", "输入方式 简码 词条 地区 主题ID 圈子 释义 出处", sorted(data))
            save(dest / path, [], (r[:3] for r in sorted(data)))

    def grouped_entries(self, records):
        groups = {}
        for source, added in [(self.items, True), (self.reuse, False)]:
            for (k, word), r in source.items():
                lang, pack = self.location(k)
                s = self.segments[k]
                key = word.casefold()
                group = groups.setdefault((lang, key), dict(lang=lang, key=key, new_to_interest=False, entries=[]))
                item = dict(text=word, segment=k, pack=pack, locale=s["locale"], pack_name=s["zh"],
                            category=s["category"], kind=r["kind"])
                if added:
                    data = records[k, word]
                    group["new_to_interest"] = True
                    item.update(change="added", scene=data[7], gloss_zh=data[8], type=data[9], reading=data[10],
                                weight=data[11] or None, urls=[data[i] for i in (18, 21, 26) if data[i]])
                else:
                    item.update(change="reuse", scene=r["scene"], gloss_zh=r["note"],
                                owners=r["owners"].split(), urls=[r["url"]])
                group["entries"].append(item)
        for key in sorted(groups):
            yield groups[key]

    def examples(self, novel_only=False):
        for row in self.dialogue_rows(novel_only):
            locale, segment, pack, _, kind, word, cue, reply, usage, url = row
            left, right = reply.split(word)
            data = self.entry(pack, word)
            yield dict(locale=locale, segment=segment, pack=pack, kind=kind, cue=cue, prefix=left,
                       target=word, suffix=right, reading=data["reading"], type=data["type"],
                       usage_zh=usage, authored=True, spelling_url=url)

    def context_examples(self, novel_only=False):
        """Separate the setting of an example from the packs that actually provide the word."""
        for added, source in ((True, self.dialogues), (False, self.reuse_dialogues)):
            for (k, w), row in source.items():
                if novel_only and k not in self.sections:
                    continue
                lang, pack = self.location(k)
                if added:
                    kind = self.items[k, w]["kind"]
                    entry = self.entry(pack, w)
                    gloss, link = entry["note"], entry["refs"][0][2]
                else:
                    reuse = self.reuse[k, w]
                    kind, gloss, link = reuse["kind"], reuse["note"], reuse["url"]
                forms = []
                for owner, text in sorted(self.forms[lang, w.lower()]):
                    data = self.entry(owner, text)
                    forms.append(dict(pack=owner, text=text, reading=data["reading"], type=data["type"]))
                left, right = row["reply"].split(w)
                yield dict(locale=self.segments[k]["locale"], segment=k, context_pack=pack,
                           change="added" if added else "reuse", owners=sorted({r["pack"] for r in forms}),
                           owner_forms=forms, kind=kind, cue=row["cue"], prefix=left, target=w, suffix=right,
                           usage_zh=row["note"], gloss_zh=gloss, authored=True, spelling_url=link)

    def write_context_examples(self, folder, novel_only=False):
        examples = list(self.context_examples(novel_only))
        extra = [r for r in examples if r["change"] == "reuse"]
        save(folder / "复用词对话用例.tsv",
             "地区 主题ID 场景包ID 词形所在包 主题 类型 目标词 原创上句 原创回复 用法说明 词形出处",
             ((r["locale"], r["segment"], r["context_pack"], " ".join(r["owners"]),
               self.segments[r["segment"]]["zh"], r["kind"], r["target"], r["cue"],
               r["prefix"] + r["target"] + r["suffix"], r["usage_zh"], r["spelling_url"]) for r in extra))
        self.write_jsonl(folder / "复用词对话用例.jsonl", extra)
        self.write_jsonl(folder / "中文对话合集.jsonl", (r for r in examples if r["locale"] == "zh-Hans-CN"))
        if not novel_only:
            self.write_jsonl(folder / "九语对话合集.jsonl", examples)

    def write_language_guides(self, root, groups):
        """Keep every sense searchable in its language without changing import counts."""
        by_language = defaultdict(list)
        summary = defaultdict(Counter)
        for group in groups:
            code = group["lang"]
            for item in group["entries"]:
                key = item["segment"], item["text"]
                added = item["change"] == "added"
                example = (self.dialogues if added else self.reuse_dialogues).get(key, {})
                owners = [item["pack"]] if added else item["owners"]
                by_language[code].append((
                    item["locale"], item["segment"], item["pack"], item["pack_name"],
                    "新增" if added else "复用", item["text"], item["kind"], item["scene"],
                    item["gloss_zh"], " ".join(owners), item["urls"][0],
                    example.get("cue", ""), example.get("reply", ""), example.get("note", "")))
                totals = summary[code]
                totals["added" if added else "reuse"] += 1
                totals["example"] += bool(example)
                if added:
                    totals[item["kind"]] += 1
        kinds = ["日常口语", "俚语", "缩写", "梗与流行语", "圈内行话", "网文术语"]
        check(set(kinds) == KINDS, "missing category in language overview")
        overview = []
        for code, name in LANG.items():
            data, totals = by_language[code], summary[code]
            path = "按语言含复用/" + code + ".tsv"
            save(root / path, "地区 主题ID 场景包ID 主题 收录方式 词条 类型 场景 释义 词形所在包 词形出处 原创上句 原创回复 用法说明",
                 data)
            overview.append((code, name, len({r[0] for r in data}), len({r[1] for r in data}),
                             totals["added"], totals["reuse"], totals["example"],
                             *(totals[kind] for kind in kinds), path))
        save(root / "语言概览.tsv", "语言代码 语言 地区标识数 主题数 新增 复用 原创对话".split() +
             ["新增" + kind for kind in kinds] + ["文件"], overview)

    def write_locales(self, root, records):
        by_locale = defaultdict(list)
        uses = Counter(self.segments[k]["locale"] for k, _ in self.reuse)
        for row in records.values():
            by_locale[row[1]].append(row)
        summary = []
        for locale, entries in sorted(by_locale.items()):
            save(root / "按地区" / (locale + ".tsv"), INDEX, entries)
            summary.append((locale, entries[0][0], len({r[2] for r in entries}), len(entries), uses[locale],
                            sum(bool(r[22]) for r in entries), sum(r[22].startswith("2026-") for r in entries),
                            sum(bool(r[-1]) for r in entries)))
        save(root / "地区目录.tsv", "语言或地区标识 语言 主题数 新增 复用 按日可查 2026年按日可查 附语境", summary)

    @staticmethod
    def write_jsonl(path, data):
        with path.open("w", encoding="utf-8", newline="\n") as f:
            for row in data:
                f.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")

    def chinese_collections(self):
        """Include older words of the selected packs and borrow only explicitly tagged senses."""
        topics = {k: s["pack"] for k, s in self.segments.items() if self.location(k)[0] == "zh"}
        presets = {
            "聊天与接梗": ["net-reaction", "remix-memes", "life-rhythm", "zh-xtalk"],
            "火影手游": ["naruto", "naruto-daily", "naruto-nicks", "naruto-duel", "naruto-memes",
                       "zh-naruto-arena", "zh-naruto-lab", "zh-naruto-echo"],
        }
        all_packs = list(dict.fromkeys([*topics.values(), *presets["火影手游"]]))
        words, forms = defaultdict(list), defaultdict(dict)
        for source in (self.base_rows, self.lib.terms):
            for pack, word in source:
                if pack not in all_packs:
                    continue
                data = self.entry(pack, word)
                if data["type"] == "word":
                    words[pack].append((word, data["reading"], data["weight"]))
                else:
                    url = data["refs"][0][2] if data["refs"] else ""
                    forms[pack][word] = (pack, word, pack, data["scene"], data["note"], url)
        borrowed = defaultdict(list)
        for (k, word), sense in self.reuse.items():
            if k not in topics:
                continue
            pack = topics[k]
            options = [self.entry(p, w) for p, w in self.forms["zh", word.lower()]]
            readings = [r for r in options if r["type"] == "word"]
            if readings:
                check(len({r["reading"] for r in readings}) == 1, ("ambiguous borrowed reading", k, word))
                best = max(readings, key=lambda r: r["weight"])
                borrowed[pack].append((word, best["reading"], best["weight"]))
            else:
                forms[pack][word] = (pack, word, sense["owners"], sense["scene"], sense["note"], sense["url"])

        def result(packs):
            inputs = [words[p] for p in packs] + [borrowed[p] for p in packs]
            return domain.parse(domain.combine(inputs))[1]

        for k, pack in topics.items():
            check(words[pack], ("empty topic", k))
            yield k, self.segments[k]["zh"], [pack], result([pack]), list(forms[pack].values())
        for label, members in [*presets.items(), ("中文圈子合集", all_packs)]:
            check(all(words[p] for p in members), ("missing pack", label))
            yield "", label, members, result(members), [r for p in members for r in forms[p].values()]

    def complete_shortcuts(self, tables):
        """Preserve the existing key of every shared form, including in standalone exports."""
        forms = self.collections[-1][-1]
        terms = {r[1] for r in forms}
        notes = {r[1]: r[-2:] for r in forms if all(r[-2:])}
        additional = unique(tables["collection_notes"], "term")
        check({w for w, in additional} == terms - notes.keys(), "missing or redundant note")
        for (w,), r in additional.items():
            checked_site(r["url"])
            notes[w] = (r["note"], r["url"])
        codes = {w: key for (_, w), (method, key) in self.shortcuts.items() if method == "pinyin"}
        extra = unique(tables["collection_keys"], "term")
        check({w for w, in extra} == terms - codes.keys(), "standalone shortcut coverage")
        codes.update({w: r["key"] for (w,), r in extra.items()})
        check(len(set(codes.values())) == len(codes) and set(codes) == terms and
              all(re.fullmatch(r"zz[a-z]{1,62}", key) and len(w.encode()) <= 256
                  for w, key in codes.items()), "conflicting standalone keys")
        return codes, notes

    def write_collections(self, root):
        folder = root / "中文独立词库"
        catalog = []
        index = []
        for k, label, packs, words, extras in self.collections:
            if k:
                path = folder / "按圈子" / (k + ".tsv")
            elif label == "中文圈子合集":
                path = root / (label + ".tsv")
                entries = []
                for pack, word, owner, scene, note, url in extras:
                    if not note or not url:
                        note, url = self.collection_notes[word]
                    entries.append((pack, word, self.collection_keys[word], owner, scene, note, url))
                save(folder / "混写与长句.tsv", "场景包ID 写法 简码 词形所在包 场景 释义 可查出处", entries)
            else:
                path = folder / (label + ".tsv")
            if not k:
                shortcuts = {("pinyin", self.collection_keys[w], w) for _, w, *_ in extras}
                save(folder / (label + "-桌面短语.tsv"), [], sorted(shortcuts))
            self.write_pack(path, words)
            catalog.append((label, k, " ".join(packs), len(words), len({w for _, w, *_ in extras}),
                            path.relative_to(root).as_posix()))
            if k:
                index.extend((w, py, wt, label, k) for w, py, wt in words)
        save(folder / "目录.tsv", "名称 主题ID 主要词包 拼音词 另列写法 文件", catalog)
        save(folder / "按词查圈子.tsv", "词条 拼音 权重 主题 主题ID", sorted(index))

    def export(self, root):
        check(not root.exists(), "choose a new output directory")
        root.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=root.parent) as tmp:
            work = Path(tmp) / "index"
            records = {key: self.record(*key) for key in self.items}
            rows = records.values()
            save(work / "新增词条.tsv", INDEX, rows)
            groups = list(self.grouped_entries(records))
            self.write_jsonl(work / "按词形归组.jsonl", groups)
            self.write_language_guides(work, groups)
            self.write_shortcuts(work, records)
            self.write_locales(work, records)
            self.write_collections(work)
            for kind in sorted(KINDS):
                save(work / "按类型" / (kind + ".tsv"), INDEX, (r for r in rows if r[5] == kind))
            save(work / "短语与特殊写法.tsv", INDEX, (r for r in rows if r[9] != TYPES["word"]))
            by_segment, by_language = defaultdict(list), defaultdict(list)
            for row in rows:
                by_language[self.location(row[2])[0]].append(row)
                by_segment[row[2]].append(row)
            for code, data in by_language.items():
                save(work / "按语言" / (code + ".tsv"), INDEX, data)
            # Fiction, fan works and book clubs. Japanese and Korean creation
            # topics also include related drawing and commissioning vocabulary.
            reading = set(self.sections) | set((
                "ja-snovel ja-sserial ja-screate ko-snovel ko-sserial ko-screate es-srelatos pt-shistorias "
                "fr-sfics fr-slecture de-sfics de-slesen ru-sfics ru-spishem en-slitrpg en-sserial en-sfanfic en-sbook"
            ).split())
            check(reading <= by_segment.keys(), "reading topic selection")
            for code, data in by_language.items():
                save(work / "网文与书友" / (code + ".tsv"), INDEX, (r for r in data if r[2] in reading))
            summary = []
            for k, s in self.segments.items():
                data = by_segment[k]
                save(work / "按圈子" / (k + ".tsv"), INDEX, data)
                summary.append((s["locale"], s["category"], s["zh"], s["title"], k, s["pack"], len(data),
                                sum(1 for segment, _ in self.reuse if segment == k), s["usage"]))
            save(work / "圈子目录.tsv", "地区 类别 中文主题 当地主题 主题ID 包ID 新增 复用 说明", summary)
            save(work / "复用词义.tsv", "地区 主题ID 词条 词形所在包 类型 场景 释义 出处",
                 ((self.segments[k]["locale"], k, w, r["owners"], r["kind"], r["scene"], r["note"], r["url"])
                  for (k, w), r in self.reuse.items()))
            save(work / "近期动态.tsv", "日期 性质 主题 主题ID 例词 背景 链接",
                 ([r[key] for key in HEADERS["events"].split()] for r in self.events))
            save(work / "带年份的公开用例.tsv", INDEX, (r for r in rows if r[15]))
            save(work / "带日期的公开用例.tsv", INDEX, (r for r in rows if r[22]))
            usage_header = "日期 地区 主题ID 主题 词条 类型 释义 例证语境 位置 取时依据 出处"
            contexts = [(r[22], r[1], r[2], r[4], r[6], r[5], r[8], r[-1], r[16], r[23], r[18])
                        for r in rows if r[-1]]
            save(work / "2026年用例语境.tsv", usage_header, contexts)
            save(work / "两年均有用例.tsv", "地区 主题ID 词条 较早用例 取时依据甲 出处甲 较新用例 取时依据乙 出处乙",
                 ((self.segments[k]["locale"], k, w, first["observed"], first["basis"], first["url"],
                   self.uses[k, w]["observed"], self.uses[k, w]["basis"], self.uses[k, w]["url"])
                  for (k, w), first in self.cross_year.items()))
            pairs = "场景 地区甲 主题甲 圈子甲 说法甲 出处甲 地区乙 主题乙 圈子乙 说法乙 出处乙 用法区别"
            save(work / "圈内用语对照.tsv", pairs, self.comparison_rows())
            dialogue = "地区 主题ID 包ID 主题 类型 目标词 原创上句 原创回复 用法说明 词形出处"
            save(work / "原创对话用例.tsv", dialogue, self.dialogue_rows())
            self.write_jsonl(work / "原创对话用例.jsonl", self.examples())
            self.write_context_examples(work)
            self.write_jsonl(work / "中文对话用例.jsonl",
                             (r for r in self.examples() if r["locale"] == "zh-Hans-CN"))
            splits = "词包ID 前文 目标 完整词条 前文拼音 目标拼音 出处 场景 释义"
            save(work / "中文续接样本.tsv", splits, self.continuations)
            chinese = [(r[6], r[10], r[11]) for r in by_language["zh"] if r[11]]
            self.write_pack(work / "中文个人词库.tsv", chinese)
            for k, data in by_segment.items():
                if self.location(k)[0] == "zh":
                    self.write_pack(work / "中文按包" / (k + ".tsv"),
                                    [(r[6], r[10], r[11]) for r in data if r[11]])
            core, full, glossary = self.novel()
            folder = work / "中文网文"
            save(folder / "词义与出处.tsv", "词条 主题 场景 释义 拼音 权重 来源方式 原包ID 公开出处", glossary)
            self.write_pack(folder / "网文个人词库.tsv", full)
            self.write_pack(folder / "网文分包合并.tsv", core)
            save(folder / "网文用语对照.tsv", pairs, self.comparison_rows(True))
            save(folder / "原创对话用例.tsv", dialogue, self.dialogue_rows(True))
            self.write_jsonl(folder / "原创对话用例.jsonl", self.examples(True))
            self.write_context_examples(folder, novel_only=True)
            save(folder / "2026年用例语境.tsv", usage_header, (r for r in contexts if r[2] in self.sections))
            save(folder / "中文续接样本.tsv", splits, (r for r in self.continuations if r[0] in self.sections))
            catalog = []
            for k in self.sections:
                section = [row for row in glossary if row[6] == "分包" and row[7] == k]
                words = [(r[0], r[4], r[5]) for r in section if r[5]]
                self.write_pack(folder / "按主题" / (k + ".tsv"), words)
                catalog.append((k, self.segments[k]["zh"], len(words), len(section) - len(words),
                                len(by_segment[k]), self.segments[k]["usage"]))
            save(folder / "网文目录.tsv", "词包ID 主题 可导入 特殊写法 本轮新增 说明", catalog)
            combined = domain.combine([chinese, full])
            union = domain.parse(combined)[1]
            self.write_pack(work / "中文增量含完整网文.tsv", union)
            # A domain spelling can already occur in the general dictionary.
            # Report overlap verbatim. This does not estimate decoder coverage.
            overlap = domain.baseline({word for word, _, _ in union})
            for dest, name, data in (
                    (work, "中文个人词库", chinese),
                    (work, "中文增量含完整网文", union),
                    (folder, "网文个人词库", full)):
                missing = [row for row in data if row[0] not in overlap]
                if missing:
                    self.write_pack(dest / (name + "-仅补缺词.tsv"), missing)
                save(dest / (name + "-基础表已有.tsv"), "词条 无调拼音 权重 命中词表",
                     ((w, py, wt, " ".join(overlap[w])) for w, py, wt in data if w in overlap))
            work.rename(root)

    @staticmethod
    def write_pack(path, words):
        path.parent.mkdir(parents=True, exist_ok=True)
        data = domain.encode(words, 1)
        check(domain.parse(data) == (1, words), path)
        path.write_bytes(data)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, help="new directory for offline indexes and Chinese imports")
    args = parser.parse_args()
    db = Social()
    if args.out:
        db.export(args.out)
    print(dict(Counter(db.location(k)[0] for k, _ in db.items)),
          "segments", len(db.segments), "reused", len(db.reuse), "dated", len(db.recent))
