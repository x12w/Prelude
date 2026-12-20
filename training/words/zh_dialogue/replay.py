"""Optional offline replays in a disposable copy of the project model.

Use a new directory outside the repo. Require a byte-for-byte baseline rebuild
before the experiments. No app assets, pack or production grammar edits.
"""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

from common import BLOCK, CHANT, HAN, HERE, ROOT, digest, inventory, read, require, write
from phonetic import codes, decode, normalized, source_ids, syllables

JAR = ROOT / 'android/jvmtest/onnxruntime-1.20.0.jar'
EVAL = 'android/jvmtest/PredictionEval.java'
SOURCE = 'android/src/com/shurufa/ime'
MODEL = 'prediction/spoken.bin'
STREAM = ROOT / 'data/daily/out/zh'
MODES = ('full', 'initial', 'mixed', 'first', 't9', 't9_initial')
GROUPS = r"""training/chat_patterns.py training/chat_prior.py training/spoken/grammar.py
training/spoken/count.rs training/spoken/fit.py training/spoken/phrases.txt
training/spoken/checks.txt data/lexicon.tsv data/bigram.tsv data/lm/vocab.txt
docs/daily-prediction/streams.sha256 prediction/exclusions.txt
prediction/context.tsv prediction/words.tsv prediction/incomplete.tsv
prediction/chat-links.tsv prediction/chat.tsv prediction/sentence.bin
prediction/spoken.bin prediction/chat-spellings.bin prediction/daily-zh.bin
prediction/daily-zh-links.bin prediction/aligned-zh.bin prediction/classics.bin
prediction/official.tsv prediction/spellings.tsv prediction/candidates.onnx""".split()


def snapshot(work):
    require(not work.is_relative_to(ROOT) and not work.exists(), 'use a new directory outside the repo')
    work.mkdir(parents=True)
    assets = [ROOT / k for k in GROUPS + [EVAL]]
    assets.extend(sorted((ROOT / SOURCE).glob('*.java')))
    assets.extend(HERE / k for k in ['inventory.tsv', 'readings.tsv', 'DialogueProbe.java'])
    rev = {str(x.relative_to(ROOT)): digest(x) for x in assets + [JAR]}
    for x in assets:
        to = work / x.relative_to(ROOT)
        to.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(x, to)
        require(digest(to) == rev[str(x.relative_to(ROOT))], 'changed while snapshotting ' + str(x))
    (work / 'snapshot.json').write_text(
        json.dumps(rev, indent=2, sort_keys=True) + '\n', encoding='utf-8'
    )
    (work / 'tmp').mkdir()
    (work / 'classes').mkdir()
    subprocess.run(
        [
            'javac',
            '--release',
            '8',
            '-nowarn',
            '-encoding',
            'UTF-8',
            '-cp',
            JAR,
            '-sourcepath',
            'android/src',
            '-d',
            'classes',
            EVAL,
            (HERE / 'DialogueProbe.java').relative_to(ROOT),
        ],
        cwd=work,
        check=True,
    )


def fit(work, path):
    cli = [sys.executable, '-B', 'training/spoken/fit.py', path, '--work', STREAM]
    subprocess.run(cli, cwd=work, check=True)


def probe(work, cases, model, target):
    require(target != cases and target != model, 'paths')
    cli = [
        'java',
        '-Xmx1152m',
        '-Djava.io.tmpdir=' + str(work / 'tmp'),
        '-cp',
        str(work / 'classes') + os.pathsep + str(JAR),
        'com.shurufa.ime.DialogueProbe',
        work / 'data',
        cases,
        model,
        target,
    ]
    subprocess.run(cli, cwd=work, check=True)


def test_forms(forms, py):
    for w in sorted(py):
        if len(w) < 2 or len(w) > 12 or CHANT.search(w):
            continue
        if all(tag['适用'] == '仅分析' for tag in forms[w]):
            continue
        for i, syl in enumerate(py[w][0]):
            for mode, letters in codes(syl).items():
                if i and letters == codes(py[w][0][0])[mode]:
                    continue
                if len(w) == 2 and mode == 'first':
                    continue
                yield ('主读' if i == 0 else '备读', mode, '', letters, w)


def initial(work, pool):
    snapshot(work)
    forms = inventory()
    py = dict(syllables(forms))
    baseline = work / 'rebuild.bin'
    fit(work, baseline)
    require(digest(baseline) == digest(work / MODEL), 'PSR1 rebuild did not reproduce current asset')
    cases = work / 'inventory.cases'
    rows = list(dict.fromkeys(test_forms(forms, py)))
    write(cases, [], rows)
    print('baseline invocations', len(rows), flush=True)
    return pool.submit(probe, work, cases, work / 'prediction', work / 'inventory.ranks')


