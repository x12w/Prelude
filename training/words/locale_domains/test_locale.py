"""Check the editable data, local scripts, boundary conditions and offline exporter."""
from collections import Counter
import hashlib
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import adapter
import build
import chinese
import collision
import library
import tables


class EditorialData(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.db = library.Library()
        cls.terms = cls.db.terms

    def test_region_examples(self):
        for tag, info in self.db.scopes.items():
            k = info["pack"], info["term"]
            self.assertEqual(tag, self.db.catalog[k[0]]["locale"])
            self.assertTrue(self.terms[k]["note"])
            self.assertTrue(self.db.links(*k))
        self.assertTrue({"es", "es-ES", "es-419", "es-PR", "es-MX", "en-PH", "en-NZ",
                         "fr-SN", "fr-CA", "de-CH", "pt-PT", "pt-AO", "pt-BR", "ru-KZ",
                         "ko-KR", "ja-JP", "zh-Hans-CN"} <= set(self.db.scopes))
        for group in self.db.groups.values():
            locations = {self.db.catalog[k]["locale"] for k in group["members"]}
            specific = locations - {group["lang"], "es-419"}
            self.assertLessEqual(len(specific), 1)
            self.assertFalse({"es-ES", "es-419"} <= locations)

    def test_reject_mixed_region_bundle(self):
        real_table = library.table

        def synthetic(name, folder):
            yield from real_table(name, folder)
            if name == "groups":
                yield dict(id="invalid-combination", members="en-uscraft en-gbcraft", title="Mixed")

        with patch.object(library, "table", synthetic):
            with self.assertRaisesRegex(ValueError, "mixes regions"):
                library.Library()

    def test_different_meanings_and_orthographies(self):
        for pack, phrase, fragment in [
                ("en-uscraft", "dc", "长针"), ("en-gbcraft", "dc", "短针"),
                ("ko-coop", "버스", "过关"), ("ko-transit", "버스", "公交"),
                ("zh-xiangqi", "困毙", "判负"), ("zh-chess", "逼和", "判和")]:
            with self.subTest(pack=pack):
                self.assertIn(fragment, self.terms[pack, phrase]["note"])
        self.assertIn(("es-loles", "calle superior"), self.terms)
        self.assertIn(("es-lollat", "carril superior"), self.terms)
        for pack, text in [("en-newzealand", "whānau"), ("ko-chat", "ㅋㅋ")]:
            self.assertEqual(self.terms[pack, text]["type"], "form")
        self.assertEqual(self.terms["en-party", "run it back"]["type"], "phrase")

    def test_conversation_order_includes_new_domains(self):
        order = tables.activity_order(self.db.usage.values())
        self.assertEqual(set(order), {r["activity"] for r in self.db.usage.values()})
        self.assertLess(order["招募组队"], order["语气提醒"])
        self.assertLess(order["语气提醒"], order["预约退货"])
        self.assertLess(order["预约退货"], order["调整字距"])
        self.assertEqual(list(order.values()), list(range(len(order))))

    def test_japanese_pair_examples(self):
        rows = list(tables.japanese_pairs(self.db))
        self.assertEqual([(r["包ID"], r["上词"], r["下词"]) for r in rows],
                         [(r["id"], r["left"], r["right"]) for r in library.table("ja_pairs")])
        self.assertTrue(all(r["原文读音"] and r["整体释义"] and r["公开链接"] for r in rows))
        forms = {(r["上词"], r["下词"]): r for r in rows}
        self.assertEqual(forms["露天", "風呂"]["原文读音"], "ろてんぶろ")
        self.assertEqual(forms["ミシン", "針板"]["原文写法"], "ミシンの針板")
        self.assertEqual(forms["配達", "完了"]["衔接"], "连续")

    def test_shared_scenario_keeps_pack_scene(self):
        selected = {}
        fields = tables.INDEX.split()
        for row in self.db.scenarios:
            for lang in library.LANG:
                k = lang + "-" + row["suffix"], row[lang]
                values = {"包ID": k[0], "词条": k[1], "场景": self.terms[k]["scene"],
                          "公开链接1": self.db.links(*k)[0]}
                selected[k] = [values.get(col, "") for col in fields]
        with TemporaryDirectory() as tmp:
            tables.write_scenarios(Path(tmp), self.db, selected)
            details = adapter.read(Path(tmp) / "九语场景出处.tsv")
            self.assertEqual(len(details), len(library.LANG) * len(self.db.scenarios))
            self.assertEqual(details[0]["对照场景"], self.db.scenarios[0]["intent"])
            for row in details:
                self.assertEqual(len(row), len(fields) + 1)
                k = row["包ID"], row["词条"]
                self.assertEqual(row["场景"], self.terms[k]["scene"])
                self.assertEqual(row["公开链接1"], self.db.links(*k)[0])

    def test_shared_scenarios_and_regional_terms(self):
        shared = {"xparcel", "xrent", "xcampus", "xoffice", "xaccess", "xaudio", "xbike",
                  "xsew", "xastro", "xpet", "xpottery", "xlibrary", "xtype", "xreuse"}
        self.assertLessEqual(shared, {r["suffix"] for r in self.db.scenarios})
        grouped = {p for group in self.db.groups.values() for p in group["members"]}
        indexed = {p for topic in self.db.topics.values() for p in topic["packs"]}
        explained = {p for p, _ in self.db.usage}
        for suffix in shared:
            for code in library.LANG:
                k = code + "-" + suffix
                self.assertIn(k, grouped & indexed & explained)
                for row in self.db.by_pack[k]:
                    self.assertTrue(row["note"] and self.db.links(k, row["term"]), (k, row["term"]))
        for pack, term, target in [
                ("en-xastro", "tracking", "望远镜"), ("en-xparcel", "tracking", "物流"),
                ("en-xtype", "tracking", "字距"), ("ja-xsew", "ダーツ", "省道"),
                ("ko-xsew", "다트", "省道"), ("pt-xaccess", "Libras", "巴西"),
                ("pt-xaccesspt", "LGP", "葡萄牙"), ("en-party", "BRB", "暂离")]:
            self.assertIn(target, self.terms[pack, term]["note"])

    def test_naruto_separation(self):
        anime = self.db.topics["火影忍者动画与追番"]
        mobile = self.db.topics["火影忍者手游"]
        storm = self.db.topics["火影忍者究极风暴"]
        self.assertEqual(set(storm["packs"]), {code + "-storm" for code in library.LANG})
        self.assertIn("naruto-anime", anime["legacy"])
        self.assertIn("naruto-memes", mobile["legacy"])
        self.assertTrue(set(storm["packs"]).isdisjoint(mobile["packs"] + anime["packs"]))
        self.assertTrue(all(k.startswith("zh-") for k in mobile["packs"]))
        for row in self.db.by_pack["zh-naruto-echo"]:
            self.assertTrue(self.db.links(row["id"], row["term"]), row)

    def test_glosses_comparisons_and_verified_characters(self):
        for kw, row in self.terms.items():
            if row["note"]:
                self.assertTrue(self.db.links(*kw), kw)
        for row in self.db.contrasts:
            self.assertTrue(self.db.links(row["a"], row["first"]), row)
            self.assertTrue(self.db.links(row["b"], row["second"]), row)
        for (k, w), records in self.db.examples.items():
            self.assertLessEqual(len(records), 2, (k, w))
            if len(w) == 1:
                self.assertTrue(k.startswith(("ja-", "ko-")) and self.terms[k, w]["note"])
                self.assertTrue(all(x["position"].startswith("核读") for x in records))
        for k, w in [("zh-gear", "近S"), ("zh-disc", "接开盘掉盘"), ("zh-smash", "场内守崖"),
                     ("zh-mario", "吃金币"), ("pt-valorant", "dropa Vandal"), ("pt-cs", "me dropa"),
                     ("ja-trade", "譲"), ("ja-trade", "求"), ("ko-pcbang", "렉")]:
            self.assertTrue(self.terms[k, w]["note"] and self.db.links(k, w), (k, w))

    def test_register_depends_on_context(self):
        use = self.db.usage
        self.assertEqual(set(library.LANG), {self.db.catalog[k]["lang"] for k, _ in use})
        self.assertTrue(all(self.db.links(*pair) for pair in use))
        for pack, word, hint in [("en-party", "LFG", "找队"), ("en-party", "LFM", "补人"),
                                 ("ja-coop", "よろ", "完整"), ("ko-chat", "ㄱㅅ", "감사합니다"),
                                 ("pt-papo", "fds", "粗俗"), ("es-argentina", "avisame", "重音")]:
            self.assertIn(hint, use[pack, word]["guidance"])
        for k, term, audience in [("ru-game", "пиши", "以 ты 相称的人"),
                                  ("ru-game", "пишите", "多人或以 вы 相称的人"),
                                  ("es-mexico", "quieres jugar", "使用 tú 的朋友"),
                                  ("es-mexico", "avísame", "使用 tú 的朋友"),
                                  ("es-argentina", "avisame", "使用 vos 的朋友"),
                                  ("de-chat", "danke dir", "以 du 相称的人"),
                                  ("fr-messages", "stp", "以 tu 相称的人"),
                                  ("fr-messages", "svp", "多人或以 vous 相称的人")]:
            self.assertEqual(use[k, term]["audience"], audience)
            self.assertFalse(use[k, term]["guidance"].startswith(audience.split(" ")[1] + " "))
        self.assertEqual(use["zh-naruto-echo", "我方向键坏了"]["activity"], "熟人玩笑")

    def test_zh_input_choices(self):
        expected = {
            ("zh-yue", "瞓觉"): "fen jiao", ("zh-henan", "两掺"): "liang chan",
            ("zh-guanzhong", "咥面"): "die mian", ("zh-xianfood", "咥面"): "die mian",
            ("zh-beijing", "大栅栏"): "da shi lan", ("zh-tank", "车长"): "che zhang",
            ("zh-railfan", "绿皮车"): "lv pi che", ("zh-go", "胜率"): "sheng lv",
            ("zh-go", "长考"): "chang kao",
            ("zh-kon", "轻音少女"): "qing yin shao nv", ("zh-volley", "中国女排"): "zhong guo nv pai",
            ("zh-naruto-lab", "长按大招"): "chang an da zhao", ("zh-crochet", "长针"): "chang zhen",
            ("zh-chess", "王车易位"): "wang ju yi wei", ("zh-xiangqi", "重炮"): "chong pao",
            ("zh-uma", "重炮"): "zhong pao", ("zh-p5", "新岛冴"): "xin dao ya",
            ("zh-blue", "糸师冴"): "mi shi ya",
            ("zh-xsew", "省道"): "sang dao", ("zh-xsew", "缉线"): "qi xian",
            ("zh-xlibrary", "自助借还"): "zi zhu jie huan", ("zh-xtype", "行距"): "hang ju",
            ("zh-xshots", "多重曝光"): "duo chong bao guang", ("zh-xgps", "重采样"): "chong cai yang",
        }
        for (pack, entry), reading in expected.items():
            with self.subTest(entry=entry, pack=pack):
                self.assertEqual(self.terms[pack, entry]["reading"], reading)
        self.assertEqual(collision.keys("lv pi che"), ("lvpiche", "5874243"))

    def test_zh_same_key_probes(self):
        targets = collision.workset(self.db)
        parts = collision.separate(targets)
        self.assertEqual(sum(map(len, parts)), len(targets))
        self.assertEqual({w: p for part in parts for w, p in part.items()}, targets)
        for part in parts:
            self.assertEqual(len(part), len({collision.keys(py)[1] for py, _ in part.values()}))
            self.assertFalse({"武器", "屋企"} <= part.keys())
        neighbors = collision.completions(self.db, targets)
        self.assertIn("一盅两件", neighbors["一盅"])
        self.assertIn("牧师雕像", neighbors["牧师"])
        self.assertNotIn("武器", neighbors["屋企"])
        self.assertIn("烧卖", neighbors["烧麦"])
        trial = {"烧麦": 7, "稍麦": 7, "烧卖": 3}
        limits = list(collision.prefix_limits(self.db, trial))
        self.assertEqual({(k, w, cap) for k, w, _, cap, _, _ in limits},
                         {("zh-hohhot", "稍麦皮", 3), ("zh-hohhot", "稍麦馆", 3)})

    def test_zh_file_round_trip(self):
        with TemporaryDirectory() as tmp:
            db = chinese.make_source(self.db, Path(tmp) / "data", {})
            for name, expected in [("zh-uma", "zhong pao"), ("zh-xiangqi", "chong pao")]:
                blob = db.merge([name])
                version, rows = library.domain.parse(blob)
                self.assertGreater(version, 0)
                self.assertIn(("重炮", expected), {(w, r) for w, r, n in rows})
            header, files = chinese.check_feed(db)
            self.assertIn(b"zh-naruto-echo", header)
            self.assertEqual(len(files), len(db.catalog))

    def test_chinese_export_matches_interest_feed(self):
        feed = chinese.locale_feed
        with TemporaryDirectory() as tmp:
            db = chinese.make_source(self.db, Path(tmp) / "source", feed.weights(self.db))
            _, bodies = chinese.check_feed(db)
            _, catalog = feed.compile_locales(self.db)
            # The independent Chinese format only includes the phonetic payload and its notes.
            actual = {feed.without_shortcuts(data) for data in catalog.values()
                      if data.startswith(b"PreludeInterest1\t")}
            self.assertEqual(set(bodies.values()), actual)
            for k in ("zh-naruto-lab", "zh-naruto-echo"):
                version, _ = library.domain.parse(db.merge([k]))
                self.assertEqual(version, 2)

    def test_script_keys_and_spelling_identity(self):
        for pack, form, keys in [
                ("fr-fanfic", "œuvre", "oeuvre"), ("de-bahn", "Straßenbahn", "strassenbahn"),
                ("de-ch", "Grüezi", "gruezi"), ("es-grupo", "compañera", "companera"),
                ("pt-rp", "ação", "acao"), ("ru-wt", "самолёт", "самолет"),
                ("ja-rail", "撮り鉄", "toritetsu"), ("ko-transit", "따릉이", "Ekfmddl"),
                ("en-party", "LFG", "lfg")]:
            with self.subTest(pack=pack):
                self.assertEqual(tables.keys_for(pack[:2], self.terms[pack, form]), keys)
        self.assertEqual(adapter.initials("ko", "따릉이"), "Efd")
        for lang, a, b in [("ru", "всё", "все"), ("de", "Maße", "Masse"),
                           ("es", "año", "ano"), ("pt", "avó", "avô"), ("fr", "côte", "cote")]:
            self.assertEqual(adapter.key(lang, a.lower()), adapter.key(lang, b.lower()))
            self.assertNotEqual(adapter.identity(lang, a, a.lower()), adapter.identity(lang, b, b.lower()))
        self.assertNotEqual(adapter.identity("ja", "今日", "きょう"), adapter.identity("ja", "今日", "こんにち"))

    def test_words_and_pair_members(self):
        wanted, hints = adapter.candidates("en", self.db.by_lang["en"])
        self.assertNotIn(("whānau", ""), wanted)
        self.assertIn(("voice", "chat"), hints)
        self.assertIn("en-party", hints["run", "it"][1])
        _, only_phrase = adapter.candidates("en", [self.terms["en-party", "run it back"]])
        self.assertEqual({}, only_phrase)
        self.assertTrue({"en-uscraft", "en-gbcraft"} <= wanted["dc", ""][4])
        for a, b in hints:
            self.assertTrue((a, "") in wanted and (b, "") in wanted)


class Boundaries(unittest.TestCase):
    def test_bad_lexical_rows(self):
        for lang, word, reading in [("zh", "饮茶", "yin"), ("ja", "乗車", "jou sha"),
                                    ("ko", "ㅋㅋ", "ㅋㅋ"), ("en", "whānau", "whānau")]:
            with self.subTest(word=word), self.assertRaises(ValueError):
                library.spell(lang, word, reading)
        with self.assertRaises(ValueError):
            library.typed("en", dict(term="run it back", type="pair", tier="3", reading="", note=""))

    def test_no_unsafe_cells_or_hidden_text(self):
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            for term in ("=NOW()", "+42", "-1", "@name", "a\u202eb", "a\u200bb",
                         "x\ufeffy", "Cafe\u0301", " extra", "a\tb", ""):
                (folder / "terms.tsv").write_text("id\tterm\treading\ttype\ttier\tscene\tnote\n"
                                                   "en-test\t" + term + "\t\tform\t1\ttest\t\n")
                with self.subTest(term=term), self.assertRaises(ValueError):
                    list(library.table("terms", folder))

    def test_source_rules(self):
        for url in ["https://example.org/?utm_source=a", "https://a@b.example/info",
                    "https://example.org/?token=a", "file:///etc/hosts", "https://example.org/a b"]:
            row = dict(site="example.org", id="r" + hashlib.sha256(url.encode()).hexdigest()[:14], url=url)
            with self.subTest(url=url), self.assertRaises(ValueError):
                library.source_ok(row)

    def test_context_preservation(self):
        pairs = {("go", "home"): (3, {"en-a"}), ("go", "fast"): (3, {"en-b"}),
                 ("try", "try"): (2, {"en-a"}), ("try", "again"): (3, {"en-b"})}
        names = {w: w for ab in pairs for w in ab}
        result, new, records = adapter.continuations("en", pairs, b"go\thome\t9\n",
                                                    names, {}, set(), names)
        self.assertEqual(Counter(r[3] for r in records), Counter(existing=1, reserved=1, added=1, repeat=1))
        self.assertEqual(new, [("try", "again", 200)])
        self.assertIn(b"go\thome\t9\n", result)

    def test_core_and_used_slots_protected(self):
        core = [("n", "n", 1)] * adapter.lex.CORE
        names = ["pair", "prompt", "emoji", "ask", "été", "Paris", "next", "suitable"]
        rows = core + [(w, w.lower(), 1) for w in names]
        parts = {"pairs.tsv": b"8192\t8193\t2\n@8193\t8198\t1\n", "emoji.tsv": b"emoji\t1\n"}
        self.assertEqual(adapter.slots("fr", parts, rows, 1, {"ask"}), {8199})
        with self.assertRaises(ValueError):
            adapter.slots("fr", parts, rows, 2, {"ask"})

    def test_no_overwrite_and_archive_integrity(self):
        with TemporaryDirectory() as tmp:
            p = Path(tmp) / "existing"
            p.mkdir()
            sample = p / "中文.tsv"
            sample.write_bytes(b"sentinel")
            with self.assertRaisesRegex(ValueError, "unused"):
                build.build(p, None, 1, True)
            self.assertEqual(sample.read_bytes(), b"sentinel")
            path = p.parent / "existing.zip"
            build.archive(p, path)
            with ZipFile(path) as z:
                self.assertEqual(z.namelist(), ["中文.tsv"])
            with self.assertRaises(FileExistsError):
                build.archive(p, path)
            sample.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "archive differs"):
                build.check_zip(path, p)
            (p / "alias").symlink_to(sample)
            with self.assertRaisesRegex(ValueError, "linked file"):
                build.checksum(p)


if __name__ == "__main__":
    unittest.main()
