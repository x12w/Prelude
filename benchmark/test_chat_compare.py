"""Verify whole-message scoring without loading dictionaries or model files."""
import unittest
import zlib
from unittest.mock import patch

import chat_compare as chat
import chat_device as device


class Stub:
    def __init__(self, options, reply='0'):
        self.options = options
        self.reply = reply
        self.calls = []

    def ask(self, mode, *args):
        self.calls.append((mode, *args))
        if mode == 'start':
            return 'ok'
        if mode == 'time':
            return '\t'.join(['42'] * len(args[-1]))
        if mode == 'pick':
            return self.reply
        raise AssertionError(mode)

    def list(self):
        return self.options

    def close(self):
        pass


class ChatCompareTest(unittest.TestCase):
    def setUp(self):
        self.case = dict(id='a', domain='message', scheme='t9_initial', context='', keys='556',
                         target='见了面', weight=7)

    def test_text_and_consumption(self):
        client = Stub([('见了面', 2), ('见面', 3), ('见了面', 3)])
        self.assertEqual(chat.replay(client, self.case)[1], 3)
        self.assertEqual(client.calls, [('start', 1, '', '556'), ('pick', 2)])
        with self.assertRaises(ValueError):
            chat.replay(Stub([('见了面', 3)], '1'), self.case)

    def test_paired_weighting(self):
        before, after = Stub([('见了面', 1)]), Stub([('见了面', 3)], 'ok')
        with patch.object(chat.run, 'Adapter', side_effect=[before, after]):
            results = chat.compare(['old', 'new'], [self.case], typed=True)
        self.assertEqual(after.calls[0], ('time', 1, '', '556'))
        self.assertEqual(results['t9_initial_short']['gained_1'], 1)
        self.assertEqual(results['t9_initial_message_weighted']['new_5'], 7)
        self.assertEqual(results['t9_initial_weighted']['changed_1'], 7)
        self.assertEqual(results['t9_initial_weighted']['old_5'], 0)

    def test_nine_candidate_boundary_with_two_pages(self):
        hit = ('见了面', 3)
        others = [('见面', 3)] * 9
        clients = [Stub(others + [hit]), Stub(others[:8] + [hit])]
        with patch.object(chat.run, 'DEPTH', 18), patch.object(chat.run, 'Adapter', side_effect=clients):
            row = chat.compare(['old', 'new'], [self.case])['t9_initial']
        self.assertEqual((row['old_9'], row['new_9'], row['gained_9']), (0, 1, 1))
        self.assertEqual((row['old_18'], row['new_18']), (1, 1))

    def test_cutoffs_do_not_double_count_or_exceed_depth(self):
        for depth in (6, 9):
            with self.subTest(depth=depth), patch.object(chat.run, 'DEPTH', depth):
                with patch.object(chat.run, 'Adapter', side_effect=[Stub([('见了面', 3)]), Stub([])]):
                    row = chat.compare(['old', 'new'], [self.case])['t9_initial']
                self.assertEqual(row[f'lost_{depth}'], 1)
                self.assertEqual('old_9' in row, depth == 9)

    def test_cpu_is_measured_after_warmup(self):
        sample = dict(self.case, keys='9' * 10)
        with patch.object(chat.run, 'Adapter', side_effect=[Stub([]), Stub([])]), \
                patch.object(chat, 'process_cpu', side_effect=[2., 1., 2.01, 1.005]):
            data = chat.timing(['old', 'new'], [sample], 't9_initial', 1, 1)
        self.assertEqual(data['old_all']['mean_cpu_us'], 1000)
        self.assertEqual(data['new_all']['mean_cpu_us'], 500)

    def test_timing_excludes_context_and_short_keys(self):
        long = dict(self.case, keys='5' * 11)
        with_context = dict(long, context='上文')
        with self.assertRaises(ValueError):
            chat.timing([], [self.case, with_context], 't9_initial', 1, 1)
        a, b = Stub([]), Stub([])
        with patch.object(chat.run, 'Adapter', side_effect=[a, b]):
            data = chat.timing(['old', 'new'], [self.case, long, with_context], 't9_initial', 1, 2)
        self.assertEqual(data['old_long']['count'], 10)
        self.assertEqual(data['new_all']['count'], 22)
        self.assertEqual(data['new_last']['p95_us'], 42)
        self.assertEqual(a.calls, b.calls)


class DeviceTimingTest(unittest.TestCase):
    keys = ['2345678923']
    log = """INSTRUMENTATION_STATUS: microseconds=12/30,10/80,20/51,60/73
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_RESULT: total-cpu-ms=42
INSTRUMENTATION_RESULT: sample-crc=%d
INSTRUMENTATION_RESULT: long-count=4
INSTRUMENTATION_RESULT: all-count=10
INSTRUMENTATION_CODE: -1
""" % zlib.crc32(keys[0].encode('ascii'))

    def test_matches_desktop_sampling(self):
        cases = [dict(keys='2' * 10 + str(d), scheme='t9_initial', context='') for d in range(2, 10)]
        cases += [dict(cases[0], context='有上文'), dict(cases[1], keys='222')]
        expected = chat.timing_cases(cases, 't9_initial', 6)
        self.assertEqual(device.select(cases, 't9_initial', 6), [x['keys'] for x in expected])
        with self.assertRaises(ValueError):
            device.select([dict(cases[0], keys='r' * 11)], 't9_initial', 1)

    def test_pooled_ticks(self):
        result = device.combine([self.log, self.log], self.keys)
        self.assertEqual(result['mean_cpu_us'], 4200)
        self.assertEqual(result['from_seventh'], 8)
        self.assertEqual(result['first'], dict(p50_us=20, p95_us=60))
        self.assertEqual(result['ranked'], dict(p50_us=73, p95_us=80))

    def test_rejects_mismatched_or_incomplete_runs(self):
        with self.assertRaises(ValueError):
            device.decode(self.log, ['9999999999'])
        for broken in [self.log.replace('12/30,', ''), self.log.replace('12/30', '31/30'),
                       self.log.replace('long-count=4', 'long-count=3'), self.log[:-5]]:
            with self.assertRaises(ValueError):
                device.decode(broken, self.keys)


if __name__ == '__main__':
    unittest.main()
