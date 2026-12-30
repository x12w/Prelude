"""Small, offline tests for the two supplementary dictionaries."""
from pathlib import Path
import hashlib
import struct
import tempfile
import unittest
import zlib

if __package__:
    from . import build, exact, titles
else:
    import build
    import exact
    from training.words.common import titles


class CommonTests(unittest.TestCase):
    def test_written_sources(self):
        with tempfile.TemporaryDirectory() as tmp:
            f = Path(tmp) / 'dict.txt'
            f.write_text('奶酪 72 n\n讨论 600 v\n李某 8 nr\n江门 28 ns\n', encoding='utf-8')
            freq, written = build.general(f)
            self.assertEqual(written, {'奶酪', '讨论'})
            self.assertEqual(freq['江门'], 28)

    def test_frequency_table_binds_the_original_rows(self):
        with tempfile.TemporaryDirectory() as tmp:
            lex, weights = Path(tmp) / 'words', Path(tmp) / 'weights'
            lex.write_bytes(b'a\nb\n')
            values = bytes([1, 255])
            header = struct.pack('>4sIII', b'PFQ1', 2, zlib.crc32(lex.read_bytes()), zlib.crc32(values))
            weights.write_bytes(header + values)
            self.assertEqual(list(build.frequency_delta(lex, weights)), [1, -1])
            lex.write_bytes(b'b\na\n')
            with self.assertRaises(ValueError):
                build.frequency_delta(lex, weights)
            weights.write_bytes(b'PFQ1')
            with self.assertRaises(ValueError):
                build.frequency_delta(lex, weights)

    def test_whole_word_exceptions_require_evidence(self):
        for word in ('宫保鸡丁', '下巴', '尿酸'):
            self.assertTrue(exact.refused(word))
            self.assertFalse(exact.refused(word, documented=True))
        self.assertTrue(exact.refused('鸡巴', documented=True))
        self.assertTrue(exact.refused('傻逼', documented=True))

    def test_attribution_matches_both_glossary_manifests(self):
        notice = build.ROOT / 'licenses/academic-zh.txt'
        self.assertEqual(notice.read_text(encoding='utf-8'), exact.subjects.notices())

    def test_reviewed_readings_and_packaging(self):
        root = build.ROOT
        pins = {name: sha for sha, name in (line.split() for line in
                (root / 'android/models/prediction.sha256').read_text().splitlines())}
        for filename in ('common.tsv', 'exact-zh.bin'):
            contents = (root / 'prediction' / filename).read_bytes()
            self.assertEqual(hashlib.sha256(contents).hexdigest(), pins[filename])
        rows = build.table(root / 'prediction/common.tsv')
        pairs = {(w, py) for w, py, n in rows if int(n) > 0}
        self.assertEqual(len(rows), len(pairs))
        reviewed = build.table(Path(__file__).with_name('readings.tsv'))
        self.assertEqual(len(reviewed), len(dict(reviewed)))
        for word, py in reviewed:
            self.assertIn((word, py), pairs)
            self.assertTrue(exact.lex.good(word, py))


class IndexTests(unittest.TestCase):
    def test_parallel_spellings_require_same_reading_and_distinct_rows(self):
        rows = {
            ('座标', 'zuo biao'): (40, exact.NOMINAL),
            ('坐标', 'zuo biao'): (85, exact.KNOWN),
            ('定位', 'ding wei'): (74, exact.KNOWN),
        }
        names = [('座标定位', 'zuo biao ding wei'), ('定位座标', 'ding wei zuo biao')]
        pairs = [('原点座标、座标', '原点坐标、坐标'), ('极座标', '极坐标')]

        def variants(translations=pairs):
            return sorted(titles.preferred_spellings(rows, names, translations))

        self.assertEqual(variants(), [('坐标定位', 'zuo biao ding wei'), ('定位坐标', 'ding wei zuo biao')])
        self.assertEqual(variants(pairs[:1]), [])
        self.assertEqual(variants([('座标', '坐标、座标')] * 2), [])
        rows['坐标', 'zuo biao'] = 65, exact.KNOWN
        self.assertEqual(variants(), [])
        rows['坐标', 'zuo biao'] = 85, exact.KNOWN
        rows['定位', 'ding wei'] = 74, exact.NOMINAL
        self.assertEqual(variants(), [])
        rows['定位', 'ding wei'] = 74, exact.KNOWN
        rows['座表', 'zuo biao'] = 93, exact.KNOWN
        self.assertEqual(variants(pairs + [('座标', '座表')] * 2), [])
        del rows['坐标', 'zuo biao']
        rows['坐标', 'zuo bian'] = 85, exact.KNOWN
        self.assertEqual(variants(), [])

    def test_shared_bucket_is_deterministic_and_sorted(self):
        rows = {('鸬鹚', 'lu ci'): (4, exact.KNOWN), ('屡次', 'lv ci'): (31, exact.SUPPORTED),
                ('聚乙烯', 'ju yi xi'): (11, exact.TOPIC | exact.NOMINAL)}
        data = exact.pack(rows)
        self.assertEqual(data, exact.pack(dict(reversed(rows.items()))))
        magic, size, crc, ns, np = struct.unpack_from('>4sIIHH', data)
        self.assertEqual((magic, size, crc), (b'PXT1', len(data) - 12, zlib.crc32(data[12:])))
        pos = 16
        for _ in range(ns):
            pos += 1 + data[pos]
        pos += 4 * np
        pool = pos + 4 * (exact.BUCKETS + 1)
        i = exact.bucket('luci')
        self.assertEqual(i, exact.bucket('lvci'))
        self.assertEqual(i, exact.bucket('5824'))
        start, end = struct.unpack_from('>II', data, pos + 4 * i)
        self.assertEqual(end - start, 12)
        self.assertEqual(data[pool + start], 2 | exact.SUPPORTED)
        self.assertGreater(data[pool + start + 1], data[pool + start + 7])
        self.assertEqual(data[pool + start + 6], 2 | exact.KNOWN)

    def test_reject_invalid_records(self):
        for case in [{}, {('略微', 'lve'): (3, 0)}, {('略微', 'lve  wei'): (2, 0)},
                     {('略微', 'lve wei'): (2, exact.TOPIC)}, {('略微', 'lve wei'): (0, 0)},
                     {('略微', 'lve xyz'): (1, 0)}, {('略微', 'lve wei'): (1, 1)}]:
            with self.subTest(case=case), self.assertRaises(ValueError):
                exact.pack(case)


if __name__ == '__main__':
    unittest.main()
