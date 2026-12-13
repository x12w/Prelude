"""Run with python3 -B training/test_prediction.py. Explicit pinyin requires only the standard library."""
import contextlib
import hashlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import build_prediction as builder
import discover_words as discovery
import spellings


class SpellingTests(unittest.TestCase):
    def test_snapshot(self):
        raw = (builder.ROOT / "spellings.tsv").read_bytes()
        self.assertEqual(spellings.validate(raw).encode(), raw)
        self.assertEqual(spellings.validate(b"PreludeSpellings1\t0\n"), "PreludeSpellings1\t0\n")
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "lexicon.tsv"
            path.write_text("什么\tshen me\t5\n", encoding="utf-8")
            data = "PreludeSpellings1\t1\n什么\tshen me\tshen mo\tword\t-16\n"
            self.assertEqual(spellings.validate(data.encode(), path), data)
            with self.assertRaises(ValueError):
                spellings.validate(data.replace("shen me", "shen mi").encode(), path)

    def test_invalid(self):
        row = "嗯\tn\ten\twhole\t16\n"
        head = "PreludeSpellings1\t1\n"
        for bad in ["", "PreludeSpellings1\t2\n" + row * 2, head + row[:-1], head + row.replace("\n", "\r\n"),
                    head + row.replace("16", "21"), head + row.replace("16", "-81"),
                    head + row.replace("16", "01"), head + row.replace("whole", "regex"),
                    head + row.replace("en", "n"), head + row.replace("en", "a*"),
                    head + row.replace("en", "abcdefg"), head + row.replace("en", "en en"),
                    head + row.replace("\tn\t", "\txxxx\t"), head + row.replace("嗯", "嗯!"),
                    "PreludeSpellings1\t257\n" + row * 257, "x" * spellings.MAX_BYTES + "\n"]:
            with self.assertRaises(ValueError):
                spellings.validate(bad.encode())
        with self.assertRaises(ValueError):
            spellings.validate(b"\xff\n")


class PackTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.source = Path(temp.name) / "source.txt"
        self.out = Path(temp.name) / "words.tsv"

    def publish(self, text, version=None):
        self.source.write_text(text, encoding="utf-8")
        with contextlib.redirect_stdout(io.StringIO()):
            return builder.pack(self.source, self.out, version)

    def test_compatible_examples_and_noop(self):
        for version in (1, 2):
            example = builder.ROOT / "examples" / f"v{version}"
            text = example.with_suffix(".txt").read_text(encoding="utf-8")
            self.assertTrue(self.publish(text))
            self.assertEqual(self.out.read_bytes(), example.with_suffix(".tsv").read_bytes())
            self.assertFalse(self.publish(text))
            header, _, body = self.out.read_bytes().partition(b"\n")
            self.assertEqual(header.split(b"\t")[3].decode(), hashlib.sha256(body).hexdigest())

    def test_example_refresh_without_automatic_pinyin(self):
        examples = builder.ROOT / "examples"
        source = (examples / "extended.txt").read_text(encoding="utf-8")
        additions = (examples / "reviewed-more.txt").read_text(encoding="utf-8")
        with patch.object(builder, "pronounce", side_effect=AssertionError("unexpected automatic pinyin")):
            self.assertTrue(self.publish(source, 20261213))
            initial = self.out.read_bytes()
            self.assertEqual(initial, (examples / "Prelude.tsv").read_bytes())
            self.assertTrue(self.publish(source + additions))
            upgraded = self.out.read_bytes()
            self.assertTrue(upgraded.startswith(b"PreludeWords1\t20261214\t144\t"))
            self.assertEqual(upgraded.partition(b"\n")[2], initial.partition(b"\n")[2] + additions.encode())
            self.assertFalse(self.publish(source + additions))
            self.assertEqual(upgraded, self.out.read_bytes())

    def test_filter_before_write(self):
        self.publish("示例\tshi li\t90\n", 7)
        previous = self.out.read_bytes()
        for invalid in ("", "示例\tshi liyy", "示例\tshi  li", "示例\tshi", "词\tci", "例0\tli ling",
                        "示例\tshi li\t0", "示例\tshi li\t101", "示例\tshi li\n示例\tshi li"):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                self.publish(invalid)
            self.assertEqual(previous, self.out.read_bytes())
        for version in (0, 2**31):
            with self.assertRaises(ValueError):
                self.publish("示例\tshi li", version)
        with self.assertRaises(ValueError):
            builder.pack(self.source, self.source, 1)
        self.assertEqual(previous, self.out.read_bytes())

    def test_truncated_destination(self):
        old = b"PreludeWords1\t4\t8\tabc\n"
        self.out.write_bytes(old)
        with self.assertRaises(ValueError):
            self.publish("计划\tji hua")
        self.assertEqual(old, self.out.read_bytes())

    def test_limit(self):
        words = "".join("词" + chr(0x4e00 + i) + "\tci yu\n" for i in range(5000))
        self.assertTrue(self.publish(words))
        previous = self.out.read_bytes()
        with self.assertRaises(ValueError):
            self.publish(words + "计划\tji hua")
        self.assertEqual(previous, self.out.read_bytes())

    def test_discovery_needs_varied_evidence(self):
        target = "青岚词云"
        text = "\n".join(f"{left}{target}{right}" for left, right in
                          zip("看用读写点开", "结果图表数据"))
        self.source.write_text(text + "\n" + text + "\n凭证密码不外传", encoding="utf8")
        runs = discovery.segments([self.source])
        self.assertEqual(len(runs), 6)
        self.assertEqual([(w, n) for _, w, n in discovery.discover(runs, set())], [(target, 6)])
        self.assertEqual(discovery.discover(runs, {target}), [])
        self.assertEqual(discovery.discover(runs, set(), 7), [])
        self.assertEqual(discovery.discover(["使用青岚词云"] * 2, set()), [])

    def test_draft_requires_review_and_retains_existing_terms(self):
        self.publish("项目\txiang mu\t45\n", 5)
        first = self.out.read_bytes()
        draft, count = discovery.draft("项目\txiang mu\t45\n", [(8, "青岚词云", 12)],
                                       spelling=lambda word: "qing lan ci yun")
        self.assertEqual(count, 1)
        self.assertFalse(self.publish(draft))
        self.assertEqual(self.out.read_bytes(), first)
        self.assertTrue(self.publish(draft.replace("# 青岚词云", "青岚词云")))
        self.assertTrue(self.out.read_bytes().startswith(b"PreludeWords1\t6\t2\t"))
        self.assertIn("项目\txiang mu\t45\n青岚词云\tqing lan ci yun\t30", self.out.read_text(encoding="utf8"))

    def test_discovery_rejects_structured_inputs(self):
        with self.assertRaises(ValueError):
            discovery.segments([self.out])
        for s in ("H\t输入记录", "普通\x00文字"):
            self.source.write_text(s, encoding="utf8")
            with self.assertRaises(ValueError):
                discovery.segments([self.source])


if __name__ == "__main__":
    unittest.main()
