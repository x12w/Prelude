"""Local tests. No signing key, network, large training corpus or Android SDK required."""
import tempfile
import unittest
import unicodedata
from pathlib import Path

from adapt_lexicon import CAP, CODES, SOURCE, continuations, english, remap_pairs, rules, save, terms


class LexiconTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.here = Path(self.tmp.name)

    def test_release_sources(self):
        for code in CODES:
            rows = list(terms(SOURCE, code))
            self.assertGreater(len(rows), 0)
            self.assertGreater(len(list(continuations(SOURCE, code))), 0)
            self.assertEqual(len(rows), len({t.word.lower() for t in rows}))
        japanese = {t.word: t.reading for t in terms(SOURCE, "ja")}
        self.assertEqual("おしかつ", japanese["推し活"])
        self.assertEqual("ぎゅられる", japanese["ギュられる"])

    def test_invalid_entry(self):
        for code, word in [("en", "two-words"), ("ja", "漢字"), ("ja", "単語:abc"),
                           ("ko", "한a"), ("fr", "e\u0301cran"), ("de", "Wort wort"),
                           ("ru", "так\u200bси"), ("pt", "teste:test"), ("es", "a" * 33)]:
            with self.subTest(code=code, word=word):
                save(self.here / (code + ".tsv"), [("work", 3, word)])
                with self.assertRaises(ValueError):
                    list(terms(self.here, code))

    def test_preserve_both_kinds_of_links(self):
        pairs = b"2\t3\t7\n3\t2\t12\n@0\t2\t91\n@3\t2\t40\n"
        mapping = {0: 0, 2: 4, 3: 2}
        words = {"one": 4, "two": 2, "new": 3}
        links = remap_pairs(pairs, mapping, words, [("new", "two", 100)], {3})
        self.assertEqual([(2, 4, 12), (3, 2, 25), (4, 2, 7),
                          ("@0", 4, 91), ("@2", 4, 40), ("@3", 2, 100)], links)
        with self.assertRaises(ValueError):
            remap_pairs(pairs, mapping, words, [("two", "one", 100)], {3})
        with self.assertRaises(KeyError):
            remap_pairs(pairs, {0: 0, 2: 2}, words, [], set())

    def test_retirements_preserve_marked_forms(self):
        for code in CAP:
            drops = list(rules(SOURCE, "retire.tsv", 4, code))
            self.assertEqual(len(drops), len({w for w, _, _ in drops}))
            for word, count, other in drops:
                with self.subTest(code=code, word=word):
                    self.assertLessEqual(int(count), CAP[code])
                    self.assertNotEqual(word, other)
                    self.assertEqual(word, word.lower())
                    if code == "ru":
                        self.assertNotIn("ё", word)
                    elif code != "ko":
                        self.assertTrue(word.isascii())
                        self.assertEqual(word, unicodedata.normalize("NFD", word))

    def test_english_is_additive(self):
        d = self.here
        save(d / "en_words.tsv", [("new", 12000), ("old", 250)])
        save(d / "en_bigram.tsv", [("old", "new", 11)])
        save(d / "en.tsv", [("work", 2, "old word")])
        save(d / "phrases.tsv", [("en", "new", "word", 33)])
        self.assertEqual(("en", 2, 2, 1, 0, 0, 3, 1, 0), english(d, d, d / "out"))
        self.assertEqual("word\t1300\n", (d / "out/delta/en/en_words.tsv").read_text())
        self.assertEqual("new\t12000\nword\t1300\nold\t250\n", (d / "out/english/en_words.tsv").read_text())
        self.assertEqual("new\t12000\nold\t250\n", (d / "en_words.tsv").read_text())
        for pair in [("new", "missing"), ("old", "new")]:
            save(d / "phrases.tsv", [("en", *pair, 30)])
            with self.assertRaises(ValueError):
                english(d, d, d / "fail")
        save(d / "en_bigram.tsv", [("old", str(i), 3) for i in range(24)])
        save(d / "phrases.tsv", [("en", "old", "word", 30)])
        with self.assertRaises(ValueError):
            english(d, d, d / "full")


if __name__ == "__main__":
    unittest.main()
