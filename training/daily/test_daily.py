"""Offline regression tests. No corpora, user data, network or GPU required."""
import csv
from pathlib import Path
import random
import subprocess
import sys
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest

import numpy as np
import torch

from adjacent import adjacent
from attention import Attention, Suffixes
from attention_export import restore_rotary, save_rotary
from backoff import groups, isolated
from benefit import savings
from cases import positions
from cloze import bsc_votes, english as english_norms
import compare as probe
from continuity import generate as sequences, saved_keys, summarize as track
from control import replace
from distill import partial_loss, read_part
from fit import Rows
from history import trials, transfer
from inside import cases as inside_cases, labels
from insertion import clean as mixed_text, choices as mixed_cases
from integrity import identity
from kdconv import referenced
from key_switch import transitions
from keys import stroke_weights
from mandarin import fingerprint, normalize
from onsets import pairs as onset_pairs
from preedit import positions as preedit, uniform
from recurrent import Next
from report import interval, paired, read, report, verify_pool
from smoltalk import sentence as synthetic
from transcript import sentence as transcribed
from strata import analyze, observed, occurrence, predictable
from teacher import TOP, alignment


def put(path, values):
    np.asarray(values,dtype='<u2').tofile(path)


class DailyTest(unittest.TestCase):
    def test_probe_separates_labels_from_left_context(self):
        data = ['下班后如果你有时间，可以送我去\t火车站|车站\th\n',
                'I will be on my way to \tLondon\tL\n', '你好\n']
        prompts, answers = probe.examples(data)
        self.assertEqual(prompts, '下班后如果你有时间，可以送我去\nI will be on my way to \n你好\n')
        self.assertEqual(answers, [({'火车站', '车站'}, 'h'), ({'london'}, 'l'), (set(), '')])
        self.assertEqual(probe.rank(['火车', '车站'], answers[0][0]), 2)
        self.assertEqual(probe.rank(['火车'], answers[0][0]), 0)
        self.assertEqual(probe.rank(['London'], answers[1][0]), 1)
        self.assertIsNone(probe.rank(['你好'], answers[2][0]))
        for rows in ([], ['\n'], ['\tanswer'], ['a\tb\tcc'], ['a\tb\tc\td']):
            with self.assertRaises(ValueError):
                probe.examples(rows)

    def test_probe_counts_each_full_context_only_once(self):
        import io
        from contextlib import redirect_stderr, redirect_stdout
        old = [[(21, '车  医院  机场', 'jcd')], [(8, '家', 'hmd')]]
        current = [[(10, '机场', 'jcd'), (21, '地铁  火车站', 'chj')], [(8, '你', 'nhm')]]
        out, summary = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(summary):
            probe.report(old, current, [({'火车站'}, 'h'), ({'家'}, '')])
        self.assertEqual(len(out.getvalue().splitlines()), 6)
        self.assertIn('整词首选命中 1/2 → 0/2', summary.getvalue())
        self.assertIn('整词前三命中 1/2 → 1/2', summary.getvalue())
        self.assertIn('首键前三命中 0/1 → 1/1', summary.getvalue())

    def test_chat_does_not_require_review_inputs_but_review_still_excludes_them(self):
        # A standalone LCCC replay has no review split. If Review is part
        # of the run, the legacy exclusion file must still be mandatory.
        files = {k:self.work/(k+'.tsv') for k in ('dev','test','before','after','out')}
        files['test'] = self.work/'cases.tsv'
        (self.work/'corpus.txt').write_text('')
        files['dev'].write_text('')
        args = [sys.executable, Path(__file__).resolve().parents[1]/'paired_predictions.py',
                '--data',self.work]
        for key,path in files.items():
            args.extend(['--'+key,path])

        def run(source):
            files['test'].write_text(source+'\tfull\t今天\tkaixin\t开心\n')
            for side in ('before','after'):
                files[side].write_text(source+'\tfull\t1\n')
            return subprocess.run(args,capture_output=True,text=True,check=True)

        run('inside')
        self.assertIn('filtered\tfull',files['out'].read_text())
        with self.assertRaises(subprocess.CalledProcessError) as error:
            run('Review')
        self.assertIn('FileNotFoundError',error.exception.stderr)
        (self.work/'test.tsv').write_text('0\t1\t今天开心\t3\n')
        run('Review')
        self.assertNotIn('filtered\tfull',files['out'].read_text())

    def test_published_half_logit(self):
        for v in range(74):
            p = (v or .5)/74
            self.assertEqual(bsc_votes(.5*np.log(p/(1-p))),v)
        with self.assertRaises(ValueError):
            bsc_votes(float('nan'))
        with self.assertRaises(ValueError):
            bsc_votes(.25)

    def test_word_to_key_statistics_never_cross_a_break(self):
        # 2 and 4 are two-character words. The OOV label 1 has a known
        # first character, whereas the comma has zero for its label.
        chars=np.array([0,3,3,5, 0,3,3,1,5, 0,3,3,3,5, 0,3,3],dtype='u2')
        words=np.array([0,2,0,1, 0,2,0,0,5, 0,2,0,4,0, 0,2,0],dtype='u2')
        length=np.array([0,0,2,1,2,1])
        initials=np.array([0,0,1,2,3,4])
        counts=onset_pairs(chars,words,length,initials,block=2)
        self.assertEqual((counts.sum(),counts[2,3],counts[2,2]),(2,1,1))
        self.assertTrue(np.array_equal(counts,onset_pairs(chars,words,length,initials)))
        with self.assertRaises(ValueError):
            onset_pairs(chars[:-1],words,length,initials)

    def test_preedit_crosses_a_word_but_not_punctuation(self):
        left='今天出门以前我们先安排一下'
        rows=list(preedit([left,'今天','晚上'],random.Random(7)))
        full=[r for r in rows if r[1]=='full']
        self.assertEqual([r[3] for r in full],['within','boundary','following'])
        self.assertTrue(all(r[2]=='jintianwanshang' and r[0]==left for r in full))
        self.assertEqual(full[1][4],len('jintian'))
        self.assertEqual(full[2][4],len('jintianw'))
        self.assertFalse(list(preedit([left,'今天','，','晚上'],random.Random(7))))
        self.assertFalse(list(preedit(['明天','今天','晚上'],random.Random(7))))
        long='甲'*33+'，今天，明'
        extended=list(uniform(long,random.Random(2)))
        self.assertEqual(extended[0][2],'jintian')
        self.assertTrue(all(r[0]==long[:34] and 0<r[4]<len(r[2]) for r in extended))
        self.assertFalse(list(uniform('甲'*31+'，'*4+'今天',random.Random(1))))

    def test_personal_history_uses_one_eligible_prefix(self):
        with TemporaryDirectory() as folder:
            root=Path(folder)
            for name in ('test','overflow-test'):
                (root/name).mkdir()
            (root/'test/zh.tsv').write_text('chat\t0\tall\t1\t请\t你\tni\n'
                                             'chat\t0\tlong\t12\t今天\t去\tqu\n')
            (root/'overflow-test/zh.tsv').write_text(
                'other\t0\t49-64\t53\t明天再\t去\t\n'
                'other\t0\t33-48\t34\t明天\t再\t\n'
                'other\t0\t33plus-words\t57\t明天再去\t机场\t\n')
            self.assertEqual([r[4:6] for r in trials(root)], [['今天','去'],['明天再','去']])
            block=''.join(f'paired\t4\tother\tfirst\t{n}\t1\t{n}\n' for n in (1,2,5))
            for tag in ('before','after'):
                (root/f'transfer-{tag}.tsv').write_text(block)
            transfer(root,root)
            with (root/'transfer.tsv').open() as f:
                rows=list(csv.DictReader(f,delimiter='\t'))
            self.assertEqual(len(rows),6)
            self.assertEqual((rows[1]['lost1'],rows[2]['lost3']),('1','1'))
            (root/'transfer-before.tsv').write_text(block.splitlines()[0]+'\n')
            with self.assertRaises(ValueError):
                transfer(root,root)

    def test_teacher_sees_only_the_same_left_prefix(self):
        class Tokenizer:
            def encode(self, text):
                ids = list(range(len(text)))
                if len(text)==6:
                    ids[-1] = 42   # a different segmentation without the next word
                return SimpleNamespace(ids=ids, offsets=[(i,i+1) for i in range(len(text))])

            def encode_batch(self, texts):
                return list(map(self.encode,texts))

        y = np.ones(20, dtype='i4')
        y[1+7] = 0               # not a word boundary
        tokens, prefix, order, length = alignment([(0,'明天我们开车送你去，行吗')], y, Tokenizer())
        self.assertEqual(set(prefix.ravel()), {0,5,8,10,11})
        self.assertEqual(tokens.shape, (1,12))

    def test_partial_distribution_and_stream_guard(self):
        # An unlisted token still receives gradient through the residual mass.
        logits = torch.tensor([[.4,.5,.1]],requires_grad=True)
        loss = partial_loss(logits,torch.tensor([[0,1]]),torch.tensor([[.2,.3]]))
        loss.backward()
        self.assertLess(logits.grad[0,2].item(),0)
        self.assertAlmostEqual(loss.item(),-(logits.log_softmax(1).detach()*torch.tensor([.2,.3,.5])).sum().item(),5)
        with TemporaryDirectory() as folder:
            f = Path(folder)/'part.npz'
            b = SimpleNamespace(x=np.array([0]+[2]*10+[0]))
            data = dict(starts=[0],length=[10],sentence=[0,0],prefix=[5,8],
                        probs=np.full((2,TOP),.02,dtype='f2'),
                        ids=np.tile(np.arange(TOP,dtype='u2'),(2,1)))
            np.savez(f,**data)
            index,*_ = read_part(f,b,TOP,10)
            self.assertEqual(index[0,5],-1)
            self.assertEqual(index[0,8],11)
            for changes in (dict(length=[9]),dict(prefix=[7,7]),dict(prefix=[6,10]),
                            dict(probs=np.ones((2,TOP))),dict(ids=np.full((2,TOP),TOP,dtype='u2'))):
                np.savez(f,**{**data,**changes})
                with self.assertRaises(ValueError):
                    read_part(f,b,TOP,10)

    def test_public_dictionary_counts(self):
        # One generic label, no literal values or other sensitive markers.
        row, = isolated('到家后给我打个电话，好吗？')
        self.assertEqual(row[1:], ('到家后给我打个', '电话'))
        self.assertEqual(list(normalize('到家后给我打个电话，好吗？')), [])
        for s in ('他 的 电 话 是 某某', '电话：一二三四五六', '他的电话号码', '请查邮箱@某处',
                  '打个电话或看邮箱', '这个电话就在住址旁边', '她的电话１３９', '我的邮箱abc',
                  '打个电话。密码保密', '去打电话+123', '等我打电话😅１２', '查邮箱＠例子'):
            self.assertEqual(list(isolated(s)), [])
        ids = dict(zip('去给我打', [2, 3, 4, 5]))
        keys = [(4<<14)+5, (3<<28)+(4<<14)+5, (2<<42)+(3<<28)+(4<<14)+5]
        self.assertEqual(list(groups('快去给我打', ids, keys)), keys)
        self.assertEqual(list(groups('去给，我打', ids, keys)), keys[:1])
        self.assertEqual(list(groups('去给我打', ids, set())), [])

    def test_follow_every_key(self):
        with TemporaryDirectory() as tmp:
            w = Path(tmp)
            for folder in ('valid','contacts-valid','overflow-valid'):
                (w/folder).mkdir()
                (w/folder/'zh.tsv').touch()
            (w/'valid/zh.tsv').write_text(
                'lccc\t10\tlong\t14\t到了公司再给我打\t电话\tdianhua\n'
                'lccc\t11\tlong\t14\t到了公司再给我打\t个\tge\n')
            cases = sequences(w, 'valid')
            rows = [r.split('\t') for r in cases.read_text().splitlines()]
            self.assertEqual(len(rows), 16)
            self.assertEqual([r[3] for r in rows[:8]], ['dianhua'[:j] for j in range(8)])
            # Both find it at the start. Before loses it for just one
            # partial prefix. After only misses the completed spelling.
            for file, lost in [('a',2),('b',7)]:
                with (w/file).open('w') as stream:
                    for j, (group, mode, *_) in enumerate(rows):
                        print(group,mode,int(j%8!=lost),1,sep='\t',file=stream)
            track(cases,w/'a',w/'b',w/'report',w/'saved')
            with (w/'saved').open() as f:
                savings = list(csv.DictReader(f,delimiter='\t'))
                self.assertEqual(len(savings), 4)
                self.assertTrue(all(int(row['after_saved'])==6 and int(row['letters'])==7
                                    and float(row['delta_per_word'])==0 for row in savings))
            with (w/'report').open() as f:
                summary = {(r['mode'],r['stage']): r for r in csv.DictReader(f,delimiter='\t')}
            for mode in ('full','t9_full'):
                self.assertEqual(summary[mode,'partial']['n'], '6')
                self.assertEqual(summary[mode,'partial']['clusters'], '1')
                self.assertEqual(summary[mode,'entire']['won'], '1')
                self.assertEqual(summary[mode,'both-started']['won'], '1')
                self.assertEqual(summary[mode,'exact']['lost'], '1')

    def test_early_tap_cost(self):
        # One word available at the start, another only after a letter,
        # a complete miss and two late hits with nothing left to save.
        a = np.array([[3,0,0,0,0],[0,2,0,0,0],[1,4,0,0,0],[0,0,0,1,0],[0,0,0,0,1]])
        self.assertEqual(saved_keys(a,3).tolist(), [3,2,0,0,0])
        self.assertEqual(saved_keys(a,1).tolist(), [1,0,0,0,0])

    def test_response_table_with_variable_length_rows(self):
        with TemporaryDirectory() as folder:
            path = Path(folder)/'answers.tsv'
            path.write_text('Question\tNumber_of_Unique_Responses\tResponse_Entropy\t'
                            'Highest_Response_Percent\tAnswer_1\tAnswer_2\tRate_1\tRate_2\n'
                            'It could be ____.\t2\t1\t0.50\tTomorrow\tToday\t0.50\t0.50\n'
                            'I think ____.\t1\t0\t1\tSo\t1\n'
                            'Is this ____? ____.\t1\t0\t1\tOK\t1\n')
            cases = english_norms(path)
            self.assertEqual(next(cases), ('0','it could be','tomorrow',True,3))
            self.assertEqual(next(cases), ('1','i think','so',True,2))
            with self.assertRaises(ValueError):
                next(cases)

    def test_long_user_turn_never_crosses_sentence_end(self):
        short = '周末去参加同学的婚礼'
        long = '周末去参加同学的婚礼，顺便去看望老家的亲戚，帮我看看有没有合适的车票可以买'
        self.assertIsNone(synthetic('！'.join([short]*5)))
        self.assertEqual(synthetic(short+'。'+long+'？'),long)
        self.assertIsNone(synthetic(long+'。电话12345678'))
        self.assertEqual(transcribed(short+'。'+long+'？'),long)
        for boundary in ('？','</noise>','meeting','***','12345'):
            self.assertIsNone(transcribed(boundary.join([short]*6)))
        self.assertIsNone(transcribed('我叫小林，'+long))

    def test_switch_preserves_the_commit(self):
        turns = list(transitions('明天 一起 去 看 电影', random.Random(59)))
        (forward, full, initials), (backward, short, pinyin) = turns[:2]
        self.assertEqual((forward, backward), ('full-initial', 'initial-full'))
        # The sampled span can exclude either end of the sentence.
        self.assertIn(full+pinyin, 'mingtianyiqiqukandianying')
        self.assertIn(short+initials, 'mtyqqkdy')
        self.assertGreaterEqual(len(initials),3)
        self.assertFalse(list(transitions('好，明天见', random.Random(59))))

    def test_adjacent_sentences(self):
        prior, current = '这趟航班已经取消', '明天请重新查询航班信息'
        accepted = {prior: ['这趟','航班','已经','取消'],
                    current: ['明天','请','重新','查询','航班','信息']}
        a, = adjacent(prior+'。'+current, accepted)
        self.assertEqual(a[:3], (prior,'。',current))
        self.assertEqual(a[3]['repeated'], [('明天请重新查询','航班',15)])
        self.assertFalse(list(adjacent(prior+'。'+current, {current: accepted[current]})))
        for separator in ('\n','。\n','。换个话题。', '，', '?!'):
            self.assertFalse(list(adjacent(prior+separator+current, accepted)))

    def test_inserted_english(self):
        self.assertEqual(mixed_text("我打开了 PPT 文件"),"我打开了xxx文件")
        self.assertEqual(mixed_text("今天的 Power Point 不太好用"),"今天的xxxxx xxxxx不太好用")
        self.assertIsNone(mixed_text("他给我的验证码是ABC"))
        self.assertIsNone(mixed_text("我们用这个 user@work.com 联系"))
        rows=list(mixed_cases("我刚开完会回来的时候顺便把xxx发给你了",random.Random(15)))
        self.assertEqual([r[0] for r in rows],["first","later","long"])
        self.assertTrue(all("xxx" in r[2] and r[1]>=12 for r in rows))

    def test_referenced(self):
        rng = random.Random(33)
        words = '今天 我 和 同事 都 已经 看 完 ， 一起 讨论 电影'.split()
        self.assertIsNone(referenced(words, '电\n影', rng))
        self.assertIsNone(referenced(words[-3:], '电影', rng))
        sample = referenced(words, '之前看过这个电影', rng)
        self.assertEqual(sample, ('referenced', 15, ''.join(words[:-1]), '电影', ''))

    @classmethod
    def setUpClass(cls):
        torch.set_num_threads(1)

    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.work = Path(directory.name)/'zh'
        (self.work/'pack').mkdir(parents=True)

    def test_bounded_history_and_shifted_labels(self):
        # Only the preceding sentence is valid context, never the next one.
        net = Next(12,8,16,6)
        put(self.work/'train.words',[0,2,3,4,0,5,6])
        put(self.work/'train.labels',[0,7,0,8,0,1,9])
        rows = Rows(self.work,'train','words',net)
        x,y = rows.take(np.array([0,1]),np.random.default_rng(0),7)
        self.assertEqual(x.tolist(),[[0,2,3,0,0,0,0],[0,5,0,0,0,0,0]])
        self.assertEqual(y.tolist(),[[7,0,8,0,0,0,0],[1,9,0,0,0,0,0]])
        put(self.work/'train.labels',[0,7,0,8,0,1])
        with self.assertRaises(ValueError):
            Rows(self.work,'train','words',net)

    def test_word_internal_key_uses_complete_reading(self):
        (self.work/'valid.lines').write_text('去 银行\n')
        dest = self.work/'closing'
        inside_cases(self.work,'valid',dest,10,last=True)
        left = (dest/'zh.tsv').read_text().splitlines()
        keys = (dest/'first/zh.tsv').read_text().splitlines()
        self.assertEqual(left,['lccc\t0\tclosing\t2\t去银\t行\t'])
        self.assertEqual(keys,[left[0]+'hang'])

    def test_word_boundary_and_unseen_suffix(self):
        (self.work/'pack/vocab.txt').write_text('明\n天\n见\n面\n明天见面\n见面\n')
        (self.work/'train.lines').write_text('明天见面\n见面\n')
        put(self.work/'train.words',[0,2,3,4,5,0,4,5])
        put(self.work/'train.labels',[0,6,0,0,0,0,7,0])
        labels(self.work)
        net = Next(8,8,16,6)
        training = Rows(self.work,'train','words',net,inside=1,multi_only=True)
        closing = Rows(self.work,'train','words',net,inside=1,multi_only=True,closing=1)
        evaluation = Rows(self.work,'train','words',net,tails_only=True,multi_only=True)
        self.assertEqual(training.y[:8].tolist(),[0,6,0,7,0,0,7,0])
        self.assertEqual(closing.y[:8].tolist(),[0,6,0,7,5,0,7,5])
        self.assertEqual(evaluation.y[:8].tolist(),[0,0,1,7,0,0,0,0])
        put(self.work/'train.tails',[0,3,1,7,0,0,0,0])
        with self.assertRaises(ValueError):
            Rows(self.work,'train','words',net,inside=.5)

    def test_lexical_causality_and_punctuation(self):
        words = ['甲','乙','丙','丁','戊','甲乙','乙丙','甲乙丙','乙丙丁戊','甲乙丙丁戊']
        words.extend(chr(0x4e00+i) for i in range(17000) if chr(0x4e00+i) not in words[:5])
        path = self.work/'pack/vocab.txt'
        path.write_text('\n'.join(words[:16382])+'\n')
        suffixes = Suffixes(path)
        x = torch.tensor([[0,2,3,4,5,6,1,3,4,5,6]])
        expected = [0,2,7,9,5,11,1,3,8,5,10]
        self.assertEqual(suffixes(x)[0].tolist(),expected)
        for n in range(1,x.size(1)):
            self.assertEqual(suffixes(x[:,:n])[0].tolist(),expected[:n])
        torch.manual_seed(919)
        model = Attention(width=24,heads=3,layers=2,window=16,vocabulary=path).eval()
        with torch.inference_mode():
            full = model(x)
            for i in (1,3,6,8):
                torch.testing.assert_close(full[:,i-1],model(x[:,:i])[:,-1],atol=2e-5,rtol=2e-5)

    def test_normalization_and_sentence_barriers(self):
        self.assertEqual(list(normalize('今天 下雨，别忘了带伞！\n我马上过去。')),
                         ['今天下雨，别忘了带伞','我马上过去'])
        for message in ('验证码只有四位','问我邮箱就好','联系我@例子','一二三四五六','超'*68):
            self.assertEqual(list(normalize(message)),[])
        self.assertEqual(fingerprint('试试看，怎么样'),fingerprint('试试看怎么样'))
        self.assertEqual(identity('zh',' 今 天 ， 下雨\n'),'今天下雨')
        self.assertEqual(identity('ja','午前:gozen 九時:kuji'),'午前 九時')

    def test_positions_and_negative_control(self):
        tokens = '明天 我们 ， 一起 出去 吃饭 然后 散步'.split()
        items = list(positions('zh',tokens,random.Random(1)))
        self.assertEqual(items[1][:2],('long',12))
        self.assertEqual(items[1][2:4],('明天我们，一起出去吃饭然后','散步'))
        rows = [['a',str(i),'33plus-words','66',ch*34+'同'*32,'明天',''] for i,ch in enumerate('春夏秋冬')]
        groups = {('a',str(i)):str(i//2) for i in range(4)}
        output = list(replace(rows,groups))
        for before,after in zip(rows,output,strict=True):
            self.assertEqual(before[:4]+before[5:],after[:4]+after[5:])
            self.assertEqual(before[4][-32:],after[4][-32:])
            self.assertNotEqual(before[4][-64:],after[4])
            self.assertEqual(len(after[4]),64)
        self.assertEqual(output,list(replace(rows,groups)))

    def test_prespecified_strata(self):
        frequent = {(2<<46) | (3*16387+2)}
        self.assertTrue(predictable('准备出发',{'出':2,'发':3},frequent))
        self.assertFalse(predictable('出，发',{'出':2,'发':3},frequent))
        self.assertEqual(occurrence('车票'+'甲'*33,'车票'),'earlier')
        self.assertEqual(occurrence('甲'*35+'车票','车票'),'recent')
        self.assertEqual(occurrence('车票'+'甲'*66,'车票'),'new')
        self.assertIsNone(occurrence('明天','明'))
        (self.work/'train.lines').write_text('今天 上午 甲乙丙丁 ， 戊己庚辛 壬癸子丑\n')
        (self.work/'test.lines').write_text('春夏秋冬春夏秋冬春夏秋冬\n')
        (self.work/'zh.tsv').write_text('a\t0\tlong\t12\t甲乙丙丁，戊己庚辛壬癸子丑\t完\t\n'
                                       'a\t1\tlong\t12\t春夏秋冬春夏秋冬春夏秋冬\t完\t\n')
        self.assertEqual(observed(self.work,[self.work]),{'甲乙丙丁戊己庚辛壬癸子丑'})

    def test_control_strata_require_all_eligible_trials(self):
        cases = [('a','1'),('a','2'),('b','3')]
        (self.work/'zh.tsv').write_text(''.join(
            f'{g}\t{i}\t33plus-words\t35\t车票{"春"*33}\t车票\t\n' for g,i in cases))
        for label,n in [('after',3),('unrelated',2)]:
            (self.work/label).mkdir()
            (self.work/label/'zh.tsv').write_text(''.join(
                f'zh\t{g}\t{i}\t33plus-words\t35\t2\tnext\t1\t1\t0\n' for g,i in cases[:n]))
        rows = list(analyze(self.work, {}, set(), 'unrelated','after'))
        self.assertEqual([(r['corpus'],r['n']) for r in rows if r['slice'].endswith('earlier')],[('a',2)])
        (self.work/'unrelated/zh.tsv').write_text('')
        with self.assertRaises(ValueError):
            list(analyze(self.work, {}, set(), 'unrelated','after'))

    def test_paired_intervals_and_oov_misses(self):
        a = np.array([0,1,1,0],dtype=bool)
        b = np.array([1,0,1,0],dtype=bool)
        self.assertEqual(interval(a,b,10,['a','a','b','c']),(1,1,0.,0.))
        self.assertLess(interval(a,b,10)[2],0.)
        key = ('zh','chat','3','long','20','2','next')
        old = {key:(0,0,143)}
        with self.assertRaises(ValueError):
            list(paired(old,{}))
        new = {key:(2,1,852)}
        records = list(paired(old,new))
        self.assertEqual(len(records),6)
        word = next(r for r in records if r['task']=='next' and r['slice']=='long-multi')
        self.assertEqual((word['n'],word['before3'],word['after3'],word['delta3']),(1,0,1,100.))
        self.assertEqual((word['gained1'],word['gained5']),(0,1))

    def test_short_bounds_and_pair_changes(self):
        for code,limit in (('zh',12),('en',8),('de',8)):
            keys = [(code,'main',str(i),'all',str(n),'1','next')
                    for i,n in enumerate((limit-1,limit,limit+1))]
            before = {k:(1,1,400) for k in keys}
            after = {k:(2,1,500) for k in keys}
            short = next(r for r in paired(before,after) if r['slice']=='short' and r['task']=='next')
            self.assertEqual((short['n'],short['lost1'],short['lost3'],short['lost5']),(1,1,0,0))
            single = [r for r in paired(before,after) if r['slice']=='all-single' and r['task']=='next']
            self.assertEqual([r['n'] for r in single],[3] if code=='zh' else [])

    def test_preserve_rotary_constants_only_within_rounding_error(self):
        net = Attention(size=64,width=32,heads=1,layers=1,window=8)
        initial = net.sin.clone()
        save_rotary(net,self.work)
        net.sin[0,0] = torch.finfo(torch.float32).eps
        restore_rotary(net,self.work)
        self.assertTrue(torch.equal(initial,net.sin))
        net.sin[0,0] = .01
        with self.assertRaises(ValueError):
            restore_rotary(net,self.work)

    def test_pool_matches_displayed_words_and_exclusive_misses(self):
        report_path, pool = self.work/'visible.tsv', self.work/'pool.tsv'
        report_path.write_text('code\tcorpus\tslice\ttask\tn\tafter1\tafter3\tafter5\n'
                               'zh\ta\tlong\tnext\t8\t1\t2\t3\n'
                               'zh\ta\tlong\thead\t8\t1\t4\t5\n')
        header = ('corpus\tslice\tn\ttop1\ttop3\ttop5\tpool\tmissing_entry\t'
                  'missing_label\tnot_recalled\tbelow3\n')
        good = 'a\tlong\t8\t1\t2\t3\t4\t1\t1\t2\t2\n'
        pool.write_text(header+good)
        self.assertEqual(verify_pool(pool,report_path),8)
        for bad in ('', good*2, good.replace('\t3\t4','\t4\t4'), good[:-2]+'0\n'):
            pool.write_text(header+bad)
            with self.assertRaises(ValueError):
                verify_pool(pool, report_path)

    def test_savings_counts_one_choice_only(self):
        self.assertEqual(savings(8,3,1),(7,7))
        self.assertEqual(savings(9,4,2),(0,3))
        self.assertEqual(savings(3,0,3),(0,0))
        self.assertEqual(savings(10,0,0),(0,0))

    def test_completed_keys_have_lower_weight_up_to_the_last_marker(self):
        x = torch.tensor([[1,7,14,6,1,12,4,11],[2,7,14,6,12,4,11,8]])
        active = x[:,:-1]
        target = (x[:,1:]-4).clamp_min(-1)
        actual = stroke_weights(active,target,True)
        expected = torch.tensor([[.2,.2,.2,0,1,1,1],[1.,1,1,1,1,1,1]])
        torch.testing.assert_close(actual,expected)
        torch.testing.assert_close(stroke_weights(active,target,False)[0],
                                   torch.tensor([.2,1,1,0,1,1,1]))

    def test_unique_and_complete_reference(self):
        line = 'en\tsoda\t1\tlong\t13\t4\tnext\t1\t0\t1200\n'
        a,b = self.work/'ref',self.work/'all'
        a.mkdir()
        b.mkdir()
        (a/'en.tsv').write_text(line)
        (b/'en.tsv').write_text(line+line)
        with self.assertRaises(ValueError):
            read(b/'en.tsv')
        (b/'en.tsv').write_text(line+line.replace('soda','daily'))
        output = self.work/'summary.tsv'
        with self.assertRaises(ValueError):
            report(a,b,output,False)
        report(a,b,output,False,reference_subset=True)
        with output.open() as f:
            self.assertEqual({r['corpus'] for r in csv.DictReader(f,delimiter='\t')},{'soda'})


if __name__=='__main__':
    unittest.main()
