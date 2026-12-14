"""Run with jieba 0.42.1 and pypinyin 0.55.0. No downloads, no private messages."""
import collections
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import chat_eval
import chat_prior
import chat_report


class DialogueTasks(unittest.TestCase):
    def test_common_edits(self):
        codes = dict(chat_eval.inputs("start", ["ni", "hao"], bytes(32)))
        self.assertEqual(codes, dict(full="nihao", initials="nh", mixed="nhao", tail="niha",
                                    mixed_tail="nha", miss="nhao", repeat="nnihao", swap="inhao",
                                    neighbor="bihao", t9="nihao"))
        self.assertNotIn("tail", dict(chat_eval.inputs("inside", ["zhi", "chi"], bytes(32))))
        self.assertEqual(dict(chat_eval.inputs("short", ["wo", "zhi", "dao"], bytes(32))),
                         {"initials": "wzd", "full": "wozhidao"})
        self.assertEqual(chat_eval.eligible("情侣"), ["qing", "lv"])
        self.assertIsNone(chat_eval.eligible("我爱"))
        self.assertIsNone(chat_eval.eligible("QQ号"))

    def test_sampling(self):
        dialogs = [["你 好天 气", "你好天气", "电话在这里", "请联系123", "你好 @用户"]]
        with patch.object(chat_eval.jieba, "cut", return_value=["你好", "天气"]):
            a = list(chat_eval.sample(dialogs, 10))
            b = list(chat_eval.sample(dialogs[::-1], 10))
        self.assertEqual(a, b)
        self.assertEqual([r[:3] for r in a], [("start", "", "你好"), ("short", "", "你好天气"),
                                              ("inside", "你好", "天气")])

    def test_pairing(self):
        with tempfile.TemporaryDirectory() as work:
            tasks, old, new, dev = (Path(work, f) for f in ("tasks", "old", "new", "dev"))
            dev.write_text("inside\tmiss\t好\tzhongg\t中国\n", encoding="utf-8")
            tasks.write_text("start\tmiss\t\tnhao\t你好\n"*2 + "start\tmiss\t\tzhongg\t中国\n", encoding="utf-8")
            old.write_text("start\tmiss\t3\t1\n"*2 + "start\tmiss\t1\t1\n")
            new.write_text("start\tmiss\t1\t1\n"*2 + "start\tmiss\t0\t0\n")
            paired = chat_report.compare(tasks, old, new, dev)
            self.assertEqual(paired["all", "start", "typos"], [3, 1, 2, 3, 2, 3, 2, 2, 1])
            self.assertEqual(paired["distinct", "start", "miss"][0], 2)
            self.assertEqual(paired["target_not_in_valid", "start", "miss"][0], 2)
            for invalid in ("", "start\tmiss\t9\t1\n", "start\tmiss\t2\t0\n", "start\tswap\t2\t1\n"):
                new.write_text(invalid)
                self.assertRaises(ValueError, chat_report.compare, tasks, old, new)


class ChatPriors(unittest.TestCase):
    def test_filter(self):
        with patch.object(chat_prior.jieba, "cut", side_effect=lambda s, **kw: [s]):
            votes = chat_prior.observe(["你 好", "你好！", "你好", "密码，好吧", "地址，晚上", "大家，abc",
                                        "早上，1234", "某某@某人", "太"*61, "表外"],
                                       {"你好", "早上", "晚上", "好吧", "大家", "某某", "太"*61})
        self.assertEqual(votes, ({"你好"},)*4)

    def test_priors(self):
        counts = collections.Counter({"你好": 64, "早上": 128, "晚上": 63})
        heads = collections.Counter({"你好": 8, "早上": 7})
        ids = {"你好": 1, "早上": 4, "晚上": 5}
        data = chat_prior.encode(6, ids, counts, heads, [])
        self.assertTrue(data.isascii())
        self.assertEqual(data.decode().splitlines(),
                         ["PreludeChat1\t6\t2\t0", "1\t652829\t7\t4",
                          "4\t" + str(chat_prior.word_hash("早上")) + "\t8\t0"])
        self.assertEqual(data, chat_prior.encode(6, dict(reversed(list(ids.items()))), counts, heads, []))

    def test_replies(self):
        lex = {("早", "zao"): 1, ("上", "shang"): 2, ("好", "hao"): 3,
               ("早上", "zao shang"): 7, ("上好", "shang hao"): 27}
        self.assertEqual(chat_prior.reply_ids("早上好", lex), (7, 3))
        self.assertIsNone(chat_prior.reply_ids("晚上好", lex))
        self.assertEqual(chat_prior.reply_rows(lex, {"早上好": 63, "好好好": 100, "早上": 76}), [])
        self.assertEqual(chat_prior.reply_rows(lex, {"早上好": 64}),
                         ["7 3\t" + str(chat_prior.word_hash("早上好")) + "\t7"])


if __name__ == "__main__":
    unittest.main()
