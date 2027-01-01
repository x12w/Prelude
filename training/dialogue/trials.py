"""Produce a try-it list only for the editor-reviewed phrases, never corpus rows."""
import argparse
import csv
from pathlib import Path

if __package__:
    from .report import outcome, rows
else:
    from report import outcome, rows

GROUPS = {'recent': '近期', 'daily': '日常', 'trend': '网络用语'}
PROFILES = ('android', 'desktop', 'mobile')
KEYS = {'full': '全拼', 'initial': '简拼', 't9': '九键全拼', 't9_initial': '九键简拼',
        'alternating': '交替混拼', 't9_alternating': '九键交替混拼'}
T9 = str.maketrans(
    'abcdefghijklmnopqrstuvwxyz', (Path(__file__).resolve().parents[2] / 'prediction/t9.txt').read_text('ascii').strip()
)


def table(expected, cases, ranks):
    """Verify every coverage row against the trusted local inventory before output."""
    terms = {group: {} for group in GROUPS}
    for i, (ref, case, *results) in enumerate(zip(expected, cases, *ranks, strict=True), 1):
        group, task, left, code, text = ref
        if (tuple(case) != ref or len(results) != len(PROFILES)
                or any(tuple(row[:2]) != ref[:2] for row in results)):
            raise ValueError(f'unexpected coverage row {i}')
        for row in results:
            outcome(row)
        if task in ('next', 'after_prefix'):
            continue
        item = terms[group].setdefault(text, {})
        if left or task not in KEYS or task in item:
            raise ValueError(f'invalid inventory spelling at row {i}')
        if task.startswith('t9'):
            code = code.translate(T9)
            code = ' '.join(code[j:j+4] for j in range(0, len(code), 4))
        # Android has both layouts. Desktop is the QWERTY comparison,
        # mobile the light nine-key comparison. Positions start at one.
        android, desktop, mobile = results
        pair = (android, mobile if task.startswith('t9') else desktop)
        item[task] = [code] + [r[6] if int(r[6]) else '未列出' for r in pair]

    header = ['类别', '词句']
    for task, name in KEYS.items():
        other = '轻量' if task.startswith('t9') else '桌面'
        header.extend([name, '安卓'+name+'名次', other+name+'名次'])
    yield header
    for group, items in terms.items():
        for text, item in items.items():
            if set(item) != ({'full', 't9'} if len(text) == 2 else set(KEYS)):
                raise ValueError('incomplete reviewed entry')
            result = [GROUPS[group], text]
            for task in KEYS:
                result.extend(item.get(task, ['—']*3))
            yield result


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('coverage', type=Path)
    cli.add_argument('cache', type=Path)
    cli.add_argument('output', type=Path)
    args = cli.parse_args()
    from benchmarks import coverage
    streams = [rows(args.cache / f'{p}-after-coverage.tsv') for p in PROFILES]
    verified = list(table(coverage(), rows(args.coverage), streams))
    with args.output.open('x', encoding='utf-8-sig', newline='') as out:
        csv.writer(out, delimiter='\t', lineterminator='\n', quoting=csv.QUOTE_NONE).writerows(verified)
