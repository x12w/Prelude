"""题库与作答记录的共同约束。旧版记录可单独重读，不能与新版拼表。"""
import collections
import contextlib
import fcntl
import hashlib
import json
import os
import tempfile
from pathlib import Path

SCORING = 2
FIELDS = ['id', 'domain', 'scheme', 'rank', 'done', 'picks', 'flips', 'first', 'trace']
PROJECT = {'desktop', 'phone', 'android', 'android_private'}


@contextlib.contextmanager
def locked(folder, *, shared=False, blocking=True):
    """同目录的写入互斥，读取一组文件时不要看到新旧两版。"""
    fd = os.open(folder, os.O_RDONLY | os.O_DIRECTORY)
    try:
        mode = fcntl.LOCK_SH if shared else fcntl.LOCK_EX
        fcntl.flock(fd, mode if blocking else mode | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def read_bank(path, limit=0):
    if limit < 0:
        raise ValueError('每组题数不能为负')
    raw = path.read_bytes()
    seen, ids, cases = collections.Counter(), set(), []
    for pos, line in enumerate(raw.decode('utf-8').splitlines(), 1):
        row = line.split('\t')
        if len(row) != 7:
            raise ValueError(f'{path} 第 {pos} 行应有 7 列')
        i, domain, scheme, context, keys, parts, target = row
        if not i or i in ids:
            raise ValueError(f'{path} 第 {pos} 行编号为空或重复 {i!r}')
        ids.add(i)
        parts = parts.split()
        if not target or (scheme != 'next' and (len(parts) != len(target) or ''.join(parts) != keys)):
            raise ValueError(f'{i} 目标与按键切分不符')
        seen[domain, scheme] += 1
        if not limit or seen[domain, scheme] <= limit:
            cases.append(dict(id=i, domain=domain, scheme=scheme, context=context,
                              keys=keys, parts=parts, target=target))
    if not cases:
        raise ValueError(f'{path} 没有题目')
    return cases, hashlib.sha256(raw).hexdigest()


def settings(meta):
    return (meta['cases_sha256'], meta['context'], meta.get('limit', 0), meta.get('scoring', 1))


def check_settings(meta, others):
    for name, other in others.items():
        if settings(meta) != settings(other):
            raise ValueError(f'{name} 的题库、上文、抽样上限或计分版本不同，请使用独立的 --out 目录')


def check_snapshots(runs):
    versions = {runs[n]['version'] for n in PROJECT.intersection(runs)}
    if len(versions) > 1:
        raise ValueError('本项目的引擎来自不同快照，请在同一快照上重跑，或使用独立的 --out 目录')


def check_device_fields(results):
    modes = {r.get('regular_field', False) for r in results if r.get('source') == 'device'}
    if len(modes) > 1:
        raise ValueError('普通编辑框与请求不学习的编辑框必须使用不同的结果目录')


def check_folder(folder, meta):
    current = {}
    for path in folder.glob('*.json'):
        if not path.with_suffix('.tsv').is_file():
            raise ValueError(f'{path} 缺少对应的作答记录')
        current[path.stem] = json.loads(path.read_text(encoding='utf-8'))
    for path in folder.glob('*.tsv'):
        if not path.name.startswith('diff-') and path.stem not in current:
            raise ValueError(f'{path} 缺少对应的元数据')
    check_settings(meta, current)
    check_device_fields([meta, *current.values()])
    return current


def validate(name, meta, cases, rows):
    if name == 'android_private' and (meta['context'] or 'private_field' not in meta['features']):
        raise ValueError('安卓隐私模式需要支持该模式的适配器和无上文记录')
    external = meta.get('source') in ('manual', 'device') or meta.get('version') == '手动录入'
    expected = {}
    for c in cases:
        board = 't9' if c['scheme'].startswith('t9') else 'pinyin'
        if board in meta['schemes'] and (c['scheme'] != 'next' or 'next' in meta['features']):
            expected[c['id']] = c
    for i, r in rows.items():
        if i not in expected or any(expected[i][k] != r[k] for k in ('scheme', 'domain')):
            raise ValueError(f'{name} 的编号、领域或输入方式与题库不符 {i}')
        if (r['done'] in ('', None)) != (external or r['scheme'] == 'next'):
            raise ValueError(f'{name} 的完成状态不完整 {i}')
        if meta.get('source') == 'device' and (meta.get('metric_depth') != 1 or not r['first'] or
                                                r['rank'] != int(r['first'] == expected[i]['target'])):
            raise ValueError(f'{name} 的首选与记录不符 {i}')
        if meta.get('source') == 'manual' and not 0 <= r['rank'] <= 9:
            raise ValueError(f'{name} 的人工名次不在首页范围内 {i}')
    if meta.get('source') == 'device' and not (
            len(rows) + sum(meta['pending'].values()) == meta['attempted'] <= len(expected)):
        raise ValueError(f'{name} 的待复核数和实际题数不符')
    # 人工录入允许留空，设备录入允许标为待复核。报告必须标出实际分母。
    if not external and len(rows) != len(expected):
        missing = sorted(expected.keys() - rows.keys())
        raise ValueError(f'{name} 漏答 {len(missing)} 题，首个编号 {missing[0]}')


def save(folder, name, meta, lines):
    """写好一对新文件再替换。校验值可识别中断或并发留下的不配套文件。"""
    body = ''.join(line + '\n' for line in lines).encode()
    meta = dict(meta, scoring=SCORING, results_sha256=hashlib.sha256(body).hexdigest())
    with tempfile.TemporaryDirectory(dir=folder) as tmp:
        path = Path(tmp) / name
        path.with_suffix('.tsv').write_bytes(body)
        path.with_suffix('.json').write_text(json.dumps(meta, ensure_ascii=False) + '\n', encoding='utf-8')
        with locked(folder):
            # 运行期间可能有另一进程写入同目录，落盘前在独占锁内再核对版本。
            current = check_folder(folder, meta)
            check_snapshots(current | {name: meta})
            for suffix in ('.tsv', '.json'):
                os.replace(path.with_suffix(suffix), folder / (name + suffix))
