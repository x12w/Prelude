#!/usr/bin/env python3
"""Build, verify and locally combine opt-in Chinese PreludeWords1 dictionaries."""
import argparse
import csv
import hashlib
import json
import os
from collections import Counter, defaultdict
from pathlib import Path
import re
import shutil
import sys
import tempfile
from urllib.parse import urlparse

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / 'training'))
from build_prediction import SYLLABLES, encode_pack

MAX_WORDS, MAX_BYTES, MAX_VERSION = 5000, 524288, 2147483647
WORD = re.compile('[一-鿿]{2,8}')
SLUG = re.compile('[a-z][a-z0-9]*(?:-[a-z0-9]+)*')
SNAPSHOT = '2026-12-17'
RAW_TABLES = ('catalog', 'terms', 'extras', 'sources', 'evidence', 'glossary', 'bundles')
BASES = ('data/lexicon.tsv', 'prediction/rare.tsv', 'prediction/words.tsv', 'prediction/official.tsv')


def digest(data):
    return hashlib.sha256(data).hexdigest()


def require(ok, why):
    if not ok:
        raise ValueError(why)


def number(raw, limit):
    require(re.fullmatch('[1-9][0-9]{0,9}', raw) and int(raw) <= limit, f'数字超出范围或格式无效 (1..{limit})')
    return int(raw)


def row(word, reading, weight):
    syllables = reading.split(' ')
    require(WORD.fullmatch(word) and len(word) == len(syllables)
            and all(s in SYLLABLES for s in syllables)
            and len(word) + len(reading) + len(weight) + 2 <= 80, '词长、字符或拼音不符合个人词库规范')
    return word, reading, number(weight, 100)


def encode(rows, version):
    require(0 < len(rows) <= MAX_WORDS, f'合并去重后共 {len(rows)} 词，须在 1 至 {MAX_WORDS} 之间，未截断')
    seen = set()
    lines = []
    for w, py, wt in rows:
        require(w not in seen, '同包有重复词')
        seen.add(w)
        row(w, py, str(wt))
        lines.append(f'{w}\t{py}\t{wt}\n')
    return encode_pack(''.join(lines).encode('utf-8'), version)


def parse(data):
    """Byte-for-byte round trip also rejects BOM, CRLF, missing LF, noncanonical fields and bad SHA."""
    require(0 < len(data) <= MAX_BYTES, '个人词库超出大小范围')
    head, sep, body = data.partition(b'\n')
    fields = head.decode('utf-8').split('\t')
    require(sep and len(head) <= 120 and len(fields) == 4 and fields[0] == 'PreludeWords1', '只接受完整的 PreludeWords1 个人包')
    version = number(fields[1], MAX_VERSION)
    require(body.endswith(b'\n') and body.count(b'\n') == number(fields[2], MAX_WORDS)
            and digest(body) == fields[3], '文件条数、换行或摘要错误')
    terms = []
    for i, line in enumerate(body[:-1].decode('utf-8').split('\n'), 2):
        parts = line.split('\t')
        require(len(parts) == 3, f'第 {i} 行列数无效')
        terms.append(row(*parts))
    require(encode(terms, version) == data, '文件内容不规范')
    return version, terms


def read_pack(path):
    with path.open('rb') as f:
        return parse(f.read(MAX_BYTES + 1))


def combine(packs, prior=None, version=None):
    """Keep original rows in order. For new words prefer greater weight, break ties by catalog order."""
    prior_version, kept = prior if prior else (0, [])
    result = {w: (w, r, weight) for w, r, weight in kept}
    protected = set(result)
    for terms in packs:
        for item in terms:
            w, _, wt = item
            if w not in protected and (w not in result or result[w][2] < wt):
                result[w] = item
    changed = len(result) > len(protected)
    if version is None:
        version = prior_version + int(changed)
    require(not prior or version > prior_version or (not changed and version == prior_version),
            '内容变化时，须指定高于已有个人包的版本')
    require(1 <= version <= MAX_VERSION, '版本已到上限或输入的版本无效')
    return encode(list(result.values()), version)


