"""Offline recall on editorial probes. No natural holdout or end-user logs."""

from collections import defaultdict
import json

from common import BLOCK, HERE, ROOT, digest, read, require, write
from materials import TRIAL, VOCAB
from phonetic import NINE, decode
from replay import (
    MODES,
    MODELS,
    VARIANTS,
    check_work,
    cohort,
    pilot_rows,
    brief_rows,
    pilot_text,
    audit_selection,
    psr_cases,
    suffix_cases,
    test_forms,
)

NAMES = dict(
    prediction='原表', single='单词', compact='精简', small='小样', expanded='扩展', brief='短答'
)
N = list(NAMES.values())
HEAD = ['组', '模式', '本人前文', '字母', '目标', '实际按键']
METRICS = '案例数 第一 前三 前五 新进前五 跌出前五 新进第一 跌出第一'.split()


def ok(rank, n=5):
    return 0 < rank <= n


def measures(rows, index):
    count = first = three = five = up = down = leaders = lost = 0
    for row in rows:
        count += 1
        before, value = row[0], row[index]
        first += value == 1
        three += ok(value, 3)
        five += ok(value)
        up += ok(value) and not ok(before)
        down += ok(before) and not ok(value)
        leaders += before != 1 and value == 1
        lost += before == 1 and value != 1
    return [count, first, three, five, up, down, leaders, lost]


def ranked(path, tests):
    with path.open(encoding='utf-8') as f:
        for line, query in zip(f, tests, strict=True):
            parts = line.rstrip('\n').split('\t')
            require(len(parts) == 12 and tuple(parts[:5]) == query, 'stale or misaligned ' + path.name)
            kind, mode, ctx, letters, word = query
            actual = letters.translate(NINE) if mode.startswith('t9') else letters
            require(parts[5] == actual and not BLOCK.search(word + ctx), 'invalid input ' + word)
            pos = int(parts[6])
            top = parts[7:]
            require(0 <= pos and (not ok(pos) or top[pos - 1] == word), 'rank mismatch ' + word)
            yield pos, top


def safe_preview(top):
    return ' / '.join('〔略〕' if BLOCK.search(s) else s for s in top if s)


def actual(q):
    return q[3].translate(NINE) if q[1].startswith('t9') else q[3]


def compare_outcomes(work, tests, suffix):
    def path(name):
        return work / (
            'inventory.ranks' if name == 'prediction' and suffix == '.inventory' else name + suffix
        )

    outcomes = [ranked(path(name), tests) for name in MODELS]
    for q, results in zip(tests, zip(*outcomes, strict=True), strict=True):
        ranks, examples = zip(*results, strict=True)
        yield q, ranks, examples


def source_check(work, base, old):
    check_work(work)
    snapshot = json.loads((work / 'snapshot.json').read_text(encoding='utf-8'))
    for name in ('data/lexicon.tsv', 'prediction/exclusions.txt'):
        require(digest(ROOT / name) == snapshot[name], 'baseline changed for ' + name)
    removed = {}
    for name in VARIANTS:
        target = work / name / 'spoken.bin'
        group = cohort(pilot_rows(), name)
        txt = pilot_text(group)
        require((work / (name + '.txt')).read_text(encoding='utf-8') == txt, 'trial configuration')
        new = decode(target, base)
        new_words = {r['写法'] for r in group}
        removed[name] = old.keys() - new.keys()
        require(
            len(new) == len(old)
            and new.keys() - old.keys() == new_words
            and all(old[w][0] == '组合' for w in removed[name]),
            'bad proposal ' + name,
        )
    return snapshot, removed


