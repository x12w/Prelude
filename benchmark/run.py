#!/usr/bin/env python3
"""让各引擎做同一份题，用同一套规则模拟选词并记录结果。

用法：python3 benchmark/run.py [-e desktop,phone,android] [--part test] [--limit 20] [--out 目录]
引擎：desktop phone android
另可用 -e android,android_private --no-context 比较普通模式和测试编辑框触发的隐私模式。
结果：<输出目录>/<引擎>.tsv 和 <引擎>.json。
"""
import argparse, collections, contextlib, os, subprocess, sys, tempfile, threading, time, warnings
from pathlib import Path

import records

ROOT = Path(__file__).resolve().parents[1]
PAGE = 9          # 统一按每页 9 个候选算翻页，不受各家默认页长影响
DEPTH = 200       # 最多往后找这么多个候选
FIELDS = records.FIELDS
OURS = records.PROJECT


def engines(build):
    ours = build / 'ours'
    text = lambda name: (build / name).read_text().strip() if (build / name).exists() else ''
    java = Path(os.environ['JAVA_HOME']) / 'bin/java' if 'JAVA_HOME' in os.environ else 'java'
    jar = ours / 'onnxruntime.jar'
    if not jar.exists():  # 旧快照
        jar = os.environ.get('ORT_JAR', ROOT / 'android/jvmtest/onnxruntime-1.20.0.jar')
    data = ours / 'data' if (ours / 'data').is_dir() else ROOT / 'data'
    version = '快照 ' + text('ours/version')
    android = [java, '-Xlog:disable', '-Xmx2g', '-XX:+UseSerialGC', '-XX:ActiveProcessorCount=2',
               '-cp', f'{ours / "classes"}:{jar}', 'com.shurufa.ime.AndroidBench', data, ours / 'prediction']
    return {
        'desktop': ('本项目 桌面', version, [ours / 'shurufa-bench', ours / 'res/desktop', 'desktop']),
        'phone': ('本项目 iOS', version, [ours / 'shurufa-bench', ours / 'res/phone', 'phone']),
        'android': ('本项目 安卓', version, android),
        'android_private': ('安卓隐私模式（JVM）', version, [*android, '--private-field']),
    }


class Adapter:
    def __init__(self, command):
        self.p = subprocess.Popen(['nice', '-n', '19', *map(str, command)], stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                  encoding='utf-8', bufsize=1)
        self.errors = collections.deque(maxlen=15)
        self.reader = threading.Thread(target=lambda: self.errors.extend(self.p.stderr), daemon=True)
        self.reader.start()
        ready = self.p.stdout.readline().rstrip('\n').split('\t')
        if len(ready) != 3 or ready[0] != 'ready':
            self.fail(ready)
        self.schemes, self.features = ready[1].split(','), ready[2].split(',')
        if '--private-field' in command and 'private_field' not in self.features:
            self.close()
            raise ValueError('历史适配器不支持隐私模式，请用新版 AndroidBench 重新构建')

    def fail(self, got):
        self.p.kill()
        self.close()
        raise RuntimeError(f'适配器异常：{got!r}\n' + ''.join(self.errors))

    def ask(self, *fields):
        self.p.stdin.write('\t'.join(map(str, fields)) + '\n')
        self.p.stdin.flush()
        line = self.p.stdout.readline()
        if not line:
            self.fail(fields)
        return line.rstrip('\n')

    def list(self):
        cells = [c.split('\x1f') for c in self.ask('list', DEPTH).split('\t') if c]
        return [(t, int(n)) for t, n in cells]

    def close(self):
        with contextlib.suppress(BrokenPipeError):
            self.p.stdin.close()
        try:
            self.p.wait(30)
        except subprocess.TimeoutExpired:
            self.p.kill()
            self.p.wait()
            raise
        finally:
            self.reader.join()
            self.p.stderr.close()
            self.p.stdout.close()


