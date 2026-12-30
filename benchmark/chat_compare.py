#!/usr/bin/env python3
"""逐条对照两个闻弦构建。只输出汇总，默认看前两页并实际点选命中的整句。"""
import argparse
import collections
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
import hashlib
import json
import os
from pathlib import Path
import random

import latency
import run


def replay(client, case, typed=False):
    keys = case['keys']
    nine = int(case['scheme'].startswith('t9'))
    if typed:
        # Both adapters leave the last frame and its selectable list in
        # place after a timed run. Preserve the case's editor context.
        ticks = client.ask('time', nine, case['context'], keys).split('\t')
        if len(ticks) != len(keys) or any(not x.isdecimal() for x in ticks):
            raise ValueError(f"逐键回放不完整 {case['id']}")
    elif client.ask('start', nine, case['context'], keys) != 'ok':
        raise ValueError(f"未接受按键 {case['id']}")
    options = client.list()
    for index, (text, consumed) in enumerate(options):
        if text == case['target'] and consumed == len(keys):
            # Rust reports the verified consumption in list, then success
            # in pick. Android also returns the number of keys remaining.
            if client.ask('pick', index) not in ('0', 'ok'):
                raise ValueError(f"整句没有用完按键 {case['id']}")
            return options, index + 1
    return options, 0


def compare(commands, cases, typed=False):
    result = collections.defaultdict(collections.Counter)
    cutoffs = (1, 5, 9, run.DEPTH) if run.DEPTH > 9 else (1, 5, run.DEPTH)
    with ExitStack() as stack:
        engines = [stack.enter_context(closing(run.Adapter(cmd))) for cmd in commands]
        for case in cases:
            (a, old), (b, new) = (replay(e, case, typed) for e in engines)
            scheme = case['scheme']
            groups = [(scheme, 1)]
            if scheme in ('initial', 't9_initial'):
                groups.append((scheme + ('_short' if len(case['keys']) <= 6 else '_long'), 1))
            if 'weight' in case:
                groups.append((f"{scheme}_{case['domain']}_weighted", case['weight']))
                groups.append((scheme + '_weighted', case['weight']))
            for group, weight in groups:
                row = result[group]
                row['count'] += weight
                row['changed'] += weight * (a != b)
                row['changed_5'] += weight * (a[:5] != b[:5])
                row['changed_1'] += weight * (a[:1] != b[:1])
                for n in cutoffs:
                    before, after = 0 < old <= n, 0 < new <= n
                    row[f'old_{n}'] += weight * before
                    row[f'new_{n}'] += weight * after
                    row[f'gained_{n}'] += weight * (after and not before)
                    row[f'lost_{n}'] += weight * (before and not after)
    return result


def process_cpu(client):
    """CPU seconds across all engine threads when Linux exposes process stats."""
    proc = getattr(client, 'p', None)
    if not proc or not hasattr(os, 'sysconf'):
        return None
    try:
        # After the command name, which may contain spaces, the first
        # column is process state. utime and stime are fields 14 and 15.
        fields = Path(f'/proc/{proc.pid}/stat').read_bytes().rsplit(b')', 1)[1].split()
        return (int(fields[11]) + int(fields[12])) / os.sysconf('SC_CLK_TCK')
    except (OSError, ValueError, IndexError):
        return None


def timing_cases(cases, scheme, count):
    rows = [c for c in cases if c['scheme'] == scheme and not c['context'] and 10 <= len(c['keys']) <= 14]
    if not 1 <= count <= len(rows):
        raise ValueError(f'长简拼样本仅有 {len(rows)} 条')
    random.Random(651).shuffle(rows)
    return rows[:count]


