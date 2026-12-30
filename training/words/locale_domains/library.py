"""Source tables live here. No fetching, locale inference, or machine translation."""
from collections import defaultdict
import csv
from pathlib import Path
import re
import sys
import unicodedata as ud
from urllib.parse import parse_qsl, urlsplit

from adapter import check, HERE, CODES, lex, key

sys.path.insert(0, str(HERE.parent / "domains"))
import domain

LANG = {"zh": "中文", "en": "英语", "ja": "日语", "ko": "韩语", "es": "西班牙语",
        "fr": "法语", "de": "德语", "pt": "葡萄牙语", "ru": "俄语"}
TYPES = {"word": "单词", "pair": "双词联想", "form": "特殊写法", "phrase": "短语"}
COLUMNS = {
    "sources": "id site url",
    "catalog": "id lang locale category title zh usage refs",
    "terms": "id term reading type tier scene note",
    "evidence": "id term source position match",
    "ja_pairs": "id left right",
    "ja_pair_notes": "id left right form reading note position url",
    "groups": "id title members",
    "scopes": "locale label pack term note",
    "topics": "title packs legacy note",
    "contrasts": "theme a first b second note",
    "usage": "id term activity audience guidance",
    "scenarios": "suffix intent " + " ".join(LANG) + " guidance",
}
SNAPSHOT = "2026-12-28"
SOURCE_FILES = [x + ".tsv" for x in COLUMNS]


def table(name, folder=HERE):
    header = COLUMNS[name].split()
    with (folder / (name + ".tsv")).open(encoding="utf-8", newline="") as f:
        rows = csv.reader(f, delimiter="\t", quoting=csv.QUOTE_NONE)
        check(next(rows) == header, f"{name} header")
        for i, values in enumerate(rows, 2):
            where = f"{name} line {i}"
            check(len(values) == len(header), where)
            row = dict(zip(header, values))
            for field, val in row.items():
                if name == "terms" and field in ("reading", "note") and not val:
                    continue
                check(val and val == val.strip() and "  " not in val and val[0] not in "-=+@"
                      and not re.search(r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff]", val)
                      and ud.is_normalized("NFC", val), (where, field, val[:32]))
            yield row


def checked_site(url):
    u = urlsplit(url)
    check(u.hostname and u.username is None and u.password is None and u.scheme in ("https", "http")
          and " " not in url
          and not any(k.lower().startswith(("utm_", "token", "msockid", "fbclid", "sessionid",
                                            "tracking", "gclid", "share_token", "sid="))
                      or k.lower() == "sid" for k, _ in parse_qsl(u.query)), "invalid source URL")
    return u.hostname.removeprefix("www.")


def source_ok(r):
    check(checked_site(r["url"]) == r["site"] and
          r["id"] == "r" + domain.digest(r["url"].encode())[:14], r["id"])


def spell(code, word, reading):
    if code == "zh":
        domain.row(word, reading, "1")
        return
    if code == "ja":
        check(re.fullmatch(r"[ぁ-ゖー]{1,32}", reading)
              and 1 <= len(word) <= 32 and re.fullmatch(r"[ぁ-ゖァ-ヶー一-龯々A-Z0-9・]+", word)
              and re.fullmatch("[a-z-]+", key(code, reading)), (code, word, reading))
        return
    pattern = r"[a-z]+(?:'[a-z]+)?" if code == "en" else lex.LETTERS[code]
    check((1 if code == "ko" else 2) <= len(word) <= 32 and word.lower() == reading
          and re.fullmatch(pattern, reading) and key(code, reading), (code, word, reading))


def typed(code, row):
    w, r, t = row["term"], row["reading"], row["type"]
    check(t in TYPES and row["tier"] in ("1", "2", "3") and len(row["note"]) <= 512, row)
    check((t == "word") == bool(r), row)
    if t == "word":
        spell(code, w, r)
    elif t == "pair":
        check(code not in ("ja", "zh") and w.count(" ") == 1, row)
        for part in w.split():
            spell(code, part, part.lower())
    elif t == "phrase":
        check(" " in w, row)
    if code == "zh":
        check(bool(domain.WORD.fullmatch(w)) == (t == "word"), row)


