"""The social supplements must agree with the two source catalogs, independently of a build."""
from collections import Counter
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from adapter import read
from library import LANG, domain
import social


class SocialIndex(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.db = social.Social()

    def test_comparison_keys_preserve_local_spelling(self):
        self.assertEqual(social.identity("ＡＩ 味"), social.identity("ai味"))
        self.assertEqual(social.identity("It's  ME"), social.identity("it’s-me"))
        self.assertNotEqual(social.identity("Mōrena"), social.identity("Morena"))
        self.assertNotEqual(social.identity("е"), social.identity("ё"))
        self.assertNotEqual(social.identity("生"), social.identity("せい"))

    def test_all_languages_have_public_examples_and_glosses(self):
        db = self.db
        self.assertEqual(set(LANG), {db.location(k)[0] for k, _ in db.items})
        self.assertEqual(set(LANG), {db.location(k)[0] for k, _ in db.recent})
        self.assertEqual(social.KINDS, {r["kind"] for r in db.items.values()})
        for key in db.items:
            record = db.record(*key)
            self.assertEqual(len(record), len(social.INDEX))
            self.assertTrue(record[8] and record[18].startswith("https://"), key)
            if key in db.recent:
                ref = db.recent[key]
                self.assertEqual(record[15], ref["observed"][:4])
                self.assertEqual(record[18], ref["url"])
                self.assertEqual(record[22] or record[15], ref["observed"])
                self.assertEqual(record[23], ref["basis"])
                self.assertEqual(record[-1], ref.get("context", ""))
                old = {link[2] for link in db.entry(db.location(key[0])[1], key[1])["refs"]}
                self.assertEqual({record[18], record[21], record[26]} - {""}, old | {ref["url"]})

    def test_public_dates_respect_snapshot_and_precision(self):
        social.check_date("2025", annual=True)
        social.check_date("2026-12-28")
        for value in ["2024", "2024-12-31", "2026-12-29", "2026-02-29", "2026-01", "20260122"]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                social.check_date(value, annual=True)
        with self.assertRaises(ValueError):
            social.check_date("2026")

    def test_original_senses_are_reused(self):
        db = self.db
        self.assertIn("zh-xtalk", db.reuse["net-reaction", "何意味"]["owners"].split())
        self.assertIn(("net-reaction", "有何意味"), db.items)
        self.assertNotIn("何意味", {w for _, w in db.items})
        self.assertIn("更新", db.reuse["web-fiction", "养肥"]["note"])
        self.assertIn("伤害", db.entry("naruto-duel", "灌伤")["note"])

    def test_local_phrases_and_scripts(self):
        db = self.db
        for segment, term, locale, kind in (
                ("en-snz", "Mōrena", "en-NZ", "form"), ("en-sparty", "LF1", "en", "form"),
                ("es-smadrid", "me vale", "es-ES", "phrase"),
                ("fr-sjasette", "pas pire", "fr-CA", "phrase"), ("pt-sminas", "bão", "pt-BR", "word"),
                ("en-sserial", "Rising Stars", "en", "pair"),
                ("de-smaimai", "Zangendeutsch", "de-DE", "word"),
                ("ja-smeme", "キャンセル界隈", "ja-JP", "word"),
                ("ko-sserial", "연참", "ko-KR", "word"),
                ("ru-spishem", "попаданчество", "ru", "word"),
                ("zh-snovel", "1V1HE", "zh-Hans-CN", "form")):
            with self.subTest(term=term):
                self.assertIn((segment, term), db.items)
                self.assertEqual(db.segments[segment]["locale"], locale)
                self.assertEqual(db.entry(db.location(segment)[1], term)["type"], kind)
        self.assertIn("此前已公开", db.entry("zh-snovel", "倒V")["note"])
        self.assertNotEqual(db.entry("zh-snovel", "顺V")["note"], db.entry("zh-snovel", "倒V")["note"])

    def test_timeline_distinguishes_announcements_and_availability(self):
        events = {r["subject"]: r for r in self.db.events}
        self.assertEqual(events["七界梦谭"]["event"], "定档")
        self.assertIn("2027", events["七界梦谭"]["note"])
        self.assertEqual(events["虚环"]["event"], "测试")
        self.assertEqual(events["三国志：王道天下"]["event"], "公测")
        self.assertEqual(events["燕云十六声二周年"]["event"], "更新")

    def test_context_pairs_and_splits(self):
        db = self.db
        rows = list(db.comparison_rows())
        self.assertEqual(len(rows), len(db.comparisons))
        self.assertTrue(any(r[1] == "pt-BR" and r[6] == "pt-PT" or
                            r[1] == "pt-PT" and r[6] == "pt-BR" for r in rows))
        self.assertTrue(any({"日六", "一日三更"} == {r[4], r[9]} for r in rows))
        self.assertEqual({r["pack"] for r in db.segments.values() if r["locale"] == "zh-Hans-CN"},
                         {r[0] for r in db.continuations})
        self.assertIn(("net-reaction", "有", "何意味"), {r[:3] for r in db.continuations})
        for pack, a, b, whole, left, right, url, scene, note in db.continuations:
            self.assertEqual(a + b, whole)
            self.assertEqual(left + " " + right, db.entry(pack, whole)["reading"])
            self.assertTrue(url and scene and note)

    def test_examples_are_authored_for_exact_local_terms(self):
        db = self.db
        dialogues = list(db.dialogue_rows())
        self.assertEqual({row[1] for row in dialogues}, set(db.segments))
        self.assertEqual(len({(row[1], row[5]) for row in dialogues}), len(dialogues))
        self.assertEqual(set(db.dialogue_rows(True)), {r for r in dialogues if r[1] in db.sections})
        for locale, k, pack, topic, kind, word, cue, answer, note, link in dialogues:
            self.assertEqual(db.segments[k]["locale"], locale)
            self.assertEqual(db.items[k, word]["kind"], kind)
            self.assertNotIn(word.casefold(), cue.casefold())
            self.assertEqual(answer.count(word), 1)
            self.assertNotEqual(social.identity(answer), social.identity(word))
            self.assertIn(link, {r[2] for r in db.entry(pack, word)["refs"]})
            self.assertTrue(topic and note)

    def test_reused_examples_preserve_the_sense_and_actual_pack(self):
        db = self.db
        cases = {(r["segment"], r["target"]): r for r in db.context_examples()}
        self.assertEqual(set(cases), db.dialogues.keys() | db.reuse.keys())
        self.assertEqual({k for k, _ in db.uses}, set(db.segments))
        self.assertEqual({(r["segment"], r["target"]) for r in db.context_examples(True)},
                         {key for key in cases if key[0] in db.sections})
        for (k, w), r in cases.items():
            reused = (k, w) in db.reuse
            original = (db.reuse_dialogues if reused else db.dialogues)[k, w]
            self.assertTrue(r["authored"])
            self.assertEqual(r["change"], "reuse" if reused else "added")
            self.assertEqual(r["locale"], db.segments[k]["locale"])
            self.assertEqual(r["context_pack"], db.segments[k]["pack"])
            self.assertEqual(r["cue"], original["cue"])
            self.assertNotIn(social.identity(w), social.identity(r["cue"]))
            self.assertEqual(r["prefix"] + r["target"] + r["suffix"], original["reply"])
            self.assertEqual(original["reply"].count(w), 1)
            self.assertEqual(sorted({f["pack"] for f in r["owner_forms"]}), r["owners"])
            for form in r["owner_forms"]:
                self.assertEqual(form["text"].lower(), w.lower())
                self.assertEqual(form["reading"], db.entry(form["pack"], form["text"])["reading"])
            if reused:
                meta = db.reuse[k, w]
                self.assertEqual(r["spelling_url"], meta["url"])
                self.assertEqual(r["gloss_zh"], meta["note"])
                self.assertEqual(r["owners"], meta["owners"].split())
            else:
                self.assertEqual(r["owners"], [r["context_pack"]])
        self.assertIn("zh-xtalk", cases["net-reaction", "何意味"]["owners"])
        self.assertNotIn("net-reaction", cases["net-reaction", "何意味"]["owners"])
        self.assertIn("pokemon", cases["game-trials", "波波"]["owners"])
        self.assertIn("仙境传说3", cases["game-trials", "波波"]["cue"])
        self.assertEqual(cases["en-snz", "ABs"]["owner_forms"][0]["text"], "ABS")

    def test_standalone_web_fiction_and_exports(self):
        db = self.db
        core, full, glossary = db.novel()
        self.assertTrue(len(core) < len(full) < len(glossary))
        self.assertEqual(len(glossary), len({social.identity(r[0]) for r in glossary}))
        self.assertIn("养肥", {r[0] for r in full} - {r[0] for r in core})
        self.assertEqual({r[0] for r in full}, {r[0] for r in glossary if r[4]})
        self.assertNotIn("HE", {r[0] for r in full})
        self.assertIn("HE", {r[0] for r in glossary})
        self.assertTrue(all(r[3] and r[8] for r in glossary))
        with TemporaryDirectory() as folder:
            root = Path(folder) / "index"
            db.export(root)
            with self.assertRaisesRegex(ValueError, "new output"):
                db.export(root)
            self.assertEqual(len(read(root / "新增词条.tsv")), len(db.items))
            self.assertEqual(len(read(root / "带年份的公开用例.tsv")), len(db.recent))
            dated = read(root / "带日期的公开用例.tsv")
            self.assertEqual(len(dated), sum(len(r["observed"]) == 10 for r in db.recent.values()))
            self.assertTrue(all(r["例证日期"][:4] == r["例证年份"] and r["取时依据"] for r in dated))
            examples = read(root / "2026年用例语境.tsv")
            self.assertEqual({(r["主题ID"], r["词条"]) for r in examples}, set(db.uses))
            self.assertTrue(all(r["日期"].startswith("2026-") and r["例证语境"] for r in examples))
            repeated = read(root / "两年均有用例.tsv")
            self.assertEqual(len(repeated), len(db.cross_year))
            self.assertTrue(all(r["较早用例"].startswith("2025") and r["较新用例"].startswith("2026-")
                                and r["出处甲"] != r["出处乙"] for r in repeated))
            self.assertEqual(len(list((root / "按圈子").glob("*.tsv"))), len(db.segments))
            self.assertEqual(len(list((root / "按语言").glob("*.tsv"))), len(LANG))
            languages = read(root / "语言概览.tsv")
            self.assertEqual([r["语言代码"] for r in languages], list(LANG))
            all_senses, replies = Counter(), Counter()
            for line in languages:
                code = line["语言代码"]
                entries = read(root / line["文件"])
                self.assertTrue(entries and all(r["地区"].split("-")[0] == code for r in entries))
                self.assertEqual(int(line["主题数"]), len({r["主题ID"] for r in entries}))
                self.assertEqual(int(line["地区标识数"]), len({r["地区"] for r in entries}))
                self.assertEqual(int(line["新增"]), sum(int(line["新增" + k]) for k in social.KINDS))
                self.assertEqual(int(line["复用"]), sum(r["收录方式"] == "复用" for r in entries))
                self.assertEqual(int(line["原创对话"]), sum(bool(r["原创回复"]) for r in entries))
                self.assertEqual(len(entries), int(line["新增"]) + int(line["复用"]))
                for r in entries:
                    key = r["主题ID"], r["词条"]
                    all_senses[key] += 1
                    self.assertEqual(r["场景包ID"], db.location(key[0])[1])
                    self.assertTrue(r["释义"] and r["词形出处"])
                    if key in db.reuse:
                        self.assertEqual(r["词形所在包"], db.reuse[key]["owners"])
                        self.assertEqual(r["词形出处"], db.reuse[key]["url"])
                    else:
                        self.assertEqual(r["词形所在包"], r["场景包ID"])
                    if r["原创回复"]:
                        self.assertIn(r["词条"], r["原创回复"])
                        self.assertTrue(r["原创上句"] and r["用法说明"])
                        replies[key] += 1
            self.assertEqual(all_senses, Counter(db.items.keys()) + Counter(db.reuse.keys()))
            self.assertEqual(replies, Counter(db.dialogues.keys()) + Counter(db.reuse_dialogues.keys()))
            locales = read(root / "地区目录.tsv")
            self.assertEqual({r["语言或地区标识"] for r in locales}, {s["locale"] for s in db.segments.values()})
            totals = Counter()
            for overview in locales:
                code = overview["语言或地区标识"]
                entries = read(root / "按地区" / (code + ".tsv"))
                self.assertTrue(all(r["地区"] == code for r in entries))
                self.assertEqual(int(overview["新增"]), len(entries))
                self.assertEqual(int(overview["附语境"]), sum(bool(r["例证语境"]) for r in entries))
                totals.update((r["主题ID"], r["词条"]) for r in entries)
            self.assertEqual(totals, Counter(db.items.keys()))
            kinds = [r for kind in social.KINDS for r in read(root / "按类型" / (kind + ".tsv"))]
            self.assertEqual(Counter((r["主题ID"], r["词条"]) for r in kinds), Counter(db.items.keys()))
            for code in LANG:
                related = read(root / "网文与书友" / (code + ".tsv"))
                self.assertTrue(related and all(r["地区"].split("-")[0] == code for r in related))
            groups = [json.loads(line) for line in (root / "按词形归组.jsonl").read_text(encoding="utf-8").splitlines()]
            self.assertEqual(len({(r["lang"], r["key"]) for r in groups}), len(groups))
            self.assertEqual(sum(r["new_to_interest"] for r in groups), len(db.items))
            self.assertEqual(sum(len(r["entries"]) for r in groups), len(db.items) + len(db.reuse))
            folder = root / "中文独立词库"
            records = read(folder / "目录.tsv")
            self.assertEqual(len(records), len(db.collections))
            for line, (_, label, _, words, forms) in zip(records, db.collections):
                self.assertEqual(line["名称"], label)
                self.assertEqual(domain.read_pack(root / line["文件"]), (1, words))
                if not line["主题ID"]:
                    keys = (folder / (label + "-桌面短语.tsv")).read_text(encoding="utf-8").splitlines()
                    self.assertEqual(sorted(keys), sorted({"pinyin\t" + db.collection_keys[w] + "\t" + w
                                                           for _, w, *_ in forms}))
            self.assertTrue(all(r["释义"] and r["可查出处"] and r["简码"]
                                for r in read(folder / "混写与长句.tsv")))
            base = root / "中文网文"
            all_keys = (root / "桌面短语/全部.tsv").read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(all_keys), len(db.shortcuts))
            self.assertEqual(set(all_keys), {"\t".join([m, key, w]) for (_, w), (m, key) in db.shortcuts.items()})
            novel_keys = (base / "桌面短语.tsv").read_text(encoding="utf-8").splitlines()
            self.assertLess(set(novel_keys), set(all_keys))
            self.assertEqual({line.split("\t")[2] for line in novel_keys}, {r[0] for r in glossary if not r[4]})
            def json_lines(path):
                return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]

            self.assertEqual(json_lines(root / "九语对话合集.jsonl"), list(db.context_examples()))
            for folder, novel in [(root, False), (base, True)]:
                combined = list(db.context_examples(novel))
                extra = [r for r in combined if r["change"] == "reuse"]
                self.assertEqual(json_lines(folder / "复用词对话用例.jsonl"), extra)
                self.assertEqual(len(read(folder / "复用词对话用例.tsv")), len(extra))
                self.assertEqual(json_lines(folder / "中文对话合集.jsonl"),
                                 [r for r in combined if r["locale"] == "zh-Hans-CN"])
                self.assertEqual(read(folder / "2026年用例语境.tsv"),
                                 [r for r in examples if not novel or r["主题ID"] in db.sections])
                data = read(folder / "原创对话用例.tsv")
                self.assertEqual([tuple(d.values()) for d in data], list(db.dialogue_rows(novel)))
                cases = (folder / "原创对话用例.jsonl").read_text(encoding="utf-8").splitlines()
                self.assertEqual(len(cases), len(data))
                for line, d in zip(cases, data):
                    r = json.loads(line)
                    self.assertTrue(r["authored"])
                    self.assertEqual(d["原创回复"], r["prefix"] + r["target"] + r["suffix"])
            self.assertEqual(domain.read_pack(base / "网文个人词库.tsv"), (1, full))
            self.assertEqual(domain.read_pack(base / "网文分包合并.tsv"), (1, core))
            self.assertEqual(Counter(term for k in db.sections for term in
                                     domain.read_pack(base / "按主题" / (k + ".tsv"))[1]), Counter(core))
            added = domain.read_pack(root / "中文个人词库.tsv")[1]
            self.assertEqual((root / "中文增量含完整网文.tsv").read_bytes(), domain.combine([added, full]))
            for dest, name in ((root, "中文个人词库"), (root, "中文增量含完整网文"), (base, "网文个人词库")):
                original = domain.read_pack(dest / (name + ".tsv"))[1]
                new = domain.read_pack(dest / (name + "-仅补缺词.tsv"))[1]
                existing = read(dest / (name + "-基础表已有.tsv"))
                words = {r["词条"] for r in existing}
                self.assertEqual(len(words) + len(new), len(original))
                self.assertEqual(new, [r for r in original if r[0] not in words])
                self.assertTrue(all(set(r["命中词表"].split()) <= set(domain.BASES) for r in existing))
            self.assertFalse(domain.baseline({r[0] for r in new}))

    def test_independent_chinese_collections(self):
        db = self.db
        topics = {k: words for k, _, _, words, _ in db.collections if k}
        self.assertEqual(set(topics), {k for k in db.segments if db.location(k)[0] == "zh"})
        for (k, w), sense in db.reuse.items():
            if k in topics and any(db.entry(*p)["type"] == "word" for p in db.forms["zh", w.lower()]):
                self.assertIn(w, {r[0] for r in topics[k]})
        presets = {label: {w for w, _, _ in words} for k, label, _, words, _ in db.collections if not k}
        self.assertLessEqual({"何意味", "有何意味", "这对吗"}, presets["聊天与接梗"])
        self.assertLessEqual({"摸头村", "灌伤", "超大玉螺旋丸"}, presets["火影手游"])
        for label in ("聊天与接梗", "火影手游"):
            self.assertLess(presets[label], presets["中文圈子合集"])
        self.assertLess({w for w, _, _ in db.novel()[1]}, presets["中文圈子合集"])
        self.assertEqual(set(db.collection_notes), set(db.collection_keys))
        for (_, w), (method, key) in db.shortcuts.items():
            if method == "pinyin":
                self.assertEqual(db.collection_keys[w], key)
        self.assertIn("高招S", db.collection_keys)
        self.assertNotEqual(db.collection_keys["NSDD"], db.collection_keys["nsdd"])

    def test_shortcuts_are_unambiguous_even_without_case(self):
        db = self.db
        ids = {(method, key.lower()) for method, key in db.shortcuts.values()}
        self.assertEqual(len(ids), len(db.shortcuts))
        self.assertEqual(db.shortcuts["zh-snovel", "1V1HE"][0], "pinyin")
        self.assertIn(("ja-sfans", "現地参戦"), db.shortcuts)
        self.assertIn(("ja-sstream", "配信開始"), db.shortcuts)

    def test_editor_errors_are_rejected(self):
        with TemporaryDirectory() as folder:
            for text in ["=IMPORT", "a\u200bb", "bad\tcolumn", "e\u0301", "two  spaces"]:
                test = Path(folder) / "items.tsv"
                test.write_text("segment\tterm\tkind\nid\t" + text + "\t缩写\n", encoding="utf-8")
                with self.assertRaises(ValueError):
                    list(social.read_table("items", test.parent))
        with self.assertRaisesRegex(ValueError, "duplicate"):
            social.unique([dict(a="a"), dict(a="a")], "a")
        real = social.read_table

        def broken(name, folder):
            for r in real(name, folder):
                if name == "recent":
                    r["url"] = "https://example.com/unrelated"
                yield r

        with patch.object(social, "read_table", broken):
            with self.assertRaisesRegex(ValueError, "detached example"):
                social.Social(self.db.base, self.db.lib)

        def incomplete(name, folder):
            for i, row in enumerate(real(name, folder)):
                if name != "reuse_dialogues" or i:
                    yield row

        with patch.object(social, "read_table", incomplete):
            with self.assertRaisesRegex(ValueError, "reuse dialogue coverage"):
                social.Social(self.db.base, self.db.lib)

        def missing_word(name, folder):
            for i, r in enumerate(real(name, folder)):
                if name == "dialogues" and i == 0:
                    r["reply"] = r["cue"]
                yield r

        with patch.object(social, "read_table", missing_word):
            with self.assertRaisesRegex(ValueError, "dialogue target"):
                social.Social(self.db.base, self.db.lib)


if __name__ == "__main__":
    unittest.main()
