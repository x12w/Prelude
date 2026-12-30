"""Offline regression tests for the Chinese opt-in word packs."""
import csv
import json
from pathlib import Path
import re
import tempfile
import unittest

import domain as d
import qa


class EvaluationCacheTests(unittest.TestCase):
    def test_optional_prediction_tables_are_fingerprinted(self):
        source = (qa.JVM / 'PredictionEval.java').read_text(encoding='utf-8')
        loaded = set(re.findall(r'Paths\.get\(args\[2\],\s*"([^"]+)"\)', source))
        self.assertIn('nine-order.bin', loaded)
        self.assertFalse(loaded.difference(qa.PREDICTION_INPUTS))


class FormatTests(unittest.TestCase):
    sample = [('摸头村', 'mo tou cun', 20), ('青水', 'qing shui', 6)]

    def test_reference_pack(self):
        # The example shipped by the project is the reference for the byte format.
        data = (d.ROOT / 'prediction/examples/v1.tsv').read_bytes()
        version, rows = d.parse(data)
        self.assertEqual(d.encode(rows, version), data)
        self.assertEqual(d.parse(d.encode(self.sample, 3)), (3, self.sample))

    def test_reject_noncanonical_bytes(self):
        data = d.encode(self.sample, 1)
        body = data.partition(b'\n')[2]
        for invalid in (b'', data[:-1], b'\xef\xbb\xbf'+data, data.replace(b'\n', b'\r\n'),
                        data+b'\n', data.replace(b'\t20\n', b'\t21\n'), data.replace(b'\t2\t', b'\t1\t'),
                        data.replace(b'Words1', b'Words2'), data.replace(b'\t1\t', b'\t01\t'),
                        d.encode_pack(body+body, 1), d.encode_pack(body+b'\xff\n', 1),
                        d.encode_pack(body.replace(b'\n', b'\r\n'), 1), b'p'*(d.MAX_BYTES+1)):
            with self.subTest(invalid=invalid[:18]):
                with self.assertRaises(ValueError):
                    d.parse(invalid)

    def test_reject_invalid_rows(self):
        for w, py, wt in (('鼬','you',1), ('A忍','a ren',1), ('小䴙䴘','xiao pi ti',1),
                          ('一二三四五六七八九','yi er san si wu liu qi ba jiu',2),
                          ('摸头','mo',30), ('摸头','mo  tou',10), ('摸头','mo tou3',10),
                          ('摸头','mo abc',10), ('摸头','Mo tou',10), ('摸头','mo tou',0),
                          ('摸头','mo tou',101), ('摸头','mo tou','030')):
            with self.subTest(word=w, reading=py, weight=wt):
                with self.assertRaises(ValueError):
                    d.encode([(w, py, wt)], 1)
        for version in (0, -1, d.MAX_VERSION+1):
            with self.assertRaises(ValueError):
                d.encode(self.sample, version)

    def test_protected_merge_and_versions(self):
        a = ('平和', 'ping hu', 7)
        b = ('平和', 'ping he', 50)
        self.assertEqual(d.parse(d.combine([[a], [b]])), (1,[b]))
        self.assertEqual(d.parse(d.combine([[b]], (7,[a]))), (7,[a]))
        merged = d.combine([[b, *self.sample]], (7,[a]))
        self.assertEqual(d.parse(merged), (8,[a,*self.sample]))
        for version in (6,7):
            with self.assertRaises(ValueError):
                d.combine([self.sample], (7,[a]), version)
        with self.assertRaises(ValueError):
            d.combine([self.sample], (d.MAX_VERSION,[a]))

    def test_no_truncation(self):
        with self.assertRaises(ValueError):
            d.encode([], 1)
        terms = [('词'+chr(0x4e00+i), 'ci yi', 1) for i in range(d.MAX_WORDS)]
        data = d.combine([terms, terms])
        self.assertEqual(len(d.parse(data)[1]), d.MAX_WORDS)
        with self.assertRaisesRegex(ValueError, '5001'):
            d.combine([terms,[self.sample[0]]])

    def test_no_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/'new.tsv'
            data = d.encode(self.sample, 1)
            d.new_file(path, data)
            with self.assertRaises(FileExistsError):
                d.new_file(path, d.encode(self.sample, 2))
            self.assertEqual(path.read_bytes(), data)
            self.assertEqual(list(path.parent.iterdir()), [path])


class DatasetTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.lib = d.Lexicons()

    def test_readings_in_context(self):
        entries = {(k, w): py for k, rows in self.lib.entries.items() for w, py, _ in rows}
        for k,w,reading in [('detective','平和','ping he'), ('riichi','平和','ping hu'),
                            ('naruto','疾风传','ji feng zhuan'), ('naruto-duel','蹭豆','ceng dou'),
                            ('naruto-anime','佐助夺还篇','zuo zhu duo huan pian'),
                            ('genshin','八重神子','ba chong shen zi')]:
            self.assertEqual(entries[k,w], reading)

    def test_speech_evidence_and_mixed_forms(self):
        lib = self.lib
        self.assertTrue(lib.notes['naruto-memes','摸头村'])
        for k, meta in lib.catalog.items():
            if meta['category'] in ('玩家口语','同好口语'):
                for w, _, _ in lib.entries[k] + lib.extras[k]:
                    self.assertTrue(lib.evidence.get((k,w)), f'{k}/{w}')
        self.assertIn('高招S', {w for w,_,_ in lib.extras['naruto-daily']})
        self.assertNotIn(('naruto-daily','高招S'), lib.meta)
        self.assertIn(('convention-talk','老师可以集个邮吗'), lib.meta)

    def test_glossary_links_and_import_boundary(self):
        lib = self.lib
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/'glossary.tsv'
            d.write_glossary(lib, 'naruto-speech', path)
            with path.open(encoding='utf-8') as f:
                rows = list(csv.DictReader(f, delimiter='\t', quoting=csv.QUOTE_NONE))
        words = {r['词条']:r for r in rows}
        self.assertEqual(len(words), len(rows))
        pack = d.parse(lib.merge(['naruto-speech']))[1]
        self.assertEqual({r['词条'] for r in rows if r['状态']=='可导入'}, {w for w, _, _ in pack})
        for term, py, weight in pack:
            r = words[term]
            self.assertEqual((r['无调拼音'], r['权重'], r['另存原因']), (py, str(weight), ''))
        self.assertEqual(words['NSDD']['状态'], '另存')
        self.assertIn('你上大当', words['NSDD']['释义'])
        for w, r in words.items():
            key = r['包ID'], w
            self.assertTrue(r['释义'])
            self.assertEqual([r['公开用例'+str(i+1)] for i in range(int(r['用例数']))],
                             [lib.sources[sid][3] for sid, _, _ in lib.evidence[key]])

    def test_order_and_selection(self):
        lib = self.lib
        a = lib.merge(['naruto-all', 'naruto-speech', 'naruto'])
        self.assertEqual(a, lib.merge(['naruto', *lib.bundles['naruto-speech']['members']]))
        self.assertEqual(lib.merge(['riichi','detective']), lib.merge(['detective','riichi']))
        with self.assertRaises(ValueError):
            lib.merge([])
        with self.assertRaises(ValueError):
            lib.merge(['../invalid'])
        with self.assertRaises(ValueError):
            lib.merge(list(lib.catalog))

    def test_reproducible_and_verified(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)/'out'
            first = d.write_catalog(self.lib, out)
            self.assertEqual(d.verify(out), first)
            self.assertEqual(d.write_catalog(d.Lexicons(out/'data'), Path(tmp)/'again'), first)
            with self.assertRaises(ValueError):
                d.write_catalog(self.lib, out)
            with (out/'组合目录.tsv').open(encoding='utf-8') as stream:
                ids = [row['组合ID'] for row in csv.DictReader(stream, delimiter='\t')]
            self.assertEqual(ids, list(self.lib.bundles))
            path = out/'packs/naruto.tsv'
            data = path.read_bytes()
            path.write_bytes(data[:-1])
            with self.assertRaises(ValueError):
                d.verify(out)
            path.write_bytes(data)
            index = out/'catalog.json'
            obj = json.loads(index.read_bytes())
            obj['counts']['words'] += 1
            index.write_text(json.dumps(obj), encoding='utf-8')
            with self.assertRaises(ValueError):
                d.verify(out)
            index.write_text(json.dumps(first), encoding='utf-8')
            (out/'口语用例.tsv').write_bytes(b'')
            with self.assertRaises(ValueError):
                d.verify(out)


if __name__ == '__main__':
    unittest.main()
