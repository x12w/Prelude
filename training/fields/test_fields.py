"""Portable regression checks for the fields model. No training corpus required."""
import csv
from collections import Counter
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import struct
import tempfile
import unittest
import zlib

if __package__:
    from .compare import compare, suite
else:
    from compare import compare, suite

ROOT = Path(__file__).resolve().parents[2]


class FieldTests(unittest.TestCase):
    def test_inventory(self):
        path = ROOT / "prediction/fields-zh.bin"
        raw = path.read_bytes()
        manifest = (ROOT / "android/models/prediction.sha256").read_text().splitlines()
        self.assertIn(f"{sha256(raw).hexdigest()}  {path.name}", manifest)
        magic, base, alphabet, count, crc = struct.unpack_from(">4sIIII", raw)
        self.assertEqual(magic, b"PFL1")
        self.assertEqual(base, 255188)
        self.assertTrue(1 <= alphabet <= 8192 and 1 <= count <= 65535 and len(raw) <= 2 << 20)
        self.assertEqual(crc, zlib.crc32(raw[20:]))
        offset = 20
        labels = []
        for _ in range(alphabet):
            index, char, n = struct.unpack_from(">IHB", raw, offset)
            offset += 7
            self.assertLess(index, base)
            self.assertTrue(0x4e00 <= char <= 0x9fff)
            spelling = raw[offset:offset+n].decode("ascii")
            self.assertRegex(spelling, "^[a-z]{1,6}$")
            labels.append((chr(char), spelling))
            offset += n
        self.assertEqual(len(set(labels)), alphabet)
        blocked = re.compile((ROOT / "prediction/exclusions.txt").read_text().strip())
        words, kinds = {}, Counter()
        previous = ""
        for _ in range(count):
            tag, freq, alpha, nine, *scores = raw[offset:offset+12]
            size, kind = tag & 15, tag >> 4
            self.assertTrue(3 <= size <= 12 and 0 <= kind <= 5)
            self.assertTrue(freq > 0 and 0 < nine <= alpha)
            offset += 12
            ids = struct.unpack_from(f">{size}H", raw, offset)
            offset += 2 * size
            text = "".join(labels[i][0] for i in ids)
            self.assertGreater(text, previous)
            self.assertIsNone(blocked.search(text))
            previous = text
            if kind in (0, 5):
                self.assertTrue(any(scores), "context-only record without a continuation")
            if scores[0]:
                self.assertTrue(kind in (1, 2) and size >= 4)
            for n, score in enumerate(scores, 1):
                if score:
                    self.assertTrue(2 <= size - n <= 8)
            words[text] = (" ".join(labels[i][1] for i in ids), scores)
            kinds[kind] += 1
        self.assertEqual(len(raw), offset)
        self.assertEqual(set(kinds), set(range(6)))
        self.assertEqual(words["产品路线图"][0], "chan pin lu xian tu")
        self.assertGreater(words["产品路线图"][1][0], 0)
        self.assertGreater(words["目录页码再对一遍"][1][3], 0)
        self.assertIn("目录页码", words)
        self.assertNotIn("车牌号告诉我", words)
        # Only a local, explicit snapshot can enable these additional checks.
        if snapshot := os.environ.get("PRELUDE_FIELD_SNAPSHOT"):
            root = Path(snapshot)
            for split in ("dev", "test"):
                path = root / "06-预测研究/场景续写" / (split + ".jsonl")
                held = {json.loads(row)["text"] for row in path.read_text().splitlines()}
                self.assertTrue(held.isdisjoint(words), "held-out whole phrase was learned")
            with (root / "07-试用词包/暂缓与原因.tsv").open(encoding="utf-8") as f:
                held = {row["写法"] for row in csv.DictReader(f, delimiter="\t")}
            self.assertTrue(held.isdisjoint(words), "blocked spelling in model")

    def test_published_results(self):
        pins = ROOT / "docs/fields-cases.sha256"
        cases = {Path(line.split()[1]).stem for line in pins.read_text().splitlines()}
        groups = set()
        sizes = Counter()
        with (ROOT / "docs/fields-prediction.tsv").open(encoding="utf-8") as f:
            for row in csv.DictReader(f, delimiter="\t"):
                group = tuple(row[label] for label in ("platform", "replay", "data", "task"))
                self.assertNotIn(group, groups)
                groups.add(group)
                count = int(row["n"])
                sizes[group[:2]] += count
                self.assertGreater(count, 0)
                previous = (0, 0)
                for k in (1, 3, 5):
                    x, y, gain, loss = [int(row[f"top{k}_{metric}"])
                                        for metric in ("base", "new", "added", "lost")]
                    self.assertTrue(previous[0] <= x <= count and previous[1] <= y <= count)
                    self.assertEqual(y - x, gain - loss)
                    self.assertTrue(0 <= gain <= min(y, count - x) and 0 <= loss <= min(x, count - y))
                    previous = x, y
                if group[0] == "desktop":
                    self.assertFalse(group[3].startswith("t9"))
        self.assertEqual(set(sizes), {(p, s) for p in ("android", "desktop", "mobile") for s in cases})
        for key in cases:
            self.assertEqual(sizes["android", key], sizes["mobile", key])
            self.assertGreaterEqual(sizes["mobile", key], sizes["desktop", key])

    def test_suite_pins_and_desktop_filter(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            inputs = root / "sample.tsv"
            inputs.write_text("set\tinitial\t\tnh\t你好\nset\tt9_initial\t\t64\t你好\n", encoding="utf-8")
            pins = root / "pins"
            pins.write_text(sha256(inputs.read_bytes()).hexdigest() + "  sample.tsv\n")
            for prefix in ("", "m-", "d-"):
                for version in ("base", "final"):
                    ranks = "set\tinitial\t1\t1\n"
                    if prefix != "d-":
                        ranks += "set\tt9_initial\t0\t1\n"
                    (root / f"{prefix}{version}-sample.ranks").write_text(ranks)
            self.assertEqual(len(list(suite(root, pins))), 6)
            inputs.write_text("set\tinitial\t\tnh\t你好\n", encoding="utf-8")
            with self.assertRaises(ValueError):
                list(suite(root, pins))

    def test_compare(self):
        with tempfile.TemporaryDirectory() as folder:
            a, b = Path(folder) / "a", Path(folder) / "b"
            a.write_text("set\ttask\t1\t1\nset\ttask\t0\t1\nset\ttask\t3\t1\n")
            b.write_text("set\ttask\t3\t1\nset\ttask\t5\t1\nset\ttask\t0\t1\n")
            empty = Path(folder) / "empty"
            empty.touch()
            with self.assertRaises(ValueError):
                compare(empty, empty)
            counts = compare(a, b)["set", "task"]
            self.assertEqual(counts["n"], 3)
            self.assertEqual(counts[1, "lost"], 1)
            self.assertEqual(counts[5, "added"], 1)
            self.assertEqual(counts[5, "lost"], 1)
            for invalid in ("", "set\tother\t0\t1\n", "set\ttask\t8\t1\n"):
                b.write_text(invalid)
                with self.assertRaises(ValueError):
                    compare(a, b)


if __name__ == "__main__":
    unittest.main()