def baseline(work, folder, info, forms, py, vocab):
    test = list(dict.fromkeys(test_forms(forms, py)))
    values = defaultdict(dict)
    counts = defaultdict(list)
    details = []
    targets = set()
    for q, (rank, top) in zip(test, ranked(work / 'inventory.ranks', test), strict=True):
        tag, mode, ctx, letters, w = q
        counts[tag, mode].append((rank,))
        details.append((*q, actual(q), rank))
        if tag == '主读':
            targets.add(w)
            values[w][mode] = rank
    write(folder / '查缺' / '按键及排名.tsv', HEAD + ['原表排名'], details)
    write(
        folder / '查缺' / '覆盖数.tsv',
        ['输入', '模式'] + METRICS[:4],
        ((tag, m, *measures(v, 0)[:4]) for (tag, m), v in counts.items()),
    )
    status = {m: measures(counts['主读', m], 0)[:4] for m in MODES}
    info.update(inventory_cases=len(test), probed=len(targets), coverage=status)
    fields = [
        '写法',
        '主题',
        '适用',
        '用途',
        '拼音',
        '简拼码',
        '全拼名次',
        '纯简拼名次',
        '末字简拼名次',
        '首字全拼名次',
        '九键全拼名次',
        '九键简拼名次',
        '原口语表',
        '依据',
        '试验批次',
    ]
    rows = []
    for row in vocab:
        w = row[0]
        if w not in targets:
            continue
        result = values[w]
        require(len(result) == (5 if len(w) == 2 else 6), 'missing key mode ' + w)
        rows.append(
            (
                w,
                row[3],
                row[2],
                row[1],
                row[10],
                row[12],
                *(result.get(m, '') for m in MODES),
                row[17],
                row[21],
                row[18],
            )
        )
    write(folder / '查缺' / '各写法排名.tsv', fields, rows)
    misses = [r for r in rows if not ok(r[6])]
    require(len(misses) == status['full'][0] - status['full'][3], 'wrong number of uncovered phrases')
    write(folder / '查缺' / '全拼未进前五.tsv', fields, misses)
    write(folder / '回放输入' / '词表检查.tsv', [], test)
    return values


def prediction(work, folder, info, old, removed, reference):
    tests = list(dict.fromkeys(psr_cases(old, pilot_rows(), work / 'training/spoken/checks.txt')))
    write(folder / '回放输入' / '口语表对照.tsv', [], tests)
    detail, comparisons, losses, progress = [], [], [], []
    records = defaultdict(list)
    old_by_word = defaultdict(list)
    by_task = defaultdict(list)
    compact = {x['写法'] for x in cohort(pilot_rows(), 'compact')}
    for q, ranks, examples in compare_outcomes(work, tests, '.ranks'):
        tag, mode, ctx, key, w = q
        original = tag.startswith('原有')
        query = (*q, actual(q))
        if original:
            old_by_word[w].append(ranks)
            records['原表全部'].append(ranks)
            if tag != '原有组合':
                records['原有手写'].append(ranks)
            changed = any((ok(ranks[0]) and not ok(v)) or (ranks[0] == 1 and v != 1) for v in ranks[1:])
            if changed:
                for i, name in enumerate(VARIANTS, 1):
                    if (ok(ranks[0]) and not ok(ranks[i])) or (ranks[0] == 1 and ranks[i] != 1):
                        losses.append(
                            (
                                NAMES[name],
                                tag,
                                w,
                                mode,
                                actual(q),
                                '是' if w in removed[name] else '否',
                                ranks[0],
                                ranks[i],
                                '是' if not ok(ranks[i]) else '否',
                                safe_preview(examples[0]),
                                safe_preview(examples[i]),
                            )
                        )
        if tag in ('小样', '扩展'):
            require(reference[w][mode] == ranks[0], 'inconsistent baseline ' + w)
            records['试验全体'].append(ranks)
            if w in compact:
                records['精简词目'].append(ranks)
            progress.append((*query, *ranks))
        if tag in ('重点短语', '重点接续', '同码语境'):
            detail.append((*query, *ranks, *(safe_preview(e) for e in examples)))
        if tag in ('小样', '扩展', '同码语境', '项目自测-neutral', '重点短语', '重点接续') or original:
            comparisons.append((*query, *ranks))
        records[tag].append(ranks)
        by_task['原表全部' if original else tag, mode].append(ranks)
    require(old.keys() == old_by_word.keys(), 'old set incomplete')
    write(folder / '重点短语与同码语境.tsv', HEAD + N + [k + '前五' for k in N], detail)
    guard = []
    for item in detail:
        if item[0] != '同码语境':
            continue
        ranks = item[len(HEAD) : len(HEAD) + len(N)]
        previews = item[len(HEAD) + len(N) :]
        for i, name in enumerate(N[1:], 1):
            if (ranks[0] == 1 and ranks[i] != 1) or (ok(ranks[0]) and not ok(ranks[i])):
                guard.append((name, *item[1 : len(HEAD)], ranks[0], ranks[i], previews[0], previews[i]))
    write(
        folder / '同码语境退步.tsv',
        ['版本', *HEAD[1:], '原表排名', '试验排名', '原表前五', '试验前五'],
        guard,
    )
    write(folder / '试验词按键排名.tsv', HEAD + N, progress)
    write(folder / '查缺' / '各版本排名.tsv', HEAD + N, comparisons)
    write(
        folder / '旧词首选或前五退步.tsv',
        '版本 原组 写法 模式 按键 口语表移出 原表排名 试验排名 跌出前五 原表前五 试验前五',
        losses,
    )
    displaced = []
    for i, name in enumerate(VARIANTS, 1):
        for w in sorted(removed[name]):
            n, first, _, top, gain, lose, *_ = measures(old_by_word[w], i)
            records['让位给' + NAMES[name]].extend(old_by_word[w])
            displaced.append(
                (
                    NAMES[name],
                    w,
                    old[w][1],
                    n,
                    sum(v[0] == 1 for v in old_by_word[w]),
                    first,
                    sum(ok(v[0]) for v in old_by_word[w]),
                    top,
                    gain,
                    lose,
                )
            )
    write(
        folder / '模型移出词.tsv',
        '版本 原有组合 读音 模式数 原来第一 现在第一 原来前五 现在前五 新进前五 跌出前五',
        displaced,
    )
    stats = {
        k: {name: measures(v, index) for index, name in enumerate(MODELS)} for k, v in records.items()
    }
    write(
        folder / '各组对照.tsv',
        ['范围', '版本'] + METRICS,
        ((tag, NAMES[name], *arr) for tag, tab in stats.items() for name, arr in tab.items()),
    )
    write(
        folder / '各模式对照.tsv',
        ['范围', '模式', '版本'] + METRICS,
        (
            (tag, mode, NAMES[name], *measures(v, index))
            for (tag, mode), v in by_task.items()
            for index, name in enumerate(MODELS)
        ),
    )
    info.update(
        model_cases=len(tests),
        old_coverage=stats['原表全部'],
        pilot_stats=stats['小样'],
        all_pilot_stats=stats['试验全体'],
        compact_stats=stats['精简词目'],
        drops=len(losses),
        context_stats=stats['同码语境'],
        evictions={k: len(v) for k, v in removed.items()},
        regression_fields=METRICS,
    )
    for i, name in enumerate(MODELS):
        if not i:
            continue
        require(
            stats['原表全部'][name][5] == sum(a[0] == NAMES[name] and a[8] == '是' for a in losses),
            'loss count mismatch',
        )