def solve(engine, case, context):
    """先看整句排第几，再像用户那样逐段选词：在最靠前的可用页里选最长的正确片段。"""
    keys, parts, target = case['keys'], case['parts'], case['target']
    ends = [0]
    for part in parts:
        ends.append(ends[-1] + len(part))
    def start_input():
        if engine.ask('start', int(case['scheme'].startswith('t9')), context, keys) != 'ok':
            raise ValueError(f"适配器未接受按键 {keys}")
        return engine.list()

    original = row = start_input()
    result = dict(rank=0, first=row[0][0] if row else '', done=0, picks=0, flips=0)
    first_pick = None
    trace, at = [], 0
    while at < len(target):
        best = None
        for start in range(0, len(row), PAGE):
            for i, (text, used) in enumerate(row[start:start + PAGE], start):
                n = len(text)
                if n and target.startswith(text, at) and used in (-1, ends[at + n] - ends[at]) \
                        and (best is None or n > len(row[best][0])):
                    best = i
            if best is not None:
                break
        if best is None:
            trace.append('找不到')
            break
        text = row[best][0]
        reply = engine.ask('pick', best)
        if not at:
            first_pick = best
        at += len(text)
        trace.append(f'{text}@{best + 1}')
        result['picks'] += 1
        result['flips'] += best // PAGE
        # 消耗量和剩余量至少有一项可核实。已知两项时要求两项相符。
        if reply != str(ends[-1] - ends[at]) and not (reply == 'ok' and row[best][1] != -1):
            trace.append('切分不符')
            break
        if at < len(target):
            row = engine.list()
    else:
        result['done'] = 1
    result['trace'] = ' '.join(trace)

    # 文字相同不代表整串按键都能上屏。优先复用实际选词的结果。
    # 若先选了首页的短词，另开同样的会话核对后页候选，不改变上面的轨迹或计费。
    for index, (text, used) in enumerate(original):
        if text != target or used not in (-1, len(keys)):
            continue
        if index == first_pick:
            if not result['done']:
                continue
        elif used == -1:
            check = start_input()
            if index >= len(check) or check[index] != original[index]:
                raise ValueError(f"复核整句时第 {index + 1} 个候选发生变化 {keys}")
            if engine.ask('pick', index) != '0':
                continue
        result['rank'] = index + 1
        break
    return result


def guess(engine, case, words):
    """不打字，只按上文猜下一个词。候选正好是后文的开头就算猜中，不要求词的长短一致。"""
    row = [t for t in engine.ask('next', words).split('\t') if t]
    rank = next((i + 1 for i, t in enumerate(row) if case['target'].startswith(t)), 0)
    return dict(rank=rank, first=row[0] if row else '', done='', picks=0, flips=0,
                trace=row[rank - 1] if rank else '')


def load(path, limit):
    return records.read_bank(path, limit)[0]


def segmenter():
    warnings.filterwarnings('ignore', category=SyntaxWarning)
    sys.path.append(str(ROOT / 'data/daily/py'))
    import jieba
    jieba.setLogLevel(40)
    return lambda s: ' '.join(jieba.cut(s, HMM=False))


def run(commands, cases, jobs, no_context, timing):
    adapters = [None] * jobs
    results, errors = [None] * len(cases), []
    lock, following = threading.Lock(), iter(range(len(cases)))
    cut = None

    def work(slot):
        nonlocal cut
        try:
            pair = adapters[slot] = []
            pair.extend(Adapter(command) for command in commands)
            if any('words' in e.features for e in pair):
                with lock:
                    if cut is None:
                        cut = segmenter()
            while not errors:
                with lock:
                    i = next(following, None)
                if i is None:
                    return
                case = cases[i]
                board = 't9' if case['scheme'].startswith('t9') else 'pinyin'
                engine = next((e for e in pair if board in e.schemes), None)
                if engine is None:
                    continue
                context = case['context']
                if 'words' in engine.features:
                    context = cut(context)
                if case['scheme'] == 'next':
                    if 'next' in engine.features:
                        results[i] = guess(engine, case, context)
                    continue
                if no_context or 'context' not in engine.features:
                    context = ''
                results[i] = solve(engine, case, context)
        except Exception as e:
            errors.append(e)

    threads = [threading.Thread(target=work, args=(i,)) for i in range(jobs)]
    [t.start() for t in threads]
    [t.join() for t in threads]
    try:
        if errors:
            raise errors[0]
        # 计时单独做，只用一个进程，避免并行互相拖慢。
        times = []
        for case in [c for c in cases if c['scheme'] == 'full' and not c['domain'].startswith(('word', 'place', 'term'))][:timing]:
            times += map(int, adapters[0][0].ask('time', 0, '', case['keys']).split('\t'))
        info = dict(schemes=[x for e in adapters[0] for x in e.schemes], features=adapters[0][0].features, key_us=sorted(times))
        return results, info
    finally:
        for pair in adapters:
            for e in pair or ():
                e.close()


