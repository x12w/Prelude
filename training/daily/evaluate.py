"""Replay frozen inputs with the actual Java candidate, keyboard and ranking code.

Use one process per language. The reference is compiled against the *old*
sources, with no access to the new scorer or new weights. No APK, device,
signing key, network connection, or personal user data is required.
"""
import argparse
import gzip
from hashlib import sha256
from pathlib import Path
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory

from benefit import measure
from diagnostics import paired_report
from report import report, verify_pool

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
JVM = ROOT/'android/jvmtest'
EXTRA = ('ja', 'ko', 'fr', 'es', 'de', 'pt', 'ru')
ALL = ('zh', 'en', *EXTRA)
LONG = ('inside-test', 'overflow-test', 'lengths', 'spoken')
POOLS = ('cloze', 'test', *LONG, 'transcript', 'smoltalk')
BASE = 'before'
NEW = 'after'


def archives(directory, old):
    """Read only local benchmark fixtures. Production verifies a signed catalog."""
    result = {}
    for pack in directory.glob('*.plp'):
        with gzip.open(pack, 'rb') as f:
            magic, version, n = struct.unpack('>4sIB', f.read(9))
            code = f.read(n).decode('ascii')
        if (magic != b'PLP1' or n != 2 or code not in EXTRA
                or version != ((2 if code == 'ko' else 1) if old else 3)
                or sha256(pack.read_bytes()).hexdigest() != pack.stem or code in result):
            raise ValueError(f'invalid, ambiguous or mismatched archive {pack}')
        result[code] = (pack, version)
    if set(result) != set(EXTRA):
        raise ValueError(f'expected seven language packs in {directory}')
    return result


