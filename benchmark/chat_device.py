#!/usr/bin/env python3
"""生成 Android 测速按键或合并同一构建的多轮 adb 测速。只使用公开测试集。"""
import argparse
import json
from pathlib import Path
import re
import zlib

import chat_compare
import run


def select(cases, scheme, count):
    rows = chat_compare.timing_cases(cases, scheme, count)
    keys = [r['keys'] for r in rows]
    alphabet = '[2-9]' if scheme == 't9_initial' else '[a-z]'
    if count > 200 or any(not re.fullmatch(alphabet + '{10,14}', key) for key in keys):
        raise ValueError('测速仅接受 1～200 条全键或九键长简拼')
    return keys


def decode(log, keys):
    summary = {}
    rows = []
    for line in log.splitlines():
        if line.startswith('INSTRUMENTATION_STATUS: microseconds='):
            rows.append(line.split('=', 1)[1].split(','))
        if line.startswith('INSTRUMENTATION_RESULT: '):
            name, _, result = line.split(': ', 1)[1].partition('=')
            summary[name] = result
    if not log.rstrip().endswith('INSTRUMENTATION_CODE: -1') or len(rows) != len(keys):
        raise ValueError('设备测试未完成')
    crc = zlib.crc32(','.join(keys).encode('ascii'))
    total = sum(map(len, keys))
    expected = {'sample-crc': crc, 'all-count': total, 'long-count': total - 6 * len(rows)}
    if any(summary.get(k) != str(v) for k, v in expected.items()):
        raise ValueError('设备样本与本次测速不一致')
    ticks = []
    for row, key in zip(rows, keys, strict=True):
        if len(row) != len(key) - 6:
            raise ValueError('设备按键计时缺失')
        for pair in row:
            first, ranked = map(int, pair.split('/'))
            if not 0 <= first <= ranked:
                raise ValueError('非法的候选计时')
            ticks.append((first, ranked))
    return ticks, int(summary['total-cpu-ms'])


def combine(logs, keys):
    cpu_ms = 0
    ticks = []
    for log in logs:
        values, cpu = decode(log, keys)
        ticks.extend(values)
        cpu_ms += cpu
    if not ticks:
        raise ValueError('没有测速记录')
    total = sum(map(len, keys)) * len(logs)
    data = dict(all_keys=total, from_seventh=len(ticks), mean_cpu_us=round(cpu_ms * 1000 / total))
    for i, name in enumerate(('first', 'ranked')):
        ordered = sorted(t[i] for t in ticks)
        data[name] = dict(p50_us=ordered[len(ordered) // 2], p95_us=ordered[len(ordered) * 95 // 100])
    return data


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--cases', type=Path, required=True)
    cli.add_argument('--scheme', choices=('initial', 't9_initial'), default='t9_initial')
    cli.add_argument('--count', type=int, default=90)
    cli.add_argument('logs', nargs='*', type=Path, help='同一构建的 adb instrument -w -r 输出')
    args = cli.parse_args()
    keys = select(run.load(args.cases, 0), args.scheme, args.count)
    if args.logs:
        print(json.dumps(combine([f.read_text() for f in args.logs], keys), sort_keys=True))
    else:
        print(','.join(keys))


if __name__ == '__main__':
    main()
