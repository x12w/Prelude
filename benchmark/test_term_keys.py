"""离线检验术语评测的输入边界、去重和分区。"""
import gzip
import json
from pathlib import Path
import tempfile
import unittest

import term_keys


class TermCases(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def papers(self, *abstracts):
        dest = self.root / 'terms.gz'
        with gzip.open(dest, 'wt', encoding='utf-8') as stream:
            for text in abstracts:
                row = dict(keywords=['海水淡化'], abstract=text)
                print(json.dumps(row, ensure_ascii=False), file=stream)
        return dest

    def test_only_left_of_first_occurrence(self):
        cuts = ['研究海水中的盐分浓度及处理过程', '用于测试的长句' * 8]
        source = [s + '海水淡化之后再重复海水淡化' for s in cuts]
        # Don't use the second mention to reveal the answer in the prompt.
        bad = ['海水淡化' + cuts[0] + '海水淡化', '纯英文too short海水淡化', cuts[0] + '\t海水淡化']
        self.assertEqual(term_keys.contexts(self.papers(*bad), {'海水淡化'}), {})
        result = term_keys.contexts(self.papers(*source), {'海水淡化'})
        self.assertIn(result['海水淡化'], [s[-32:] for s in cuts])
        self.assertEqual(result, term_keys.contexts(self.papers(*reversed(source)), {'海水淡化'}))

    def test_unseen_context_does_not_drop_cold_targets(self):
        for split in ('dev', 'test'):
            (self.root / f'fields-{split}.tsv').write_text(
                f'{split}\tterm:材料\tfull\t\thetaoyou\the tao you\t核桃油\n', encoding='utf-8')
        cases = list(term_keys.fields(self.root, self.papers()))
        self.assertEqual(len(cases), 4)
        self.assertEqual([row[1][4] for row in cases[:2]], ['hety', '489'])
        self.assertTrue(all(row[1][3] == '' for row in cases))

    def test_industry_split_and_key_alignment(self):
        file = self.root / 'industry.tsv'
        row = ['id', '', '材料', '', '专业词', '核桃油', '', '', '', '', 'he tao you',
               'hetaoyou', 'hty', '43826968', '489', 'hety', '', '', '全']
        file.write_text(('\t'.join(row) + '\n') * 2, encoding='utf-8')
        result = list(term_keys.industry(file))
        self.assertEqual(len(result), 5)
        self.assertEqual(len({item[0] for item in result}), 1)
        self.assertEqual([item[1][2] for item in result], list(term_keys.SCHEMES))
        row[14] = '488'
        file.write_text('\t'.join(row) + '\n', encoding='utf-8')
        with self.assertRaises(ValueError):
            list(term_keys.industry(file))


if __name__ == '__main__':
    unittest.main()