def output_dir(root, args):
    if args.out:
        return args.out.resolve()
    if not (args.limit or args.no_context or args.cases or args.build):
        return root / f'v{records.SCORING}' / args.part
    root.mkdir(parents=True, exist_ok=True)
    stem = args.cases.stem if args.cases else args.part
    label = f'sample-{args.limit}' if args.limit else 'custom'
    return Path(tempfile.mkdtemp(prefix=f'{stem}-{label}-', dir=root))


def main():
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument('-e', '--engines', default='desktop,phone,android')
    cli.add_argument('--part', choices=('dev', 'test', 'fields-dev', 'fields-test', 'chat-dev', 'chat-test'), default='test',
                     help='调参用 dev，汇报用 test；fields- 开头的是专业领域题')
    cli.add_argument('--limit', type=int, default=0, help='每个领域、每种输入方式最多几题')
    cli.add_argument('--jobs', type=int, default=3, help='同一引擎的进程数；引擎之间总是依次运行')
    cli.add_argument('--no-context', action='store_true', help='不提供上文')
    cli.add_argument('--timing', type=int, default=30, help='用多少句测每键耗时')
    cli.add_argument('--cases', type=Path)
    cli.add_argument('--build', type=Path, help='指定构建目录用于复测历史快照')
    cli.add_argument('--out', type=Path)
    a = cli.parse_args()
    if a.limit < 0 or a.timing < 0 or a.jobs < 1:
        cli.error('--limit 和 --timing 不能为负，--jobs 必须为正整数')
    root = Path(os.environ.get('DATA', ROOT / 'data')).resolve() / 'benchmark'
    build = a.build.resolve() if a.build else root / 'build'
    if not build.is_dir():
        cli.error(f'构建目录不存在 {build}，请先运行 bash benchmark/build.sh')
    with records.locked(build, shared=True):
        run_suite(cli, a, root, build)


def run_suite(cli, a, root, build):
    path = (a.cases or root / f'cases/{a.part}.tsv').resolve()
    known = engines(build)
    names = a.engines.split(',')
    if len(names) != len(set(names)) or not set(names) <= known.keys():
        cli.error('引擎名重复或不支持，可用引擎 ' + ','.join(known))
    if 'android_private' in names and not a.no_context:
        cli.error('模拟测试编辑框的 android_private 需要 --no-context')
    try:
        cases, digest = records.read_bank(path, a.limit)
        meta = dict(cases=str(path), cases_sha256=digest, context=not a.no_context,
                    limit=a.limit, scoring=records.SCORING)
        out = output_dir(root / 'runs', a)
        if out.exists():
            with records.locked(out, shared=True):
                current = records.check_folder(out, meta)
                current.update({n: {'version': known[n][1]} for n in OURS.intersection(names)})
                records.check_snapshots(current)
        if not a.build and OURS.intersection(names):
            import snapshot
            snapshot.check(build)
        out.mkdir(parents=True, exist_ok=True)
    except (OSError, ValueError, KeyError) as exc:
        cli.error(str(exc))
    print(f'结果目录 {out}，抽取 {len(cases)} 题', flush=True)
    for name in names:
        title, version, *commands = known[name]
        begin = time.time()
        results, info = run(commands, cases, a.jobs, a.no_context, a.timing)
        info.update(meta, name=title, version=version, load=os.getloadavg()[0], date=time.strftime('%Y-%m-%d %H:%M'))
        rows = {c['id']: {**c, **r} for c, r in zip(cases, results, strict=True) if r}
        records.validate(name, info, cases, rows)
        records.save(out, name, info, ('\t'.join(str(r[k]) for k in FIELDS) for r in rows.values()))
        print(f'{title}：{sum(r is not None for r in results)} 题，{time.time() - begin:.0f} 秒', flush=True)


if __name__ == '__main__':
    main()
