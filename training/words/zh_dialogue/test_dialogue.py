"""Fast checks for classification, turn boundaries, counting and rank evaluation."""

from collections import defaultdict
import json
from pathlib import Path
import shutil
import tempfile
import unittest

import aggregate
import next_word
from common import ROOT, inventory
from evaluation import measures, ok, ranked
from materials import SETS, authored, split_by_scene, writing
from phonetic import NINE, codes, decode, segmentable, source_ids, syllables
from replay import MODEL, brief_rows, cohort, pilot_rows, test_forms as iter_probes
import style_counts


class Counts(unittest.TestCase):
    @unittest.skipUnless(shutil.which('g++'), 'g++ required for next word counter')
    def test_one_segment_per_clause(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'train.lines'
            p.write_text(
                '我 还 以为 你 在，我 还 以为 你 在\n'
                '我 还 以为 你们 在\n我 还 以为 今天 你 在\n'
                '要不 ， 你 在\n我还以为你 在\n要不 我 来 ， 要不 你 来\n',
                encoding='utf-8',
            )
            size, counts = next_word.scan(p, ['我还以为', '要不'], ['你', '你们', '我'], Path(d))
        self.assertEqual(size, 6)
        self.assertEqual(
            counts,
            {
                ('我还以为', '你'): (1, 3),
                ('我还以为', '你们'): (1, 3),
                ('要不', '我'): (1, 1),
                ('要不', '你'): (1, 1),
            },
        )

    def test_intervals(self):
        self.assertEqual(
            [aggregate.bin_lower(n) for n in (0, 1, 7, 8, 15, 16, 31, 32, 1025)],
            [0, 0, 0, 8, 8, 16, 16, 32, 1024],
        )

    def test_no_join_through_unknown_or_removed(self):
        terms = {'谢谢', '不客气', '好', '嗯'}
        raw = [
            ['谢 谢！', '不客气', '谢谢', '不客气'],
            ['谢谢', 'ABC', '好'],
            ['谢谢', '有一点远', '好'],
            ['谢谢，路上注意，好', '嗯！'],
            ['谢谢，嗯，嗯', '嗯？？'],
        ]
        n, (whole, start, end), (pairs, edges, inner), marks = aggregate.tally(raw, terms)
        self.assertEqual(n, (5, 14, 13))
        self.assertEqual(whole['谢谢'], 3)  # The first dialogue contains it twice.
        self.assertEqual(start['谢谢'], 5)
        self.assertEqual(end['好'], 3)
        self.assertEqual(pairs['谢谢', '不客气'], 1)
        self.assertFalse(pairs['谢谢', '好'] or edges['谢谢', '好'] or inner['谢谢', '好'])
        self.assertEqual(inner['谢谢', '嗯'], 1)
        self.assertEqual(edges['好', '嗯'], 1)
        self.assertEqual(marks['谢谢', '含叹号'], 1)
        self.assertIsNone(aggregate.parse_message('你 好@你'))
        self.assertIsNone(aggregate.parse_message('你' * 97))
        self.assertIsNone(aggregate.parse_message('！。。。'))
        self.assertEqual(aggregate.end_mark('好？？！'), '含问号')
        self.assertEqual(aggregate.end_mark('好～'), '波浪号')
        self.assertEqual(aggregate.end_mark('好。'), '其他标点')
        self.assertEqual(aggregate.end_mark('好。。'), '点列')

    def test_order_and_styles(self):
        cases = [
            ['谢谢', '不客气', '哈哈哈', '好哈，哈哈！', 'abc', '好'],
            ['真的吗？', '嗯嗯', '真的吗？', '嗯嗯'],
            ['123', '嗯嗯'],
        ]
        pos, style, matrix, signals, events = style_counts.tally(cases, {'不客气', '好', '嗯嗯'})
        self.assertEqual([pos[k] for k in style_counts.BOUNDARIES], [2, 6, 2])
        self.assertEqual(style['紧邻后条', '连写哈', '全句连写哈'], 1)
        self.assertEqual(style['紧邻后条', '连写哈', '末尾连写哈'], 1)
        self.assertEqual(style['紧邻后条', '同字三连', '有同字三连'], 1)
        self.assertEqual(matrix['尾标', '含问号', '无尾标'], 2)
        self.assertEqual(events['尾标', '含问号', '嗯嗯'], 1)
        self.assertEqual(signals['末尾字串', '谢谢'], 1)
        self.assertFalse(events['尾标', '含叹号', '好'])
        self.assertEqual(sum(matrix.values()), 18)

    @unittest.skipUnless(shutil.which('g++'), 'g++ required for position counter')
    def test_word_and_clause_bounds(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / 'train.lines'
            path.write_text('谢谢 你， 谢谢 你\n谢谢你 好\n谢谢，你\n好 谢谢\n', encoding='utf-8')
            summary, stats = aggregate.scan(
                ['谢谢', '谢谢你', '谢你', '你你', '谢谢谢谢', '你谢'], path, Path(d)
            )
        self.assertEqual(summary, (4, 6, 16))
        self.assertEqual(stats['谢谢'], (4, 3, 3, 2, 1))
        self.assertEqual(stats['谢谢你'], (2, 2, 2, 1, 1))
        self.assertEqual(stats['谢你'], (2, 0, 0, 1, 0))
        self.assertEqual(stats['你谢'], (0, 0, 0, 0, 0))


class ReadingsAndSamples(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.forms = inventory()
        cls.py = dict(syllables(cls.forms))
        cls.base = source_ids(ROOT / 'data/lexicon.tsv')
        cls.psr = decode(ROOT / MODEL, cls.base)

    def test_key_aliases(self):
        self.assertEqual(self.py['何意味'][0], ['he yi wei'])
        self.assertEqual(self.py['谁'][0], ['shei', 'shui'])
        self.assertEqual(self.py['没收到'][0][0], 'mei shou dao')
        self.assertEqual(self.py['睡不着'][0][0], 'shui bu zhao')
        self.assertIn('唔該', self.forms)
        self.assertNotIn('唔該', self.py)
        self.assertNotIn('hyw', self.py)
        self.assertNotIn('何意味？', self.py)
        variants = codes('he yi wei')
        self.assertEqual(
            [variants[n] for n in ('full', 'initial', 'mixed', 'first')],
            ['heyiwei', 'hyw', 'heyiw', 'heyw'],
        )
        self.assertEqual(variants['t9'].translate(NINE), '4394934')
        self.assertEqual(variants['t9_initial'].translate(NINE), '499')
        self.assertTrue(segmentable('何意味', 'he yi wei', set(self.base)))
        self.assertFalse(segmentable('何意味', 'he yi wei', {('何', 'he'), ('意味', 'yi wai')}))

    def test_cases_and_groups(self):
        queries = list(iter_probes(self.forms, self.py))
        self.assertTrue(any(q[-1] == '何意味' for q in queries))
        self.assertFalse(any(q[-1] == '哈哈哈' for q in queries))
        self.assertFalse(any(q[1] == 'first' and len(q[-1]) == 2 for q in queries))
        proposals = pilot_rows()
        groups = [
            {r['写法'] for r in cohort(proposals, k)}
            for k in ('single', 'compact', 'small', 'expanded', 'brief')
        ]
        self.assertEqual(list(map(len, groups)), [1, 16, 32, 238, 28])
        self.assertTrue(groups[0] < groups[1] < groups[2] < groups[3])
        self.assertFalse(groups[3] & groups[4])
        self.assertTrue(all(len(r['写法']) == 2 for r in brief_rows()))
        self.assertTrue(len(self.psr) <= 8192)

    def test_samples(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            info = {}
            aliases, families = writing(root, info, self.forms, self.py)
            self.assertIn('何意味', aliases['hyw']['释读'])
            self.assertIn('何意味这是', families)
            authored(root, info, self.py)
            for kind in ['接话', '续写']:
                entries = [
                    json.loads(x)
                    for p in sorted((root / SETS / kind).glob('*.jsonl'))
                    for x in p.read_text(encoding='utf-8').splitlines()
                ]
                groups = defaultdict(set)
                for row in entries:
                    groups[row['topic'], row['scene']].add(row['split'])
                    if kind == '接话':
                        self.assertEqual(len(set(row['alternatives'])), 3)
                        self.assertEqual(
                            set(row),
                            {
                                'topic',
                                'scene',
                                'id',
                                'split',
                                'interlocutor',
                                'situation',
                                'other_message',
                                'alternatives',
                            },
                        )
                    else:
                        self.assertGreaterEqual(len(row['left_context']), 2)
                        self.assertTrue(all(1 <= len(x) <= 4 for x in row['acceptable_suffixes']))
                self.assertTrue(all(len(v) == 1 for v in groups.values()))
                self.assertEqual(len(entries), info['dialogues' if kind == '接话' else 'prefixes'])
                self.assertEqual(len(entries), len({r['id'] for r in entries}))
                self.assertEqual({r['split'] for r in entries}, {'train', 'dev', 'test'})

    def test_punctuation_does_not_split_prompts(self):
        items = [{'主题': '问候', '场景': x, '对方发言': x} for x in ('好啊', '好啊？', '你好')]
        with self.assertRaisesRegex(ValueError, 'identical prompt'):
            split_by_scene(items, '对方发言')

    def test_bad_binary(self):
        with tempfile.TemporaryDirectory() as d:
            file = Path(d) / 'bad.bin'
            file.write_bytes(b'FOO!' + bytes(8))
            with self.assertRaisesRegex(ValueError, 'invalid PSR1'):
                decode(file, self.base)


class Results(unittest.TestCase):
    def test_wins_and_losses(self):
        metrics = measures([[0, 1], [1, 2], [6, 4], [1, 0], [3, 5], [0, 0]], 1)
        self.assertEqual(metrics, [6, 1, 2, 4, 2, 1, 1, 2])
        self.assertFalse(ok(0) or ok(6))
        self.assertTrue(ok(5))

    def test_incorrect_top(self):
        q = ('主读', 'initial', '', 'hyw', '何意味')
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'bad.ranks'
            p.write_text(
                '\t'.join([*q, 'hyw', '1', '还以为', '何意味', '', '', '']) + '\n', encoding='utf-8'
            )
            with self.assertRaisesRegex(ValueError, 'rank mismatch'):
                list(ranked(p, [q]))


if __name__ == '__main__':
    unittest.main()
