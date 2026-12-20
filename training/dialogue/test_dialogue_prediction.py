"""Offline checks for the shipped files and the paired replay format. Standard library only."""
from collections import Counter, defaultdict
import csv
from hashlib import sha256
from pathlib import Path
import re
import struct
import tempfile
import unittest
import zlib

if __package__:
    from .report import FIELDS, outcome, paired
    from .trials import table
else:
    from report import FIELDS, outcome, paired
    from trials import table

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
MODELS = ROOT / 'prediction'
BLOCK = re.compile((MODELS / 'exclusions.txt').read_text(encoding='utf-8').strip())


class InventoryTests(unittest.TestCase):
    def test_manifest(self):
        pins = dict(reversed(row.split()) for row in
                    (ROOT / 'android/models/prediction.sha256').read_text().splitlines())
        for name in ('aligned-zh.bin', 'dialogue-zh.bin', 'dialogue-next.bin', 'dialogue-split.onnx'):
            with self.subTest(name=name):
                self.assertEqual(sha256((MODELS / name).read_bytes()).hexdigest(), pins[name])

    def test_phrase_inventory(self):
        data = (MODELS / 'dialogue-zh.bin').read_bytes()
        magic, size, alphabet, count, checksum = struct.unpack_from('>4s4I', data)
        self.assertEqual((magic, size), (b'PDL1', 255188))
        self.assertEqual(checksum, zlib.crc32(data[20:]))
        offset = 20
        symbols = []
        for _ in range(alphabet):
            lex_id, han, n = struct.unpack_from('>IHB', data, offset)
            offset += 7
            self.assertLess(lex_id, size)
            self.assertRegex(data[offset:offset+n], b'^[a-z]{1,6}$')
            symbols.append(chr(han))
            offset += n
        words = {}
        for _ in range(count):
            tag, freq, alphabetic, digits, *endings = data[offset:offset+8]
            length, kind = tag & 15, tag >> 4
            self.assertTrue(2 <= length <= 10 and kind <= 5 and freq)
            self.assertLessEqual(digits, alphabetic)
            self.assertTrue(all(not q or 2 <= length-i <= 8 for i, q in enumerate(endings, 1)))
            ids = struct.unpack_from(f'>{length}H', data, offset+8)
            text = ''.join(symbols[i] for i in ids)
            self.assertRegex(text, '^[一-鿿]{2,10}$')
            self.assertNotRegex(text, BLOCK)
            words[text] = kind
            offset += 8 + 2*length
        self.assertEqual(offset, len(data))
        self.assertEqual(len(words), count)
        self.assertEqual(list(words), sorted(words))
        # Only vetted text is allowed here. A term that occurs exclusively
        # in an analysis row cannot be elevated by the hand-written list.
        reviewed = set()
        analysis = set()
        with (HERE.parent / 'words/zh_dialogue/inventory.tsv').open(encoding='utf-8') as f:
            for row in csv.DictReader(f, delimiter='\t', quoting=csv.QUOTE_NONE):
                if row['适用'] == '仅分析':
                    analysis.update(row['写法'].split())
                elif row['适用'] in ('日常', '轻松') and row['位置'] in ('可独立', '常作开头', '句内', '句尾'):
                    reviewed.update(row['写法'].split())
        restricted = analysis - reviewed
        self.assertFalse(words.keys() & restricted)
        seen = set()
        for line in (HERE / 'phrases.txt').read_text(encoding='utf-8').splitlines():
            if not line or line.startswith('#'):
                continue
            group, *items = line.split()
            kind = {'daily': 3, 'trend': 4, 'recent': 5}[group]
            for item in items:
                self.assertNotIn(item, seen)
                seen.add(item)
                if item not in restricted:
                    self.assertEqual(words.get(item), kind, item)
        self.assertTrue({'夯爆了', '我在地铁上', '今天晚上吃什么'} <= seen)

    def test_continuation_vocabulary(self):
        data = (MODELS / 'dialogue-next.bin').read_bytes()
        magic, checksum, size = struct.unpack_from('>4sII', data)
        self.assertEqual(magic, b'PDC1')
        self.assertEqual(checksum, zlib.crc32(data[8:]))
        labels = data[12:12+size].decode('utf-8').splitlines()
        self.assertEqual(len(labels), 12286)
        self.assertEqual(len(labels), len(set(labels)))
        for label in labels:
            self.assertRegex(label, '^[一-鿿]{1,4}$')
            self.assertNotRegex(label, BLOCK)
        self.assertEqual(struct.unpack_from('>4s5I', data, 12+size),
                         (b'PLG1', len(labels)+2, 96, 192, 16, 0))


class ReplayTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.files = [Path(temp.name) / n for n in ('cases', 'before', 'after')]
        self.files[0].write_text('demo\tfull\t\tzaijian\t再见\ndemo\tfull\t\tzaoan\t早安\n')
        digest = 'a' * 16
        first = f'demo\tfull\t1\t1\t0\t1\t1\t-\t{digest}\n'
        sixth = f'demo\tfull\t0\t1\t1\t2\t6\t-\t{digest}\n'
        self.files[1].write_text(first + sixth)
        self.files[2].write_text(sixth + first.replace(digest, 'b'*16))

    def test_paired_gains_losses(self):
        rows = list(paired(*self.files, split_sources=True))
        self.assertEqual(len(rows), 2)
        for source, task, *values in rows:
            self.assertIn(source, ('demo', 'all'))
            self.assertEqual(task, 'full')
            counts = dict(zip(FIELDS, values, strict=True))
            self.assertEqual(counts['n'], 2)
            self.assertEqual(counts['target_chars'], 4)
            self.assertEqual(counts['changed_lists'], 1)
            self.assertEqual(counts['after_found'], 2)
            self.assertEqual(counts['gained5'], 1)
            self.assertEqual(counts['lost5'], 1)
            self.assertEqual(counts['after1'], 1)

    def test_refuses_truncated_and_mismatched_replays(self):
        path = self.files[2]
        full = path.read_text()
        for text in ('', full.splitlines()[0], full.replace('demo', 'test'), full.replace('full', 'initial'),
                     full.replace('a'*16, 'a'*64), full + full):
            path.write_text(text)
            with self.assertRaises(ValueError):
                list(paired(*self.files))

    def test_refuses_inconsistent_outcomes(self):
        for numbers in (['2', '1', '0', '1', '1'], ['0', '0', '1', '3', '0'],
                        ['1', '1', '0', '0', '1'], ['0', '1', '-1', '0', '0']):
            with self.assertRaises(ValueError):
                outcome(['test', 'full', *numbers, '-', 'f'*64])


class TrialTests(unittest.TestCase):
    def test_only_exact_reviewed_entries_are_exported(self):
        cases = [('recent', task, '', 'shoucuo', '手搓') for task in ('full', 't9')]
        cases.append(('recent', 'next', '手', '', '搓'))

        def result(pos):
            return [[name, task, str(pos if pos <= 5 else 0), '1', '1', '8', str(pos), '-', 'f'*16]
                    for name, task, *_ in cases]

        ranks = [result(2), result(6), result(0)]
        header, row = table(cases, cases, ranks)
        self.assertEqual(len(row), len(header))
        self.assertEqual(row[:5], ['近期', '手搓', 'shoucuo', '2', '6'])
        self.assertEqual(row[5:11], ['—', '—', '—', '7468 286', '2', '未列出'])
        for changed in [cases[:-1], cases[::-1], cases + cases,
                        [('recent', 'full', '', 'shoucuo', '受挫'), *cases[1:]]]:
            with self.assertRaises(ValueError):
                list(table(cases, changed, ranks))
        with self.assertRaises(ValueError):
            list(table(cases, cases, ranks[:2]))
        with self.assertRaises(ValueError):
            list(table(cases, cases, [*ranks[:2], ranks[2][::-1]]))