def check_work(work):
    require(not work.is_relative_to(ROOT), 'work area must be outside project')
    rev = json.loads((work / 'snapshot.json').read_text(encoding='utf-8'))
    for name, fingerprint in rev.items():
        file = ROOT / name if name.endswith('.jar') else work / name
        require(digest(file) == fingerprint, f'changed evaluation asset {name}')
        if name.endswith(('inventory.tsv', 'readings.tsv', 'DialogueProbe.java')):
            require(digest(ROOT / name) == fingerprint, f'changed test input {name}')
    require(digest(work / 'rebuild.bin') == digest(work / MODEL), 'unconfirmed baseline')


def pilot_rows():
    return list(read(HERE / 'pilot.tsv', '写法 组别 场景 批次'))


def brief_rows():
    return list(read(HERE / 'brief.tsv', '写法 组别 场景 批次'))


def pilot_text(rows):
    groups = {}
    for row in rows:
        key = row['组别'], row['场景']
        groups.setdefault(key, []).append(row['写法'])
    return '\n'.join(kind + ' ' + ' '.join(v) for (kind, _), v in groups.items()) + '\n'


VARIANTS = ('single', 'compact', 'small', 'expanded', 'brief')
MODELS = ('prediction', *VARIANTS)


def cohort(rows, name):
    require(name in VARIANTS, 'invalid cohort')
    if name == 'brief':
        return brief_rows()
    if name == 'compact':
        chosen = (HERE / 'conservative.txt').read_text(encoding='utf-8').split()
        batch = [r for r in rows if r['写法'] in chosen and r['批次'] == '小样']
        require(len(batch) == len(chosen) == len(set(chosen)), 'bad compact subgroup')
        return batch
    if name == 'single':
        return [row for row in rows if row['写法'] == '何意味']
    return [row for row in rows if name == 'expanded' or row['批次'] == '小样']


def trial_models(work, variants=VARIANTS):
    check_work(work)
    base = source_ids(work / 'data/lexicon.tsv')
    old = decode(work / MODEL, base)
    readings = dict(syllables(inventory()))
    candidates = pilot_rows()
    all_rows = candidates + brief_rows()
    require(len(all_rows) == len(set(x['写法'] for x in all_rows)), 'duplicates in pilot')
    for it in all_rows:
        w = it['写法']
        if len(w) == 2:
            require(it['批次'] == '短答' and it['组别'] == 'daily', 'bad two-character trial')
        else:
            require(
                it['批次'] in ('小样', '扩展')
                and it['组别'] in ('daily', 'casual')
                and 3 <= len(w) <= 12,
                'bad trial ' + w,
            )
        require(
            not BLOCK.search(w) and not CHANT.search(w) and w not in old and readings[w][1] != '改读',
            'not a new unambiguous pilot form ' + w,
        )
    phrases = work / 'training/spoken/phrases.txt'
    before = phrases.read_bytes()
    for name in variants:
        folder = work / name
        shutil.copytree(work / 'prediction', folder)
        selected = cohort(candidates, name)
        extra = pilot_text(selected).encode()
        (work / (name + '.txt')).write_bytes(extra)
        try:
            phrases.write_bytes(before + b'\n' + extra)
            fit(work, folder / 'spoken.bin')
        finally:
            phrases.write_bytes(before)
        now = decode(folder / 'spoken.bin', base)
        require(now.keys() - old.keys() == {r['写法'] for r in selected}, 'unexpected PSR1 difference')
        require(
            len(old) == len(now) and all(old[w][0] == '组合' for w in old.keys() - now.keys()),
            'unexpected eviction of an authored entry',
        )
        require(all(now[w] == old[w] for w in old.keys() & now.keys()), 'changed reading or group')
        for row in selected:
            w = row['写法']
            require(now[w] == (row['组别'], normalized(readings[w][0][0])), 'reading mismatch for ' + w)
        print(name, 'displaced', len(old.keys() - now.keys()), flush=True)
    check_work(work)


def coded(word, syllable):
    for mode, letters in codes(syllable).items():
        if mode == 'first' and len(word) < 3:
            continue
        yield mode, '', letters, word


def psr_cases(old, pilot, checks):
    for w, (kind, py) in old.items():
        for variant in coded(w, py):
            yield ('原有' + kind, *variant)
    readings = dict(syllables(inventory()))
    for it in pilot:
        w = it['写法']
        for variant in coded(w, readings[w][0][0]):
            yield (it['批次'], *variant)
    from pypinyin import lazy_pinyin

    for line in checks.read_text(encoding='utf-8').splitlines():
        if line and not line.startswith('#'):
            cat, *words = line.split()
            for w in words:
                if BLOCK.search(w) or not HAN.fullmatch(w):
                    continue
                for variant in coded(w, ' '.join(lazy_pinyin(w))):
                    yield ('项目自测-' + cat, *variant)
    for row in read(HERE / 'homophones.tsv'):
        for mode in (row['模式'], 't9' if row['模式'] == 'full' else 't9_initial'):
            yield ('同码语境', mode, row['本人前文'], row['输入码'], row['目标'])
    for w in (
        '何意味',
        '我没招了',
        '何意味啊',
        '你这何意味',
        '我请问呢',
        '这波何意味',
        '这合理吗',
        '没收到',
        '还以为',
        '还有我',
        '很意外',
        '会因为',
        '还因为',
        '何以为',
        '这何意味',
        '这是何意味',
        '何意味这是',
        '啥意思',
        '什么意思',
        '笑死我了',
        '我真没招了',
        '火影忍者',
        '我方向键坏了',
        '你认真的吗',
        '发错了',
        '好哒',
        '好滴',
        '好的',
    ):
        syl = readings[w][0][0] if w in readings else ' '.join(lazy_pinyin(w))
        for variant in coded(w, syl):
            yield ('重点短语', *variant)
        for i in range(max(2, len(w) - 4), min(9, len(w))):
            yield ('重点接续', 'next', w[:i], '', w[i:])