def timing(commands, cases, scheme, count, rounds):
    rows = timing_cases(cases, scheme, count)
    samples = collections.defaultdict(list)
    with ExitStack() as stack:
        engines = []
        for cmd in commands:
            client = stack.enter_context(closing(run.Adapter(cmd)))
            for case in rows[:36]:
                latency.measure(client, case)
            engines.append(client)
        warm = [process_cpu(client) for client in engines]
        for turn in range(rounds):
            for i, row in enumerate(rows):
                for v in range(2):
                    j = (turn + i + v) % 2
                    side = 'old' if j == 0 else 'new'
                    times = latency.measure(engines[j], row)
                    samples[side + '_all'].extend(times)
                    samples[side + '_long'].extend(times[6:])
                    samples[side + '_last'].append(times[-1])
        end = [process_cpu(client) for client in engines]
    result = {}
    for key, values in samples.items():
        values.sort()
        result[key] = dict(count=len(values), p50_us=values[len(values) // 2],
                           p95_us=values[int(.95 * len(values))])
    for side, start, finish in zip(('old', 'new'), warm, end, strict=True):
        if start is not None and finish is not None and finish > start:
            row = result[side + '_all']
            row['mean_cpu_us'] = round((finish - start) * 1_000_000 / row['count'])
    return result


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('before', type=Path, help='含有 ours 的旧构建目录')
    cli.add_argument('after', type=Path, help='含有 ours 的新构建目录')
    cli.add_argument('--cases', type=Path, required=True)
    cli.add_argument('--engine', choices=('android', 'desktop', 'phone'), required=True)
    cli.add_argument('--jobs', type=int, default=1)
    cli.add_argument('--depth', type=int, default=18)
    cli.add_argument('--weights', type=Path, help='额外按频次计分，文件每行用制表符分隔题号和正整数')
    mode = cli.add_mutually_exclusive_group()
    mode.add_argument('--time', choices=('initial', 't9_initial'), help='改用无上文长简拼逐键测速')
    mode.add_argument('--typed', action='store_true', help='Android 也逐键输入，再核对最终候选')
    cli.add_argument('--count', type=int, default=90)
    cli.add_argument('--rounds', type=int, default=2)
    args = cli.parse_args()
    if min(args.jobs, args.rounds, args.count) < 1 or not 5 < args.depth <= 200:
        cli.error('并发数、轮数、样本数均需为正数，候选数范围为 6 到 200')
    run.DEPTH = args.depth
    cases = run.load(args.cases, 0)
    weights_sha = None
    if args.weights:
        if args.time:
            cli.error('逐键测速不使用频次')
        weights = args.weights.read_bytes()
        weights_sha = hashlib.sha256(weights).hexdigest()
        remaining = {c['id']: c for c in cases}
        for line in weights.decode('utf-8').splitlines():
            key, _, count = line.partition('\t')
            if key not in remaining or not count.isdecimal() or int(count) <= 0:
                cli.error('权重题号重复、不匹配或频次无效')
            remaining.pop(key)['weight'] = int(count)
        if remaining:
            cli.error('权重文件没有覆盖全部样本')
    data = [c for c in cases if c['scheme'] != 'next'
            and (args.engine != 'desktop' or not c['scheme'].startswith('t9'))]
    if not data:
        cli.error('没有适用的样本')
    commands = [run.engines(path.resolve())[args.engine][2] for path in (args.before, args.after)]
    if args.time:
        results = timing(commands, data, args.time, args.count, args.rounds)
    else:
        results = collections.defaultdict(collections.Counter)
        jobs = min(len(data), args.jobs)
        with ThreadPoolExecutor(max_workers=jobs) as pool:
            tasks = [pool.submit(compare, commands, data[i::jobs], args.typed) for i in range(jobs)]
            for task in tasks:
                for key, values in task.result().items():
                    results[key].update(values)
    print(json.dumps(dict(engine=args.engine, sha256=hashlib.sha256(args.cases.read_bytes()).hexdigest(),
                          timing=args.time, typed=args.typed, depth=args.depth, results=results,
                          weights_sha256=weights_sha),
                     ensure_ascii=False, sort_keys=True))


if __name__ == '__main__':
    main()