def continuations(work, folder, info):
    tests = list(suffix_cases())
    write(folder / '回放输入' / '本人续写.tsv', [], tests)
    meta = {x['本人前文']: x for x in read(HERE / 'continuations.tsv')}
    groups = defaultdict(lambda: defaultdict(list))
    words = []
    for q, ranks, examples in compare_outcomes(work, tests, '.suffix'):
        ctx = q[2]
        theme, scene = meta[ctx]['主题'], meta[ctx]['场景']
        for label in ('全部', theme):
            groups[label][ctx].append(ranks)
        if not ('何意' in ctx and scene == '接网络梗'):
            groups['剔除何意接梗前文'][ctx].append(ranks)
        words.append((theme, scene, ctx, q[4], *ranks, *(safe_preview(e) for e in examples)))
    write(
        folder / '逐条续写.tsv',
        ['主题', '场景', '本人前文', '目标词尾'] + N + [n + '前五' for n in N],
        words,
    )

    def scores(rows, i):
        best = [min((r[i] or 99) for r in alts) for alts in rows.values()]
        return [
            len(rows),
            sum(r == 1 for r in best),
            sum(ok(r, 3) for r in best),
            sum(ok(r) for r in best),
            sum(len(v) for v in rows.values()),
            sum(ok(r[i]) for v in rows.values() for r in v),
        ]

    stats = {key: {n: scores(rows, i) for i, n in enumerate(MODELS)} for key, rows in groups.items()}
    write(
        folder / '分主题续写.tsv',
        '主题 版本 前文数 至少一个第一 至少一个前三 至少一个前五 词尾数 逐词尾前五',
        ((k, NAMES[v], *arr) for k, row in stats.items() for v, arr in row.items()),
    )
    info.update(suffix_stats=stats['全部'], without_family=stats['剔除何意接梗前文'])


def evaluate(work, out, info, forms, py, base, old, vocab):
    folder = out / TRIAL
    snapshot, removed = source_check(work, base, old)
    for name in VARIANTS:
        target = folder / '试验输入' / (NAMES[name] + '.txt')
        target.parent.mkdir(exist_ok=True, parents=True)
        target.write_text(pilot_text(cohort(pilot_rows(), name)), encoding='utf-8')
    write(
        folder / '试验输入' / '选词记录.tsv',
        '写法 组别 场景 批次',
        (r.values() for r in pilot_rows() + brief_rows()),
    )
    info['psr1_hashes'] = {n: digest(work / n / 'spoken.bin') for n in MODELS}
    write(folder / '回放输入' / '基线文件指纹.tsv', '项目内路径 SHA256', sorted(snapshot.items()))
    reference = baseline(work, folder, info, forms, py, vocab)
    prediction(work, folder, info, old, removed, reference)
    continuations(work, folder, info)
    coverage_checks(work, out, info, forms, py, vocab)
    audit(work, folder, info)
    opening_checks(work, folder, info)