def compare(work, pool):
    check_work(work)
    base = source_ids(work / 'data/lexicon.tsv')
    old = decode(work / MODEL, base)
    require(
        all(
            p.read_text(encoding='utf-8') == pilot_text(cohort(pilot_rows(), p.stem))
            for p in (work / (n + '.txt') for n in VARIANTS)
        ),
        'pilot changed after fitting',
    )
    cases = list(dict.fromkeys(psr_cases(old, pilot_rows(), work / 'training/spoken/checks.txt')))
    if (work / 'model.cases').exists():
        require(
            [l.split('\t') for l in (work / 'model.cases').read_text(encoding='utf-8').splitlines()]
            == [list(row) for row in cases],
            'model cases changed',
        )
    else:
        write(work / 'model.cases', [], cases)
    print('model comparison', len(cases), flush=True)
    return {
        name: pool.submit(probe, work, work / 'model.cases', work / name, work / (name + '.ranks'))
        for name in MODELS
    }


def suffix_cases():
    for x in read(HERE / 'continuations.tsv', '主题 场景 本人前文 续写 备注'):
        for t in x['续写'].split():
            yield ('句内续写', 'next', x['本人前文'], '', t)


def continuation_check(work):
    check_work(work)
    write(work / 'suffix.cases', [], suffix_cases())
    for name in MODELS:
        probe(work, work / 'suffix.cases', work / name, work / (name + '.suffix'))
        print('continuations', name, flush=True)


def next_cases():
    for r in read(HERE / 'next.tsv'):
        yield '训练开头接词', 'next', r['分句开头'], '', r['下一词']


def next_check(work, jobs):
    check_work(work)
    tests = work / 'openers.cases'
    write(tests, [], next_cases())
    with ThreadPoolExecutor(max_workers=jobs) as pool:
        tasks = [pool.submit(probe, work, tests, work / n, work / (n + '.openers')) for n in MODELS]
        for n, task in zip(MODELS, tasks, strict=True):
            task.result()
            print('openers', n, flush=True)


def broad_replay(work, pool, variants=VARIANTS):
    return {
        name: pool.submit(
            probe, work, work / 'inventory.cases', work / name, work / (name + '.inventory')
        )
        for name in variants
    }


def audit_selection(queries, kind):
    """Keep all targeting/continuation tests and deterministic samples of both larger sweeps."""
    two = {r['写法'] for r in brief_rows()}
    for i, row in enumerate(queries):
        if (
            kind == 'suffix'
            or i % 211 == 0
            or (kind == 'model' and not row[0].startswith('原有'))
            or (kind == 'inventory' and row[4] in two)
        ):
            yield i, row


def audit_runs(work):
    check_work(work)

    def rows():
        for kind in ('inventory', 'model', 'suffix'):
            data = (work / (kind + '.cases')).read_text(encoding='utf-8').splitlines()
            for _, row in audit_selection((l.split('\t') for l in data), kind):
                yield row

    inputs = work / 'audit.cases'
    write(inputs, [], rows())
    for name in MODELS:
        cli = [
            'java',
            '-Xmx1152m',
            '-Djava.io.tmpdir=' + str(work / 'tmp'),
            '-Ddeferred=true',
            '-Doutcomes=' + str(work / (name + '.verify')),
            '-cp',
            str(work / 'classes') + os.pathsep + str(JAR),
            'com.shurufa.ime.PredictionEval',
            work / 'data',
            inputs,
            work / name,
        ]
        subprocess.run(cli, cwd=work, check=True, stdout=subprocess.DEVNULL)
        print('independent harness', name, flush=True)


def run(work, jobs):
    with ThreadPoolExecutor(max_workers=jobs) as pool:
        first = initial(work, pool)
        trial_models(work)
        cases = compare(work, pool)
        broad = broad_replay(work, pool)
        first.result()
        print('inventory complete', flush=True)
        for name, future in cases.items():
            future.result()
            print('done', name, flush=True)
        for name, future in broad.items():
            future.result()
            print('inventory', name, flush=True)
    continuation_check(work)
    next_check(work, jobs)
    audit_runs(work)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('work', type=Path)
    cli.add_argument('--jobs', type=int, choices=(1, 2, 3), default=1)
    args = cli.parse_args()
    run(args.work.resolve(), args.jobs)