class Replay:
    def __init__(self, args, temp):
        self.a = args
        self.work = args.work
        self.reports = args.reports or self.work/'reports'
        self.reports.mkdir(parents=True, exist_ok=True)
        self.tree = {BASE: args.original, NEW: ROOT}
        self.pred = {tag: tree/'prediction' for tag, tree in self.tree.items()}
        self.keys = {tag: tree/'android/models/keys.onnx' for tag, tree in self.tree.items()}
        if args.assets:
            # Test a fresh export without overwriting checked-in model files.
            folder = temp/'prediction'
            folder.mkdir()
            replace = {'daily-zh.bin','daily-zh-links.bin','daily-en.bin','daily-initials.bin','sentence.bin','candidates.onnx'}
            for item in replace | {p.name for p in self.pred[NEW].iterdir()}:
                source = (args.assets if item in replace else self.pred[NEW])/item
                (folder/item).symlink_to(source.resolve(strict=True))
            self.pred[NEW] = folder
            self.keys[NEW] = (args.assets/'keys.onnx').resolve(strict=True)
        self.packs = {}
        self.classes = {tag: temp/tag for tag in self.tree}
        for tag, tree in self.tree.items():
            paths = [tree/'android/src']
            files = ['PredictionEval', 'DailyReplay', 'DailyTransfer']
            if tag == NEW:
                paths.insert(0, JVM/'audit/stubs')
                files += ['DailyPool', 'DailyTouch', 'DailyContextKeys', 'DailyProjectionTest']
            subprocess.run(['javac','--release','8','-nowarn','-encoding','UTF-8',
                            '-cp',args.ort,'-sourcepath',':'.join(map(str,paths)),
                            '-d',self.classes[tag],*[JVM/(f+'.java') for f in files]], check=True)

    def java(self, tag, name, options, params, output):
        print(tag, name, output.relative_to(self.work) if output.is_relative_to(self.work)
              else output, flush=True)
        output.parent.mkdir(parents=True, exist_ok=True)
        pending = output.with_suffix(output.suffix+'.pending')
        with pending.open('w') as f:
            subprocess.run(['java', '-XX:ActiveProcessorCount=2', '-Xmx1170m', '-Dstdout.encoding=UTF-8',
                            '-cp', f'{self.classes[tag]}:{self.a.ort}',
                            *(['-Dprevious=true'] if tag == BASE else []), *options,
                            'com.shurufa.ime.'+name, *map(str,params)], stdout=f, check=True)
        if pending.stat().st_size == 0:
            raise ValueError(f'empty result {pending}')
        pending.replace(output)

    def replay(self, tag, code, sample, dest, *flags, source=None):
        archive, version = '-', 0
        if code in EXTRA:
            if tag not in self.packs:
                directory = self.a.previous_packs if tag == BASE else self.work/'packs'
                self.packs[tag] = archives(directory, tag == BASE)
            archive, version = self.packs[tag][code]
        self.java(tag, 'DailyReplay', flags,
                  [code, self.work/(source or sample), self.a.data, self.pred[tag],
                   self.keys[tag], archive, version], self.work/sample/dest/(code+'.tsv'))

    def compare(self, sample, ref=BASE):
        folder = self.work/sample
        dest = sample if ref == BASE else sample+'-'+ref
        interview = folder/'interviews.tsv' if sample == 'spoken' else None
        if ref == BASE and sample == 'test':
            for side in (BASE, NEW):
                if {p.stem for p in (folder/side).glob('??.tsv')} != set(ALL):
                    raise ValueError('incomplete nine-language replay')
        report(folder/ref, folder/NEW, self.reports/(dest+'.tsv'), False, interview, ref != BASE)

    def primary(self):
        for tag in (BASE, NEW):
            for code in self.a.languages:
                self.replay(tag, code, 'test', tag, '-Dcold=true')

    def projection(self):
        self.java(NEW,'DailyProjectionTest',[],[self.a.data/'lm/vocab.txt',
                  self.pred[BASE]/'candidates.onnx',self.pred[NEW]/'candidates.onnx'],
                  self.reports/'projection.txt')

    def legacy(self):
        folder = self.work/'legacy-test'
        for tag in (BASE, NEW):
            flags = ['-Ddeferred=true', '-Doutcomes='+str(folder/f'chat-{tag}.ranks')]
            if tag == NEW:
                flags.append('-DcheckTaps=true')
            self.java(tag,'PredictionEval',flags,[self.a.data,folder/'typed.tsv',self.pred[tag]],
                      folder/f'chat-{tag}.summary')
        subprocess.run([sys.executable,HERE.parent/'paired_predictions.py',
                        '--data',self.a.data,'--dev',self.work/'legacy-valid/typed.tsv',
                        '--test',folder/'typed.tsv','--before',folder/'chat-before.ranks',
                        '--after',folder/'chat-after.ranks','--out',self.reports/'legacy-chat.tsv'],check=True)

    def architecture(self):
        # The same current Java code, general dictionary, quantized vocabulary,
        # sentence model and PLS2 links for both GRUs and the final Transformer.
        # These training recipes are not equal-compute or equal-step controls.
        normal = self.pred[NEW]
        try:
            for name in ('gru32same','gru64same','attention-same'):
                weights = (normal if name=='attention-same' else self.work/'experiments'/name)/'daily-zh.bin'
                with TemporaryDirectory() as tmp:
                    folder = Path(tmp)
                    for file in normal.iterdir():
                        path = file
                        if file.name=='daily-zh.bin':
                            path = weights
                        elif file.name=='daily-zh-links.bin':
                            path = self.work/'lexical/semantic.bin'
                        (folder/file.name).symlink_to(path.resolve(strict=True))
                    self.pred[NEW] = folder
                    for sample in ('test', *LONG):
                        self.replay(NEW,'zh',sample,name,'-DnoKeys=true','-DnoPrefix=true')
        finally:
            self.pred[NEW] = normal
        self.architecture_report()

    def architecture_report(self):
        for sample in ('test', *LONG):
            folder = self.work/sample
            interview = folder/'interviews.tsv' if sample=='spoken' else None
            for name in ('gru32same','gru64same','attention-same'):
                self.compare(sample,name)
                if name!='attention-same':
                    report(folder/name,folder/'attention-same',self.reports/f'{sample}-{name}-attention.tsv',
                           False,interview)

    def closing(self):
        for tag in (BASE, NEW):
            self.replay(tag,'zh','closing-test',tag,'-DnoKeys=true','-DnoPrefix=true')
        self.compare('closing-test')

    def tails(self):
        # A complete next word and an unfinished one share the same candidate
        # strip. Report the effect of allocating space to the latter on both.
        for sample in ('test','inside-test','closing-test','overflow-test'):
            self.replay(NEW,'zh',sample,'no-tails','-DnoKeys=true','-DnoPrefix=true','-DnoTails=true')
            self.compare(sample,'no-tails')

    def extended(self):
        for tag in (BASE, NEW):
            for sample in LONG:
                self.replay(tag, 'zh', sample, tag, '-DnoKeys=true','-DnoPrefix=true')

    def contacts(self):
        # An enrichment sample intentionally selected for the generic noun.
        # Keep separate from all naturally distributed accuracy figures.
        for tag in (BASE, NEW):
            self.replay(tag,'zh','contacts-test',tag,'-DnoKeys=true','-DnoPrefix=true')
        self.compare('contacts-test')

    def risa(self):
        for tag in (BASE, NEW):
            self.replay(tag,'zh','risa',tag,'-DnoKeys=true')
        self.compare('risa')

    def kdconv(self):
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for tag in (BASE, NEW):
            self.replay(tag,'zh','kdconv',tag,*flags)
        self.replay(NEW,'zh','kdconv','clip10',*flags,'-Dwindow=10')
        self.compare('kdconv')
        self.compare('kdconv','clip10')

    def long_dialogues(self,sample):
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for tag in (BASE, NEW):
            self.replay(tag, 'zh', sample, tag, *flags)
        self.replay(NEW, 'zh', sample, 'clip32', *flags, '-Dwindow=32')
        self.replay(NEW, 'zh', sample, 'unrelated', *flags, source=sample+'/control')
        for ref in (BASE, 'clip32', 'unrelated'):
            self.compare(sample, ref)

    def smoltalk(self):
        self.long_dialogues('smoltalk')

    def transcript(self):
        self.long_dialogues('transcript')

    def cloze(self):
        from cloze import coverage
        for code in ALL:
            flags = ['-DnoKeys=true','-DnoPrefix=true']
            if code=='ja':
                flags.append('-Deditor=true')
            for tag in (BASE,NEW):
                self.replay(tag,code,'cloze',tag,*flags)
            # Same weights, left suffix only, no change to the response set.
            self.replay(NEW,code,'cloze','last3',*flags,'-Dwindow=3')
        self.compare('cloze')
        self.compare('cloze','last3')
        coverage(self.work/'out',self.work/'cloze',self.reports/'cloze-coverage.tsv')

    def ascend(self):
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for tag in (BASE, NEW):
            self.replay(tag,'zh','ascend',tag,*flags)
        self.replay(NEW,'zh','ascend','cut',*flags,'-DcutInsertion=true')
        self.compare('ascend')
        self.compare('ascend','cut')

    def adjacent(self):
        sample = 'message-test'
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for tag in (BASE, NEW):
            self.replay(tag, 'zh', sample, tag, *flags)
        self.replay(NEW, 'zh', sample, 'cut', *flags, '-DcurrentSentence=true')
        self.replay(NEW, 'zh', sample, 'unrelated', *flags, source=sample+'/control')
        for ref in (BASE, 'cut', 'unrelated'):
            self.compare(sample, ref)
        report(self.work/sample/'cut', self.work/sample/'unrelated',
               self.reports/'message-control.tsv', False, None, True)

    def quantities(self):
        sample = 'quantities-test'
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for tag in (BASE, NEW):
            self.replay(tag,'zh',sample,tag,*flags)
        self.replay(NEW,'zh',sample,'cut',*flags,'-DcutQuantity=true')
        self.compare(sample)
        self.compare(sample,'cut')

    def english_lengths(self):
        sample = 'english-test'
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for tag in (BASE, NEW):
            self.replay(tag,'en',sample,tag,*flags)
        self.compare(sample)
        for k in (8,16):
            self.replay(NEW,'en',sample,f'clip{k}',*flags,f'-Dwindow={k}')
            self.compare(sample,f'clip{k}')

    def japanese(self):
        for tag in (BASE, NEW):
            self.replay(tag,'ja','test','editor-'+tag,'-Deditor=true','-DnoKeys=true','-DnoPrefix=true')
            self.replay(tag,'ja','japanese',tag,'-Deditor=true','-DnoKeys=true','-DnoPrefix=true')
            for dataset in ('japanese','cloze'):
                self.replay(tag,'ja',dataset,'accepted-'+tag,'-DnoKeys=true','-DnoPrefix=true')
        for dataset in ('japanese','cloze'):
            report(self.work/dataset/'accepted-before',self.work/dataset/'accepted-after',
                   self.reports/(dataset+'-continuous.tsv'),False)
        self.compare('japanese')
        folder = self.work/'test'
        report(folder/'editor-before',folder/'editor-after',self.reports/'japanese-editor.tsv',False)
        report(folder/'editor-after',folder/NEW,self.reports/'japanese-segmentation.tsv',
               False,reference_subset=True)

    def history(self):
        import history
        folder = history.prepare(self.work)
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for tag in (BASE, NEW):
            self.replay(tag, 'zh', folder.name, tag, *flags, '-DtypedHistory=true')
            self.replay(tag, 'zh', folder.name, 'plain-'+tag, *flags, source=folder.name+'/plain')
            self.java(tag,'DailyTransfer',[],[self.a.data, self.pred[tag], self.work/'diagnostics',
                      self.work/'scenarios'], folder/f'transfer-{tag}.tsv')
        history.summarize(self.work, self.reports)
        history.transfer(folder, self.reports)

    def probes(self):
        for name in ('diagnostics','contrast','scenarios'):
            for variant in (BASE, NEW, 'clip32'):
                self.replay(BASE if variant==BASE else NEW, 'zh', name, variant, '-Dprobe=true',
                            *(['-Dwindow=32'] if variant=='clip32' else []))
                script = 'diagnostics' if name=='scenarios' else name
                subprocess.run([sys.executable, HERE/(script+'.py'),self.work/name,'--run',variant,
                                *(['--extra'] if name=='scenarios' else []),
                                '--output', self.reports/f'{name}-{variant}.tsv'],check=True)
        paired_report(self.reports)

    def ablate(self):
        # Clip at the entry to the decoder. Keep settings and all weights fixed.
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for code in self.a.languages:
            sizes = (1,10,32) if code=='zh' else (1,16) if code=='en' else (1,8)
            for size in sizes:
                self.replay(NEW, code, 'test', f'clip{size}', *flags, '-DlongOnly=true', f'-Dwindow={size}')
        if 'zh' in self.a.languages:
            for sample in LONG:
                for size in (10,32):
                    self.replay(NEW, 'zh', sample, f'clip{size}', *flags, f'-Dwindow={size}')
                if sample!='inside-test':
                    self.replay(NEW, 'zh', sample, 'unrelated', *flags, source=sample+'/control')

    def branch(self):
        # Vary *only* the daily Mandarin branch. Dictionaries, the character
        # model and all other hint sources still get the original context.
        for sample in ('test', *LONG):
            flags = ['-DnoKeys=true','-DnoPrefix=true']
            if sample == 'test':
                flags.append('-DlongOnly=true')
            for size in (10,32):
                self.replay(NEW, 'zh', sample, f'word{size}', *flags, f'-DwordWindow={size}')

    def typed(self):
        folder = self.work/'test'
        for task in ('typed','early','mistakes','sentence'):
            ranks = []
            for tag in (BASE, NEW):
                ranks.append(folder/f'{task}-{tag}.ranks')
                flags = ['-Ddeferred=true','-Doutcomes='+str(ranks[-1])]
                if task=='sentence':
                    flags.append('-DpairedEdits=true')
                if tag==NEW:
                    flags.append('-DcheckTaps=true')
                if task=='early' and tag==NEW:
                    flags.append('-DcheckManual=true')
                self.java(tag, 'PredictionEval', flags, [self.a.data, folder/(task+'.tsv'), self.pred[tag]],
                          folder/f'{task}-{tag}.summary')
            subprocess.run([sys.executable,HERE/'spellings.py',self.work/'out/zh',folder/(task+'.tsv'),
                            '--report',*ranks,self.reports/(task+'.tsv')],check=True)

    def continuity(self):
        if 'zh' not in self.a.languages:
            return
        from continuity import generate, summarize
        cases = generate(self.work, 'test')
        ranks = []
        for tag in (BASE, NEW):
            ranks.append(cases.parent/f'continuity-{tag}.ranks')
            flags = ['-Ddeferred=true','-Doutcomes='+str(ranks[-1])]
            if tag == NEW:
                # The completion setting also changes an existing tail
                # decoder. Isolate taps in the same first-stage list.
                flags.append('-DcheckTaps=true')
            self.java(tag,'PredictionEval',flags,[self.a.data,cases,self.pred[tag]],
                      cases.parent/f'continuity-{tag}.summary')
        summarize(cases,*ranks,self.reports/'continuity.tsv',self.reports/'saved-keys.tsv')

    def touch(self):
        self.java(NEW, 'DailyTouch', [], [self.a.data,self.work/'test',self.keys[BASE],
                  self.keys[NEW],self.pred[NEW]/'daily-initials.bin'],self.reports/'touch.tsv')

    def switching(self):
        for tag in (BASE, NEW):
            self.replay(tag, 'zh', 'key-switch-test', tag, '-DonlyKeys=true', '-DnoDaily=true')
        self.compare('key-switch-test')

    def pack_first(self):
        codes = [c for c in EXTRA if c in self.a.languages]
        if not codes:
            return
        # Same positions and profile as primary, before entering any part of
        # the word. Keep the original group IDs for clustered resampling.
        for code in codes:
            for tag in (BASE, NEW):
                self.replay(tag,code,'test','first-'+tag,'-DfirstOnly=true')
            self.replay(NEW,code,'test','first-alone','-DfirstOnly=true','-DkeyNetOnly=true')
        if len(codes)==len(EXTRA):
            self.pack_first_report()

    def pack_first_report(self):
        test = self.work/'test'
        for mode in (BASE, NEW, 'alone'):
            if {p.stem for p in (test/('first-'+mode)).glob('??.tsv')}!=set(EXTRA):
                raise ValueError('incomplete first-key replay')
        for ref in (BASE,'alone'):
            report(test/('first-'+ref),test/'first-after',self.reports/f'pack-first-{ref}.tsv',False)

    def preedit(self):
        if 'zh' in self.a.languages:
            for name, directory in [('preedit','test'),('uniform','preedit-test')]:
                inputs = [self.a.data,self.work/directory,self.keys[BASE],self.keys[NEW],self.pred[NEW],'zh']
                for suffix in ('','-one-word'):
                    flags = ['-Dpreedit=true'] + (['-DfirstWordOnly=true'] if suffix else [])
                    self.java(NEW,'DailyContextKeys',flags,inputs,
                              self.reports/f'context-keys-zh-{name}{suffix}.tsv')
            inputs[1] = self.work/'test'
            self.java(NEW,'DailyContextKeys',['-DfirstWordOnly=true'],inputs,
                      self.reports/'context-keys-zh-one-word.tsv')

    def wordkeys(self):
        for code in ('zh','en'):
            if code in self.a.languages:
                inputs = [self.a.data,self.work/'test',self.keys[BASE],self.keys[NEW],self.pred[NEW],code]
                self.java(NEW,'DailyContextKeys',[],inputs,self.reports/f'context-keys-{code}.tsv')
                if code=='zh':
                    # Set only the adaptation signal. No choices are learned from the test rows.
                    for kind in ('pure','mixed'):
                        flags = ['-DinitialsHabit=true']
                        if kind=='mixed':
                            flags.append('-DmixedHabit=true')
                        self.java(NEW,'DailyContextKeys',flags,inputs,self.reports/f'context-keys-zh-{kind}.tsv')
                    inputs[1] = self.work/'contacts-test'
                    self.java(NEW,'DailyContextKeys',['-DthroughWord=true'],inputs,
                              self.reports/'context-keys-zh-contacts.tsv')
                    for kind in ('closing','inside'):
                        inputs[1] = self.work/(kind+'-test')/'first'
                        self.java(NEW,'DailyContextKeys',['-DfirstKeysOnly=true'],inputs,
                                  self.reports/f'context-keys-zh-{kind}.tsv')

    def pool(self):
        for sample in POOLS:
            self.java(NEW,'DailyPool',[],[self.a.data,self.pred[NEW],self.work/sample/'zh.tsv'],
                      self.reports/f'pool-{sample}.tsv')

    def verify(self):
        for sample in POOLS:
            count = verify_pool(self.reports/f'pool-{sample}.tsv', self.reports/f'{sample}.tsv')
            print('candidate pool matches displayed ranks', sample, count)

    def distant(self):
        from cloze import agreement
        # Natural 33+ character continuations and the much shorter human
        # cloze norms answer different questions. Do not pool their counts.
        flags = ['-DnoKeys=true','-DnoPrefix=true']
        for sample in ('smoltalk','transcript'):
            self.replay(NEW,'zh',sample,'word32',*flags,'-DwordWindow=32')
            self.compare(sample,'word32')
        self.replay(NEW,'zh','cloze','clip10',*flags,'-Dwindow=10')
        self.compare('cloze','clip10')
        agreement(self.work,self.reports/'agreement.tsv')
        for ref in ('clip32','word32','unrelated'):
            subprocess.run([sys.executable,HERE/'strata.py',self.work/'out/zh/pack/vocab.txt',
                            self.work/'lexical/boundaries.tsv',self.reports/f'strata-{ref}.tsv',
                            '--before',ref,*(self.work/s for s in
                            ('overflow-test','lengths','spoken','transcript','smoltalk'))],check=True)

    def summarize(self):
        measure(self.work/'test',self.reports/'letters.tsv')
        for sample in ('test', *LONG):
            self.compare(sample)
            for ref in (('clip1','clip8','clip10','clip16','clip32') if sample=='test' else ('clip10','clip32')):
                self.compare(sample, ref)
            for ref in ('word10','word32'):
                self.compare(sample,ref)
            if sample not in ('test','inside-test'):
                self.compare(sample,'unrelated')
        subprocess.run([sys.executable,HERE/'strata.py',self.work/'out/zh/pack/vocab.txt',
                        self.work/'lexical/boundaries.tsv',self.reports/'strata.tsv',
                        '--training',self.work/'out/zh',
                        *(self.work/s for s in ('test','overflow-test','lengths','spoken','transcript','smoltalk'))],check=True)


