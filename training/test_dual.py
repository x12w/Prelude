"""Synthetic test cases for the public-text builders. No downloads or device data."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import chat_links
import dual_eval
import dual_report


class DualSampleTests(unittest.TestCase):
    def test_distinct_opening_reserve(self):
        texts = [["你 好吗", "你好吗", "天气好", "快回家", "请稍等", "明天见", "晚安啦", "号码123"]]
        with patch.object(dual_eval, "sample", return_value=[]), \
                patch.object(dual_eval.jieba, "cut", side_effect=lambda s, **kw: [s]):
            initial = list(dual_eval.tasks(texts, 2))
            expanded = list(dual_eval.tasks(texts, 2, extra_openings=4))
            reversed_expanded = list(dual_eval.tasks([texts[0][::-1]], 2, extra_openings=4))
        self.assertEqual([row for row in expanded if row[1] != "starter_extra"], initial)
        self.assertEqual(reversed_expanded, expanded)
        starts = [r[-1] for r in expanded if r[0] == "empty"]
        self.assertEqual(len(starts), 6)
        self.assertEqual(len(set(starts)), 6)
        self.assertNotIn("号码123", starts)

    def test_same_tail_across_layouts(self):
        examples = [("inside", "我想", "吃饭", ["chi", "fan"], bytes(32)),
                    ("start", "", "老师", ["lao", "shi"], bytes(32))]
        with patch.object(dual_eval, "sample", return_value=examples):
            full = list(dual_eval.tasks([], 2))
            full.append(("chat", "phrase2", "", "woxiangc", "我想吃"))
            nine = list(dual_eval.nine_cases([], 2, full))
        self.assertIn(("inside", "next_word", "我想", "", "吃饭"), full)
        self.assertIn(("inside", "t9_last", "我想", "chif", "吃饭"), nine)
        self.assertIn(("start", "t9_retro", "", "laosh", "老师"), nine)
        self.assertIn(("chat", "t9_phrase2", "", "woxiangc", "我想吃"), nine)
        self.assertFalse(any("next_word" in row[1] for row in nine))
        self.assertEqual(len(nine), len(set(nine)))

    def test_key_history_is_bounded(self):
        examples = [("inside", "我就在这边马上到", "常用", ["chang", "yong"], bytes(32)),
                    ("start", "", "老师", ["lao", "shi"], bytes([3])*32)]
        with patch.object(dual_eval, "sample", return_value=examples):
            rows = list(dual_eval.key_cases([], 2))
        self.assertEqual(len(rows[0][1]), 12)
        self.assertTrue(rows[0][1].isascii())
        self.assertEqual(rows[0][2], "cy")
        self.assertEqual(rows[1], ("start", "", "laoshi"))


class ReportTests(unittest.TestCase):
    def test_pairing_uses_task_and_count(self):
        a = {("start", "last"): (4, 1, 2, 3), ("inside", "last"): (5, 1, 2, 4)}
        b = {("inside", "last"): (5, 2, 4, 5), ("start", "last"): (4, 2, 2, 4)}
        self.assertEqual(list(dual_report.compare("dual", a, b)), [
            ("dual", "start", "last", 4, 1, 2, 2, 2, 3, 4),
            ("dual", "inside", "last", 5, 1, 2, 2, 4, 4, 5)])
        b["start", "last"] = (5, 2, 2, 4)
        with self.assertRaises(ValueError):
            list(dual_report.compare("dual", a, b))
        b.pop(("start", "last"))
        with self.assertRaises(ValueError):
            list(dual_report.compare("dual", a, b))

    def test_reject_malformed_summary(self):
        header = "data\ttask\tn\ttop1\ttop3\ttop5\tshown\n"
        line = "start\tlast\t6\t1\t3\t4\t6\n"
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "stats.tsv"
            path.write_text(header + line, encoding="utf-8")
            self.assertEqual(dual_report.read(path), {("start", "last"): (6, 1, 3, 4)})
            for text in ("", line * 2, "start\tlast\t6\t1\t4\t3\t6\n", "start\tlast\t6\t1\t3\t4\t3\n"):
                path.write_text(header + text, encoding="utf-8")
                with self.assertRaises(ValueError):
                    dual_report.read(path)


class LinkTests(unittest.TestCase):
    def test_support_counts_per_dialogue(self):
        ids = {"我": 0, "我想": 1, "想": 2, "吃": 3}
        with patch.object(chat_links.jieba, "cut", return_value=["我想", "吃"]):
            pairs = chat_links.transitions(["我 想吃", "我想吃！", "我想吃"], ids)
            denied = chat_links.transitions(["验证码，我想吃", "我想吃123", "我想吃@用户"], ids)
        self.assertEqual(pairs, {(-1, 1), (1, 3), (2, 3)})
        self.assertEqual(denied, set())


if __name__ == "__main__":
    unittest.main()