def zh_weight(t):
    # A phrase gets slightly more room than a two-character homophone.
    return {"1": 40, "2": 53, "3": 69}[t["tier"]] + min(10, 3 * (len(t["term"]) - 2))


def effective_zh_weight(r, weights):
    return weights.get((r["id"], r["term"]), weights.get(r["term"], zh_weight(r)))


def _legacy_catalog():
    with (HERE.parent / "domains/catalog.tsv").open(encoding="utf-8") as f:
        yield from csv.DictReader(f, delimiter="\t", quoting=csv.QUOTE_NONE)


class Library:
    def __init__(self, folder=HERE):
        self.folder = folder
        self.src, self.catalog, self.terms, self.groups = {}, {}, {}, {}
        self.by_pack, self.by_lang, self.examples = defaultdict(list), defaultdict(list), defaultdict(list)
        self.refs = {}
        self.contrasts = []
        for r in table("sources", folder):
            source_ok(r)
            check(r["id"] not in self.src, r["id"])
            self.src[r["id"]] = r
        for row in table("catalog", folder):
            k, code = row["id"], row["lang"]
            refs = row["refs"].split()
            check(code in LANG and k.startswith(code + "-") and domain.SLUG.fullmatch(k)
                  and len(k) <= 64 and k not in self.catalog
                  and re.fullmatch(code + r"(?:-Hans)?(?:-[A-Z]{2}|-419)?", row["locale"])
                  and len(refs) == len(set(refs)) >= 2 and set(refs) <= self.src.keys(), k)
            self.catalog[k] = row
            self.refs[k] = set(refs)
        seen = set()
        for row in table("terms", folder):
            k, w = row["id"], row["term"]
            check(k in self.catalog and (k, w.lower()) not in seen, (k, w))
            seen.add((k, w.lower()))
            code = self.catalog[k]["lang"]
            typed(code, row)
            self.terms[k, w] = row
            self.by_pack[k].append(row)
            self.by_lang[code].append(row)
        check(self.by_pack.keys() == self.catalog.keys() and self.by_lang.keys() == LANG.keys()
              and set(CODES) == LANG.keys() - {"zh"}, "missing pack or language")
        hits = defaultdict(set)
        for row in table("evidence", folder):
            k, w, sid = row["id"], row["term"], row["source"]
            check((k, w) in self.terms and sid in self.refs[k]
                  and row["position"] in ("公开摘录", "标题", "核读标题", "核读摘录")
                  and (len(w) > 1 or (k.startswith(("ja-", "ko-")) and row["position"].startswith("核读")
                                      and self.terms[k, w]["note"] and row["match"] == "原样"))
                  and row["match"] in ("大小写", "原样")
                  and not any(x["source"] == sid for x in self.examples[k, w]), (k, w, sid))
            check(len(self.examples[k, w]) < 2, ("two link columns", k, w))
            self.examples[k, w].append(row)
            hits[k].add(sid)
        check(hits == self.refs and set.union(*hits.values()) == self.src.keys(), "unused reference")
        self.usage = {}
        for row in table("usage", folder):
            pair = row["id"], row["term"]
            check(pair not in self.usage and pair in self.examples and len(row["guidance"]) <= 256,
                  ("unknown, unsupported or repeated usage", pair))
            self.usage[pair] = row
        check({self.catalog[k]["lang"] for k, _ in self.usage} == LANG.keys(), "usage language coverage")
        self.scopes = {}
        for row in table("scopes", folder):
            locale, k, term = row["locale"], row["pack"], row["term"]
            check(locale not in self.scopes and (k, term) in self.terms and self.catalog[k]["locale"] == locale
                  and self.terms[k, term]["note"] and self.links(k, term), ("scope example", locale, k, term))
            self.scopes[locale] = row
        check(set(self.scopes) == {v["locale"] for v in self.catalog.values()}, "scope coverage")
        self.topics = {}
        legacy = {r["id"] for r in _legacy_catalog()}
        for row in table("topics", folder):
            topic = row["title"]
            current = row["packs"].split()
            past = [] if row["legacy"] == "无" else row["legacy"].split()
            check(topic not in self.topics and current and len(current) == len(set(current))
                  and set(current) <= self.catalog.keys() and set(past) <= legacy
                  and len(past) == len(set(past)) and len(current + past) > 1, ("topic", topic))
            self.topics[topic] = dict(title=topic, packs=current, legacy=past, note=row["note"])
        for row in table("groups", folder):
            k, ids = row["id"], row["members"].split()
            check(k not in self.groups and k not in self.catalog and domain.SLUG.fullmatch(k)
                  and len(ids) == len(set(ids)) >= 2 and set(ids) <= self.catalog.keys()
                  and len({self.catalog[p]["lang"] for p in ids}) == 1, (k, ids))
            code = self.catalog[ids[0]]["lang"]
            allowed = {self.catalog[x]["locale"] for x in ids} - {code}
            if "es-419" in allowed:
                check("es-ES" not in allowed, (k, allowed))
                allowed.remove("es-419")
            check(len(allowed) <= 1, ("bundle mixes regions", k, allowed))
            self.groups[k] = dict(id=k, title=row["title"], members=ids, lang=code)
        pairs = {}
        for row in table("ja_pairs", folder):
            link = row["left"], row["right"]
            check(row["id"] in self.catalog and row["id"].startswith("ja-") and link not in pairs, link)
            pairs[link] = row["id"]
        self.ja_examples = []
        if folder == HERE or (folder / "ja_pair_notes.tsv").is_file():
            self.ja_examples = self.japanese_examples(pairs)
        # Older offline snapshots did not yet include the shared scenario index.
        self.scenarios = []
        if folder == HERE or (folder / "scenarios.tsv").is_file():
            scenarios = set()
            for row in table("scenarios", folder):
                key = row["suffix"], row["intent"]
                check(key not in scenarios, ("repeated scenario", key))
                scenarios.add(key)
                for code in LANG:
                    term = code + "-" + row["suffix"], row[code]
                    check(term in self.examples and self.terms[term]["note"], ("unverified scenario", key, term))
                self.scenarios.append(row)
        compared = set()
        for row in table("contrasts", folder):
            a, b = (row["a"], row["first"]), (row["b"], row["second"])
            pair = frozenset((a, b))
            check(a in self.terms and b in self.terms and a[0] != b[0] and pair not in compared,
                  ("comparison", a, b))
            self.contrasts.append(row)
            compared.add(pair)
        for k in self.catalog:
            pack = self.by_pack[k]
            check(any(x["note"] for x in pack) and any(x["type"] == "word" for x in pack), k)

    def japanese_examples(self, pairs):
        """Reuse a sourced whole word when possible. Keep particles in the original form."""
        extra = {}
        for row in table("ja_pair_notes", self.folder):
            a, b = pair = row["left"], row["right"]
            check(pairs.get(pair) == row["id"] and pair not in extra, ("Japanese pair", pair))
            check(row["form"] in (a + b, a + "の" + b) and len(row["note"]) <= 512
                  and row["position"] in ("公开摘录", "标题"), ("Japanese example", pair))
            spell("ja", row["form"], row["reading"])
            checked_site(row["url"])
            extra[pair] = row
        result = []
        for (a, b), k in pairs.items():
            word = a + b
            if (a, b) in extra:
                result.append(extra[a, b])
                continue
            term = self.terms.get((k, word))
            evidence = self.examples.get((k, word))
            check(term and term["reading"] and term["note"] and evidence, ("missing Japanese example", k, word))
            result.append(dict(id=k, left=a, right=b, form=word, reading=term["reading"], note=term["note"],
                               position=evidence[0]["position"], url=self.links(k, word)[0]))
        return result

    def links(self, k, term):
        return [self.src[x["source"]]["url"] for x in self.examples.get((k, term), [])]