def audit(work, folder, info):
    checks = []
    for task, source in [('inventory', '词表检查'), ('model', '口语表对照'), ('suffix', '本人续写')]:
        p = folder / '回放输入' / (source + '.tsv')
        questions = (l.split('\t') for l in p.read_text(encoding='utf-8').splitlines())
        checks.extend((task, i, q) for i, q in audit_selection(questions, task))
    actual = (work / 'audit.cases').read_text(encoding='utf-8').splitlines()
    require(actual == ['\t'.join(q) for t, i, q in checks], 'official harness inputs mismatch')
    comparisons = []
    for name in MODELS:
        results = (work / (name + '.verify')).read_text(encoding='utf-8').splitlines()
        references = {}
        for task, fp in [
            ('inventory', 'inventory.ranks' if name == 'prediction' else name + '.inventory'),
            ('model', name + '.ranks'),
            ('suffix', name + '.suffix'),
        ]:
            references[task] = [
                int(l.split('\t')[6]) for l in (work / fp).read_text(encoding='utf-8').splitlines()
            ]
        for (task, i, q), row in zip(checks, results, strict=True):
            p = row.split('\t')
            value = references[task][i]
            require(
                len(p) == 4 and p[:2] == q[:2] and int(p[2]) == (value if ok(value) else 0),
                'official harness differs at ' + name + ' ' + repr(q),
            )
        comparisons.append((NAMES[name], len(results), 0))
    write(folder / '回放输入' / '项目评测器复核.tsv', '版本 复核案例 前五名次不一致', comparisons)
    info['crosscheck'] = len(checks)


def coverage_checks(work, out, info, forms, py, vocab):
    """Use fixed subsets and a common complement across all variants.

    Keep two-character replies apart from the original 3+ character trials.
    A weak empty-context rank alone is not a prescriptive replacement rule.
    """
    require(tuple(NAMES) == MODELS, 'model label order')
    path = out / TRIAL / '查缺'
    tests = list(dict.fromkeys(test_forms(forms, py)))
    meta = {r[0]: r for r in vocab}

    def group(n):
        return {r['写法']: r for r in read(out / VOCAB / (n + '.tsv'))}

    short = group('常用短回复')
    opening = group('常用开头')
    topical = group('网聊补充')
    candidates = {r['写法'] for r in pilot_rows() + brief_rows()}
    two = {r['写法'] for r in brief_rows()}
    by_class = defaultdict(list)
    all_tests = []
    tracked = []
    missed = []
    eligible = set()
    firsts = []
    for q, ranks, examples in compare_outcomes(work, tests, '.inventory'):
        tag, mode, ctx, letters, w = q
        row = meta[w]
        observation = (*q, actual(q), *ranks)
        all_tests.append(observation)
        if tag != '主读':
            continue
        categories = ['主读全部', ('两字' if len(w) == 2 else '三字及以上')]
        if w not in candidates:
            categories.append('未列入任何试验')
        if w in short:
            categories.append('常用短回复')
        if w in opening:
            categories.append('常用开头')
        if w in topical:
            categories.append('网聊补充')
        if w in two:
            categories.append('短答试验词')
            tracked.append((*observation, safe_preview(examples[0]), safe_preview(examples[-1])))
        for group_name in categories:
            by_class[group_name, mode].append(ranks)
            by_class[group_name, '合计'].append(ranks)
        if mode == 'full' and w in short and not ok(ranks[0]):
            item = short[w]
            if len(w) == 2 and row[16] == '可编码' and row[17] == '未收':
                eligible.add(w)
            missed.append(
                (
                    w,
                    len(w),
                    item['意图'],
                    int(item['整条消息']),
                    item['语体'],
                    item['适用'],
                    row[10],
                    letters,
                    row[16],
                    row[18],
                    *ranks,
                    safe_preview(examples[0]),
                    item['用法提示'],
                )
            )
        for i, name in enumerate(MODELS[1:], 1):
            if (ranks[0] == 1 and ranks[i] != 1) or (ok(ranks[0]) and not ok(ranks[i])):
                firsts.append(
                    (
                        NAMES[name],
                        w,
                        mode,
                        actual(q),
                        ranks[0],
                        ranks[i],
                        '是' if w in candidates else '否',
                        safe_preview(examples[0]),
                        safe_preview(examples[i]),
                    )
                )
    require(eligible == two, 'two-character trial differs from recorded baseline')
    require(len(tracked) == 5 * len(two), 'missing two-character tests')
    write(path / '全词表各版本排名.tsv', HEAD + N, all_tests)
    write(
        path / '主读分组对照.tsv',
        ['范围', '模式', '版本'] + METRICS,
        (
            (group_name, mode, NAMES[name], *measures(values, i))
            for (group_name, mode), values in by_class.items()
            for i, name in enumerate(MODELS)
        ),
    )
    write(
        path / '主读首选或前五退步.tsv',
        '版本 写法 模式 按键 原表排名 试验排名 列入任一试验 原表前五 试验前五',
        firsts,
    )
    write(
        path / '常用短回复全拼查缺.tsv',
        '写法 字数 意图 整条消息下界 语体 适用 拼音 按键 结构检查 试验批次'.split()
        + N
        + ['原表前五', '用法提示'],
        sorted(missed, key=lambda r: (-r[3], r[0])),
    )
    write(path / '两字短答按键对照.tsv', HEAD + N + ['原表前五', '短答前五'], tracked)
    agg = lambda key, mode='合计': {
        name: measures(by_class[key, mode], i) for i, name in enumerate(MODELS)
    }
    info.update(
        inventory_all=agg('主读全部'),
        outside=agg('未列入任何试验'),
        short_stats=agg('常用短回复', 'full'),
        common_misses=len(missed),
        two_misses=sum(r[1] == 2 for r in missed),
        two_stats=agg('短答试验词', 'full'),
        two_by_mode={mode: agg('短答试验词', mode) for mode in MODES if mode != 'first'},
        targeted_terms=len(candidates),
    )
    require(
        info['short_stats']['prediction'][0] - info['short_stats']['prediction'][3] == len(missed),
        'inconsistent short-reply misses',
    )
    require(
        info['inventory_all']['prediction'][:4]
        == [sum(values[i] for values in info['coverage'].values()) for i in range(4)],
        'mismatched reference',
    )