def main():
    stages = ('projection','primary','extended','closing','tails','contacts','quantities','english_lengths','japanese','risa','kdconv','smoltalk','transcript','ascend','adjacent','legacy','typed','continuity','ablate',
              'branch','pool','probes','history','cloze','touch','switching','wordkeys','preedit','pack_first','distant','summarize','verify')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work',type=Path)
    parser.add_argument('original',type=Path,help='stock source and models at e639cd7')
    parser.add_argument('ort',type=Path,help='desktop ONNX Runtime 1.20 Java JAR')
    parser.add_argument('--data',type=Path,default=ROOT/'data')
    parser.add_argument('--reports',type=Path)
    parser.add_argument('--assets',type=Path,help='newly trained files instead of those in the source tree')
    parser.add_argument('--previous-packs',type=Path,default=ROOT/'server/words/releases/languages-beta-2')
    parser.add_argument('--stages',nargs='+',choices=(*stages,'architecture','architecture_report',
                                                     'pack_first_report'),default=stages)
    parser.add_argument('--languages',nargs='+',choices=ALL,default=ALL)
    args = parser.parse_args()
    with TemporaryDirectory() as d:
        runner = Replay(args,Path(d))
        for stage in args.stages:
            getattr(runner,stage)()


if __name__ == '__main__':
    main()