def new_file(path, data):
    """Publish a complete new file without replacing a prior personal pack."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        tmp = Path(out.name)
        try:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        except BaseException:
            tmp.unlink(missing_ok=True)
            raise
    try:
        os.link(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)


def tsv(path, columns, rows):
    with path.open('w', encoding='utf-8', newline='') as stream:
        writer = csv.writer(stream, delimiter='\t', lineterminator='\n', quoting=csv.QUOTE_NONE, quotechar=None)
        writer.writerow(columns)
        writer.writerows(rows)


def table(src, name, columns):
    with (src / (name+'.tsv')).open(encoding='utf-8', newline='') as f:
        reader = csv.reader(f, delimiter='\t', quoting=csv.QUOTE_NONE)
        header = columns.split()
        require(next(reader, []) == header, name + ' 表头错误')
        for i, fields in enumerate(reader, 2):
            require(len(fields) == len(header) and all(x and x == x.strip() and not re.search(r'[\x00-\x1f]', x)
                    for x in fields), f'{name}:{i} 空值、空白或列数不合法')
            yield fields


class Lexicons:
    def __init__(self, src=HERE):
        self.src = src
        self.sources, self.catalog, self.bundles = {}, {}, {}
        self.entries, self.extras, self.evidence = defaultdict(list), defaultdict(list), defaultdict(list)
        self.meta, self.notes = {}, {}
        seen = set()
        for sid, platform, scope, label, url in table(src, 'sources', 'id platform scope label url'):
            u = urlparse(url)
            require(sid == 'ref-'+digest(url.encode())[:12] and sid not in self.sources
                    and u.scheme in ('http', 'https') and u.hostname and not u.username and not u.password,
                    f'无效或重复来源 {sid}')
            self.sources[sid] = (platform, scope, label, url)
        for k, group, title, intro, tags, refs, version in table(src, 'catalog', 'id category title intro tags sources version'):
            require(SLUG.fullmatch(k) and k not in self.catalog and title not in seen, f'无效或重复包 {k}')
            seen.add(title)
            require(set(refs.split()) <= self.sources.keys(), f'{k} 参考资料缺失')
            self.catalog[k] = dict(id=k, category=group, title=title, intro=intro, tags=tags.split(),
                                   sources=refs.split(), version=number(version, MAX_VERSION))
        for key, w, py, wt, scene, tier in table(src, 'terms', 'id word pinyin weight scene tier'):
            require(key in self.catalog and (key, w) not in self.meta and tier in ('A','B','C'),
                    f'{key}/{w} 重复或分类无效')
            try:
                self.entries[key].append(row(w, py, wt))
            except ValueError as e:
                raise ValueError(f'{key}/{w} {e}') from e
            self.meta[key, w] = scene, tier
        require(self.catalog and self.catalog.keys() == self.entries.keys(), '目录与词条归属不一致')
        all_terms = set(self.meta)
        for k, w, scene, reason in table(src, 'extras', 'id term scene reason'):
            require(k in self.catalog and (k, w) not in all_terms and not WORD.fullmatch(w), f'{k}/{w} 扩展写法有误')
            require(reason in ('单字', '混写或符号', '长度', '扩展汉字'), f'{k}/{w} 扩展类型无效')
            self.extras[k].append((w, scene, reason))
            all_terms.add((k, w))
        for k, w, sid, matched, how in table(src, 'evidence', 'id term source matched normalization'):
            require((k, w) in all_terms and sid in self.sources and self.sources[sid][1] == '口语用例'
                    and matched in ('标题', '正文', '公开摘录')
                    and how in ('原样', '字形或大小写', '空格或标点')
                    and not any(s == sid for s, _, _ in self.evidence[k, w]), f'{k}/{w} 用例无效')
            self.evidence[k, w].append((sid, matched, how))
        for k, w in all_terms:
            require(self.catalog[k]['category'] not in ('玩家口语', '同好口语') or (k, w) in self.evidence, f'{k}/{w} 没有公开用例')
        for k, w, note in table(src, 'glossary', 'id word note'):
            require((k, w) in self.evidence and (k, w) not in self.notes, f'{k}/{w} 释义缺少用例或重复')
            self.notes[k, w] = note
        for k, title, parts in table(src, 'bundles', 'id title members'):
            ids = parts.split()
            require(SLUG.fullmatch(k) and k not in self.catalog and k not in self.bundles and
                    len(ids) > 1 and len(ids) == len(set(ids)) and set(ids) <= self.catalog.keys(), f'组合错误 {k}')
            self.bundles[k] = dict(id=k, title=title, members=ids)

    def selected(self, ids):
        parts = set()
        for k in ids:
            require(k in self.bundles or k in self.catalog, f'没有这个包 {k}')
            parts.update(self.bundles[k]['members'] if k in self.bundles else [k])
        require(parts, '至少选择一包')
        return [k for k in self.catalog if k in parts]

    def merge(self, ids, prior=None, version=None):
        parts = self.selected(ids)
        if not prior and version is None:
            version = max(self.catalog[k]['version'] for k in parts)
        return combine([self.entries[k] for k in parts], prior, version)


def baseline(words):
    """Literal word overlap only. The paired decoder test additionally captures dynamic candidates."""
    overlap = defaultdict(list)
    for name in BASES:
        with (ROOT / name).open(encoding='utf-8') as f:
            for line in f:
                fields = line.rstrip('\n').split('\t')
                candidates = fields[1].split(' ') if name.endswith('/rare.tsv') else [fields[0]]
                for w in candidates:
                    if w in words and name not in overlap[w]:
                        overlap[w].append(name)
    return overlap


def write_glossary(lib, bundle, path):
    """List each expression once with all its sources. Keep non-importable spellings at the end."""
    parts = lib.bundles[bundle]['members']
    items = [(k, w, py, wt, lib.meta[k, w][0], '') for k in parts for w, py, wt in lib.entries[k]]
    items.extend((k, w, '', '', scene, reason) for k in parts for w, scene, reason in lib.extras.get(k, []))
    width = max(len(lib.evidence[k, w]) for k, w, *_ in items)
    headers = ['词条','释义','分包','场景','状态','无调拼音','权重','另存原因','包ID','用例数']
    headers.extend(f'公开用例{i+1}' for i in range(width))
    rows = []
    for k, w, py, wt, scene, reason in items:
        require((k, w) in lib.notes and lib.evidence[k, w], f'{k}/{w} 缺少释义或公开用例')
        urls = [lib.sources[sid][3] for sid, _, _ in lib.evidence[k, w]]
        rows.append([w, lib.notes[k, w], lib.catalog[k]['title'], scene, '另存' if reason else '可导入',
                     py, wt, reason, k, len(urls), *urls, *[''] * (width-len(urls))])
    tsv(path, headers, rows)


def write_catalog(lib, out):
    """Build a fresh directory. No user input files or arbitrary directories are replaced."""
    out.mkdir(parents=True, exist_ok=True)
    require(not any(out.iterdir()), f'构建目录须为空 {out}')
    for folder in ('packs', 'bundles', 'data'):
        (out/folder).mkdir()
    for name in RAW_TABLES:
        shutil.copyfile(lib.src/(name+'.tsv'), out/'data'/(name+'.tsv'))
    words = {w for _, w in lib.meta}
    covered = baseline(words)
    # Preserve alternate readings on the cross-pack sheet. The Android file format only takes one.
    unique_readings, owners = defaultdict(dict), defaultdict(list)
    for k, entries in lib.entries.items():
        for w, py, wt in entries:
            unique_readings[w][py] = max(unique_readings[w].get(py, 0), wt)
            owners[w].append(k)

    def distinct_rows():
        for w, readings in sorted(unique_readings.items(), key=lambda t: (min(t[1]), t[0])):
            packs = owners[w]
            groups = dict.fromkeys(lib.catalog[k]['category'] for k in packs)
            order = sorted(readings)
            yield (w, ' / '.join(order), ' / '.join(str(readings[py]) for py in order),
                   len(packs), '、'.join(groups), ' '.join(packs), ','.join(covered.get(w, [])) or '未见')

    tsv(out/'去重总表.tsv', ('词条','无调拼音','各读音最高权重','收录包数','分类','包ID','四表同形收录'), distinct_rows())
    readiness, extras, attributes = [], [], {}
    groups = defaultdict(list)
    for k, rows in lib.entries.items():
        group, title = lib.catalog[k]['category'], lib.catalog[k]['title']
        groups[group].append(k)
        for w, scene, reason in lib.extras[k]:
            extras.append((group, title, k, w, scene, reason))
            attributes[k,w] = (scene, '', '', '另存')
        for w, py, weight in rows:
            attributes[k,w] = (lib.meta[k,w][0], py, weight, '可导入')
            readiness.append([group, title, k, w, py, weight, *lib.meta[k,w], lib.notes.get((k,w), ''),
                              ','.join(covered.get(w, [])) or '未见', len(unique_readings[w])])
    tsv(out/'词条索引.tsv', ('分类','包名','包ID','词条','无调拼音','权重','场景','层级','释义','四表同形收录','跨包读音数'), readiness)
    tsv(out/'扩展写法.tsv', ('分类','包名','包ID','原写法','场景','另存原因'), extras)
    summary = []
    for group, ids in groups.items():
        distinct = {w for k in ids for w, _, _ in lib.entries[k]}
        summary.append((group, len(ids), sum(len(lib.entries[k]) for k in ids), len(distinct),
                        len(distinct - covered.keys()), sum(len(lib.extras[k]) for k in ids),
                        '、'.join(lib.catalog[k]['title'] for k in ids)))
    tsv(out/'分类摘要.tsv', ('分类','独立包数','词次','分类内去重','去重后四表未见','另存写法','包含的词包'), summary)
    examples = []
    for (key, word), refs in lib.evidence.items():
        title = lib.catalog[key]['title']
        scene, py, wt, use = attributes[key,word]
        for sid, matched, how in refs:
            platform, scope, label, url = lib.sources[sid]
            examples.append((key, title, word, scene, py, wt, use, lib.notes.get((key,word), ''), platform, matched, how, url, sid))
    tsv(out/'口语用例.tsv', ('包ID','名称','词条','场景','无调拼音','权重','状态','释义','来源','命中位置','匹配方式','公开链接','来源ID'), examples)
    if 'naruto-speech' in lib.bundles:
        write_glossary(lib, 'naruto-speech', out/'火影手游口语.tsv')
    manifest = dict(format='PreludeWords1', schema=1, language='zh-Hans', snapshot=SNAPSHOT, defaultEnabled=False,
                    maxWords=MAX_WORDS, maxBytes=MAX_BYTES, baseTables=list(BASES),
                    baseSha256={name:digest((ROOT/name).read_bytes()) for name in BASES}, packs=[], bundles=[])
    for section, items in (('packs', lib.catalog), ('bundles', lib.bundles)):
        for k, details in items.items():
            package = lib.merge([k])
            version, rows = parse(package)
            rel = f'{section}/{k}.tsv'
            (out/rel).write_bytes(package)
            record = dict(details, version=version, words=len(rows), file=rel, bytes=len(package),
                          sha256=digest(package), bodySha256=digest(package.split(b'\n', 1)[1]),
                          absentFromTables=sum(w not in covered for w,_,_ in rows))
            if section == 'packs':
                scenes = Counter(lib.meta[k,w][0] for w,_,_ in rows)
                samples = sorted(rows, key=lambda r: (lib.meta[k,r[0]][1], r[0] in covered, -r[2]))
                record.update(extras=len(lib.extras.get(k, [])), scenes=scenes,
                              examples=[w for w,_,_ in samples[:6]],
                              evidencedWords=sum((k,w) in lib.evidence for w,_,_ in rows))
            manifest[section].append(record)
    manifest['counts'] = dict(categories=len(groups), packs=len(lib.catalog), bundles=len(lib.bundles), words=len(lib.meta),
                              unique=len(words), absentFromTables=len(words - covered.keys()),
                              extras=sum(map(len, lib.extras.values())), examples=len(examples),
                              evidencedWords=sum(kw in lib.meta for kw in lib.evidence),
                              evidencedExtras=sum(kw not in lib.meta for kw in lib.evidence),
                              distinctExamples=len({r[-1] for r in examples}),
                              notes=len(lib.notes), references=len(lib.sources))
    fields = ('category', 'title', 'id', 'words', 'absentFromTables', 'extras', 'evidencedWords', 'intro', 'file')
    tsv(out/'选包目录.tsv', ('分类','包名','包ID','词数','四表未见','另存写法','有逐词用例','简介','文件'),
        ([r[f] for f in fields] for r in manifest['packs']))
    tsv(out/'组合目录.tsv', ('组合名','组合ID','独立包数','合并后词数','四表未见','文件','包含的词包','包含的包ID'),
        ((r['title'], r['id'], len(r['members']), r['words'], r['absentFromTables'], r['file'],
          '、'.join(lib.catalog[k]['title'] for k in r['members']), ' '.join(r['members']))
         for r in manifest['bundles']))
    manifest['tableSha256'] = {p.relative_to(out).as_posix(): digest(p.read_bytes())
                               for p in sorted([*out.glob('*.tsv'), *(out/'data').glob('*.tsv')])}
    (out/'catalog.json').write_text(json.dumps(manifest, indent=2, ensure_ascii=False)+'\n', encoding='utf-8')
    return manifest


def verify(folder):
    index = json.loads((folder/'catalog.json').read_text(encoding='utf-8'))
    lib = Lexicons(folder/'data')
    require(index['format'] == 'PreludeWords1' and index['language'] == 'zh-Hans'
            and index['defaultEnabled'] is False, '目录格式或语言不符')
    tables = {p.relative_to(folder).as_posix(): digest(p.read_bytes())
              for p in [*folder.glob('*.tsv'), *(folder/'data').glob('*.tsv')]}
    require(tables == index['tableSha256'], '索引或数据表缺失或有修改')
    require(index['baseTables'] == list(BASES) and set(index['baseSha256']) == set(BASES)
            and all(re.fullmatch('[0-9a-f]{64}', value) for value in index['baseSha256'].values()),
            '对照词表的记录不完整')
    # An older export can be checked even when today's installed base tables have changed.
    with (folder/'去重总表.tsv').open(encoding='utf-8', newline='') as f:
        words = list(csv.DictReader(f, delimiter='\t', quoting=csv.QUOTE_NONE))
    present = {w for _, w in lib.meta}
    require(len(present) == len(words) and present == {r['词条'] for r in words}, '去重总表词条异常')
    missing = {r['词条'] for r in words if r['四表同形收录'] == '未见'}
    counts = index['counts']
    actual = dict(packs=len(lib.catalog), bundles=len(lib.bundles), words=len(lib.meta),
                  absentFromTables=len(missing),
                  categories=len({item['category'] for item in lib.catalog.values()}),
                  unique=len(present), references=len(lib.sources),
                  extras=sum(map(len, lib.extras.values())), notes=len(lib.notes),
                  examples=sum(map(len, lib.evidence.values())),
                  evidencedWords=sum(kw in lib.meta for kw in lib.evidence),
                  evidencedExtras=sum(kw not in lib.meta for kw in lib.evidence),
                  distinctExamples=len({sid for refs in lib.evidence.values() for sid, _, _ in refs}))
    require(all(counts[k] == n for k, n in actual.items()), '目录总数不匹配')
    for section, collection in [('packs',lib.catalog), ('bundles',lib.bundles)]:
        rows = index[section]
        require([r['id'] for r in rows] == list(collection), f'{section} 目录不匹配')
        expected_files = {f'{section}/{k}.tsv' for k in collection}
        require({f.relative_to(folder).as_posix() for f in (folder/section).glob('*.tsv')} == expected_files,
                f'{section} 文件集合不匹配')
        for rec in rows:
            k = rec['id']
            require(all(rec[field] == val for field, val in collection[k].items()), f'{k} 元数据不一致')
            require(rec['file'] == f'{section}/{k}.tsv', f'{k} 路径不一致')
            data = (folder/rec['file']).read_bytes()
            version, terms = parse(data)
            require(rec['absentFromTables'] == sum(w in missing for w, _, _ in terms),
                    f'{k} 对照表数目不符')
            require(data == lib.merge([k]) and len(data) == rec['bytes'] and version == rec['version']
                    and digest(data) == rec['sha256'] and len(terms) == rec['words']
                    and digest(data.split(b'\n',1)[1]) == rec['bodySha256'], f'{k} 数据或校验值不匹配')
    return index


def main():
    ap = argparse.ArgumentParser(description='生成、组合、检查中文领域个人词库。所有操作都在本机完成。')
    sub = ap.add_subparsers(dest='action', required=True)
    for name in ('build', 'verify'):
        sub.add_parser(name).add_argument('path', type=Path)
    sub.add_parser('list')
    merge = sub.add_parser('merge')
    merge.add_argument('ids', nargs='+')
    merge.add_argument('--existing', type=Path, help='保留这份个人词库里的所有词和原有读音、权重')
    merge.add_argument('--version', type=int, help='可选的目标版本号')
    merge.add_argument('--out', type=Path, required=True, help='输出到新文件')
    args = ap.parse_args()
    if args.action == 'verify':
        if args.path.is_file():
            v, terms = read_pack(args.path)
            print(f'PreludeWords1 v{v}  {len(terms)} 词')
        else:
            print(verify(args.path)['counts'])
        return
    lib = Lexicons()
    if args.action == 'build':
        print(write_catalog(lib, args.path)['counts'])
        verify(args.path)
    elif args.action == 'list':
        for key, rec in {**lib.catalog, **lib.bundles}.items():
            print(key, rec['title'], len(parse(lib.merge([key]))[1]), sep='\t')
    else:
        prior = read_pack(args.existing) if args.existing else None
        data = lib.merge(args.ids, prior, args.version)
        choices = defaultdict(set)
        for k in lib.selected(args.ids):
            for w, py, _ in lib.entries[k]:
                choices[w].add(py)
        if prior:
            for w, py, _ in prior[1]:
                if w in choices:
                    choices[w].add(py)
        for w, py, _ in parse(data)[1]:
            if len(choices[w]) > 1:
                print(f'{w} 有多个读音，文件只保留 {py}', file=sys.stderr)
        new_file(args.out, data)
        print(data.split(b'\n', 1)[0].decode())


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, csv.Error, KeyError) as error:
        sys.exit('操作未完成，' + str(error))