def opening_checks(work, folder, info):
    """Diagnostic on a training-derived shortlist, never fold this into the authored test."""
    from replay import next_cases

    tests = list(next_cases())
    write(folder / '回放输入' / '训练开头接词.tsv', [], tests)
    reference = list(read(HERE / 'next.tsv'))
    stats = defaultdict(list)
    detail = []
    previews = {}
    for (q, ranks, examples), source in zip(
        compare_outcomes(work, tests, '.openers'), reference, strict=True
    ):
        a, b, n, d = source.values()
        require(q[2] == a and q[4] == b, 'mismatched next word')
        stats[a].append((int(n), b, ranks))
        require(
            previews.setdefault(a, examples) == examples, 'inconsistent repeated next-word candidates'
        )
        detail.append((a, b, n, d, *ranks, safe_preview(examples[0])))
    write(
        folder / '查缺/训练开头接词逐项.tsv',
        ['分句开头', '下一词', '相邻行数下界', '开头有下文行数下界', *N, '原表前五'],
        detail,
    )
    rows = []
    for a, targets in stats.items():
        best = max(t[0] for t in targets)
        selected = [t for t in targets if t[0] == best]
        expected = [t[1] for t in selected]
        ranks = [min((t[2][i] for t in selected if t[2][i]), default=0) for i in range(len(N))]
        top = previews[a][0]
        longer = [item for item in top if any(item != b and item.startswith(b) for b in expected)]
        shorter = [
            item for item in top if item and any(item != b and b.startswith(item) for b in expected)
        ]
        rows.append(
            (
                a,
                best,
                '、'.join(expected),
                len(expected),
                len(targets),
                *ranks,
                safe_preview(top),
                safe_preview(longer),
                safe_preview(shorter),
            )
        )
    rows.sort(key=lambda r: (-r[1], r[0]))
    header = [
        '分句开头',
        '最高档下界',
        '同档目标',
        '目标数',
        '全部可查下一词数',
        *N,
        '原表前五',
        '原表前五中较长候选',
        '原表前五中较短候选',
    ]
    misses = [r for r in rows if not ok(r[5])]
    write(folder / '查缺/开头接词最高档.tsv', header, rows)
    write(folder / '查缺/开头接词最高档未进前五.tsv', header, misses)
    info['next_highest'] = {
        name: measures([r[5 : 5 + len(N)] for r in rows], i) for i, name in enumerate(MODELS)
    }
    info['next_misses'] = len(misses)
    info['next_ties'] = sum(r[3] > 1 for r in rows)
    info['next_alt_length'] = sum(bool(r[-1] or r[-2]) for r in misses)
    require(
        len(rows) == info['next_heads'] and len(detail) == info['next_pairs'], 'next-word population'
    )