class PublishedResultsTests(unittest.TestCase):
    def test_android_release_replay(self):
        # The two reports use different baselines but measure the same final engine.
        def read_android(name):
            rows = {}
            with (ROOT / 'docs' / name).open(encoding='ascii') as f:
                table = csv.DictReader(f, delimiter='\t')
                self.assertEqual(table.fieldnames, ['profile', 'suite', 'source', 'task', *FIELDS])
                for row in table:
                    if row['profile'] != 'android':
                        continue
                    key = row['suite'], row['source'], row['task']
                    self.assertNotIn(key, rows)
                    values = {field: int(row[field]) for field in FIELDS}
                    for k in ('1', '3', '5'):
                        self.assertEqual(values['before' + k] + values['gained' + k]
                                         - values['lost' + k], values['after' + k], key)
                    rows[key] = {field: value for field, value in values.items()
                                 if field in ('n', 'target_chars') or field.startswith('after')}
            return rows

        replay = read_android('android-0.2.14-replay.tsv')
        self.assertEqual(sum(row['n'] for (_, source, _), row in replay.items()
                             if source == 'all'), 79560)
        suites = {key[0] for key in replay}
        self.assertEqual(len(suites), 8)
        published = read_android('dialogue-prediction.tsv')
        self.assertEqual(replay, {key: row for key, row in published.items() if key[0] in suites})

    def test_source_sums_and_matched_cases(self):
        docs = ROOT / 'docs'
        suites = set()
        for line in (docs / 'dialogue-cases.sha256').read_text(encoding='ascii').splitlines():
            self.assertRegex(line, r'^[a-f0-9]{64}  [a-z0-9-]+\.tsv$')
            name = line.split()[1][:-4]
            self.assertNotIn(name, suites)
            suites.add(name)
        self.assertTrue({'test-chat', 'test-brief', 'test-compose', 'test-unseen', 'external', 'coverage'} <= suites)
        parts, totals, profiles = defaultdict(Counter), {}, defaultdict(dict)
        with (docs / 'dialogue-prediction.tsv').open(encoding='ascii') as f:
            table = csv.DictReader(f, delimiter='\t')
            self.assertEqual(table.fieldnames, ['profile', 'suite', 'source', 'task', *FIELDS])
            for row in table:
                engine, suite, name, task = (row[s] for s in table.fieldnames[:4])
                key = engine, suite, task
                self.assertNotIn(None, row)
                values = {field: int(row[field]) for field in FIELDS}
                self.assertGreater(values['n'], 0)
                self.assertGreaterEqual(min(values.values()), 0)
                self.assertLessEqual(values['changed_lists'], values['n'])
                for version in ('before', 'after'):
                    hits = [values[version + s] for s in ('1', '3', '5', '_found', '_shown')]
                    self.assertEqual(hits + [values['n']], sorted(hits + [values['n']]))
                for k in ('1', '3', '5'):
                    before, after = values['before'+k], values['after'+k]
                    gained, lost = values['gained'+k], values['lost'+k]
                    self.assertEqual(before + gained - lost, after)
                    self.assertLessEqual(lost, before)
                    self.assertLessEqual(gained, values['n'] - before)
                identities = profiles[engine]
                self.assertNotIn((suite, name, task), identities)
                identities[suite, name, task] = values['n'], values['target_chars']
                if name == 'all':
                    totals[key] = values
                else:
                    parts[key].update(values)
        self.assertEqual(set(profiles), {'android', 'desktop', 'mobile'})
        self.assertEqual({key[1] for key in totals}, suites)
        self.assertEqual(profiles['android'], profiles['desktop'])
        self.assertEqual(profiles['android'], profiles['mobile'])
        self.assertEqual(totals, parts)


if __name__ == '__main__':
    unittest.main()
