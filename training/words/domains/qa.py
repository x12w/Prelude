#!/usr/bin/env python3
"""Paired offline evaluation with the existing Android JVM harness and local model."""
import argparse
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
import csv
import gzip
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
from domain import HERE, ROOT, digest, require, tsv, verify

JVM = ROOT/'android/jvmtest'
JAR = JVM/'onnxruntime-1.20.0.jar'
EVAL = 'com.shurufa.ime.DomainEval'
MODES = {'full':'全拼','t9':'九键全码','initial':'简拼','mixed':'首音节全拼加简拼'}
COLS = 'file sha256 mode target code before after old_first new_first'.split()

# PredictionEval loads optional tables as well as the main model. A change in
# any one of them can reorder candidates even if no Java source has changed.
PREDICTION_INPUTS = (
    'frequency-zh.bin', 'common.tsv', 'context.tsv', 'words.tsv', 'incomplete.tsv',
    'chat-links.tsv', 'chat.tsv', 'sentence.bin', 'spoken.bin', 'dialogue-zh.bin',
    'exact-zh.bin', 'fields-zh.bin', 'semantic-zh.bin', 'topics-zh.bin', 'chat-spellings.bin', 'daily-zh.bin',
    'aligned-zh.bin', 'dialogue-split.onnx', 'dialogue-next.bin', 'nine-initials.bin',
    'nine-order.bin', 'nine-short.bin', 'nine-phrases.bin', 'daily-zh-links.bin',
    'classics.bin', 'official.tsv', 'spellings.tsv', 'candidates.onnx',
)


def setup(classes, common, rivals):
    sources = [JVM/'PredictionEval.java', HERE/'DomainEval.java']
    subprocess.run(['javac','--release','8','-nowarn','-encoding','UTF-8','-cp',JAR,
                    '-sourcepath',ROOT/'android/src','-d',classes,*sources], check=True, cwd=ROOT)
    fingerprint = {'java':subprocess.check_output(['java','-version'],stderr=subprocess.STDOUT).decode().strip(),
                   'common':common, 'rivals':rivals, 'files':{}, 'classes':{}}
    inputs = [ROOT/'data'/s for s in ('lexicon.tsv','bigram.tsv','lm/vocab.txt')]
    inputs.extend(ROOT/'prediction'/s for s in PREDICTION_INPUTS)
    if not (ROOT/'prediction/candidates.onnx').is_file():
        inputs.append(ROOT/'data/lm/model.onnx')
    for p in [*sources, *inputs, JAR]:
        fingerprint['files'][str(p.relative_to(ROOT))] = digest(p.read_bytes()) if p.is_file() else None
    for p in sorted(classes.rglob('*.class')):
        fingerprint['classes'][str(p.relative_to(classes))] = digest(p.read_bytes())
    return fingerprint


def read_rows(path):
    with path.open(encoding='utf-8') as f:
        reader = csv.reader(f, delimiter='\t', quoting=csv.QUOTE_NONE)
        require(next(reader,[]) == COLS, f'测试表头错误 {path.name}')
        yield from reader


def emit_cache(source, jobs, cache):
    grouped = defaultdict(list)
    for r in read_rows(source):
        grouped[r[0]].append(r)
    for rec in jobs:
        name = rec['id']+'.tsv'
        rows = grouped.pop(name)
        require(rows and all(r[1] == rec['sha256'] for r in rows), name+' 测试数据已变更')
        tmp = source.parent/(name+'.tmp')
        tsv(tmp, COLS, rows)
        tmp.replace(cache/rec['cache'])
    require(not grouped, '测试结果含未知文件')


def batch(records, folder, cache, common, rivals, workers):
    with tempfile.TemporaryDirectory(prefix='jvm-', dir=cache) as temp:
        work = Path(temp)
        classes = work/'classes'
        classes.mkdir()
        fingerprint = setup(classes, common, rivals)
        key = digest(json.dumps(fingerprint, sort_keys=True).encode())
        cache = cache/key
        cache.mkdir(exist_ok=True)
        missing = []
        for rec in records:
            rec['cache'] = rec['id']+'-'+rec['sha256']+'.tsv'
            if not (cache/rec['cache']).is_file():
                missing.append(rec)
        print(f'{len(records)} 份文件中 {len(missing)} 份需要跑引擎', flush=True)
        # Keep a JVM warm for a group of packs and distribute large combinations.
        batches = [[] for _ in range(workers)]
        loads = [0]*workers
        for rec in sorted(missing, key=lambda r: -r['words']):
            i = loads.index(min(loads))
            batches[i].append(rec)
            loads[i] += rec['words']*2+common

        def run(i):
            if not batches[i]:
                return
            # Commit a batch only when every Java probe in it completed.
            for j in range(0, len(batches[i]), 24):
                parts = batches[i][j:j+24]
                out = work/f'worker-{i}-{j}.tsv'
                subprocess.run(['java','-XX:ActiveProcessorCount=2','-Xmx1350m','-Dfile.encoding=UTF-8',
                                f'-Dcommon={common}', f'-Drivals={rivals}', '-cp',str(classes)+os.pathsep+str(JAR),
                                EVAL, ROOT, out, *(folder/r['file'] for r in parts)], check=True, cwd=ROOT)
                emit_cache(out, parts, cache)
        with ThreadPoolExecutor(max_workers=workers) as pool:
            list(pool.map(run, range(workers)))
    return cache, fingerprint


def result(path, rec):
    for row in read_rows(path):
        name, sha, kind, w, code, old, new, before, after = row
        require(name == rec['id']+'.tsv' and sha == rec['sha256'] and old in set('012345') and new in set('012345'),
                f'评测缓存不匹配 {name}')
        family, _, mode = kind.rpartition('_')
        require(family in ('','common','rival','split') and mode in MODES, '未知模式')
        yield family or 'target', mode, w, code, int(old), int(new), before, after


def summary(folder, records, cache, fingerprint):
    common = fingerprint['common']
    stats = defaultdict(Counter)
    changes, misses, by_pack, splits = [], [], [], []
    controls = ('target','common','rival')
    with (folder/'逐词结果.tsv.gz').open('wb') as raw:
        with gzip.GzipFile(filename='', fileobj=raw, mode='wb', mtime=0) as zipped:
            with io.TextIOWrapper(zipped, encoding='utf-8', newline='') as stream:
                writer = csv.writer(stream, delimiter='\t', lineterminator='\n')
                writer.writerow(('包ID','文件SHA256','样本组','输入方式','目标','输入码','原排名','加载后排名','原首选','加载后首选'))
                for rec in records:
                    group = '组合' if 'members' in rec else '独立'
                    if rec.get('category') in ('玩家口语', '同好口语'):
                        groups = [group,rec['category']]
                    else:
                        groups = [group]
                    counts = defaultdict(Counter)
                    unique = set()
                    unresolved = {}
                    for role, mode, w, code, old, new, first, last in result(cache/rec['cache'], rec):
                        require((role,mode,w) not in unique, '评测样本重复')
                        unique.add((role,mode,w))
                        if role == 'split':
                            original = unresolved.pop((mode, w))
                            splits.append((rec['id'],rec['title'],MODES[mode],w,original,code,new,last))
                            continue
                        entry = [rec['id'], rec['sha256'], role, mode, w, code, old, new, first, last]
                        writer.writerow(entry)
                        if role == 'target' and new == 0:
                            misses.append((rec['id'],rec['title'],MODES[mode],w,code,old,last))
                            if mode in ('full','t9'):
                                unresolved[mode,w] = code
                        if role != 'target' and (old!=new or first!=last):
                            changes.append((rec['id'],rec['title'],role,MODES[mode],w,code,old,new,first,last))
                        tally = Counter(n=1, before1=int(old==1),after1=int(new==1),before3=int(0<old<=3),
                                        after3=int(0<new<=3),before5=int(old>0),after5=int(new>0),
                                        lost1=int(old==1 and new!=1),lost5=int(old>0 and new==0),
                                        gained5=int(old==0 and new>0), changed=int(first!=last))
                        counts[role,mode].update(tally)
                        for owner in groups:
                            stats[owner,role,mode].update(tally)
                    require(not unresolved, rec['id']+' 漏测分音')
                    for mode in MODES:
                        require(counts['target',mode]['n'] == rec['words']
                                and counts['common',mode]['n'] == common, rec['id']+' 评测条数不足')
                    for role in controls:
                        for mode in MODES:
                            x = counts[role,mode]
                            if x['n']:
                                by_pack.append([group,rec['id'],rec['title'],role,MODES[mode],*numbers(x),rec['sha256']])
    tabcols = ['样本数','原首选','后首选','原前三','后前三','原前五','后前五','失去首选','移出前五','新进前五','首候选变化']
    tsv(folder/'分包评测.tsv', ['类型','包ID','名称','样本组','输入方式',*tabcols,'文件SHA256'], by_pack)
    tsv(folder/'汇总.tsv', ['范围','样本组','输入方式',*tabcols],
        ([group,role,MODES[mode],*numbers(x)] for (group,role,mode),x in stats.items()))
    tsv(folder/'未进前五.tsv', ['包ID','包名','输入方式','词','编码','原排名','加载后首选'], misses)
    tsv(folder/'分音复查.tsv', ['包ID','包名','输入方式','词','原编码','复查编码','复查排名','复查首选'], splits)
    tsv(folder/'常用词变动.tsv', ['包ID','包名','样本组','输入方式','词','编码','原排名','后排名','原首选','加载后首选'], changes)
    (folder/'测试环境.json').write_text(json.dumps(fingerprint,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    md = ['# 中文领域词库离线评测','',
          '每份文件在相同的 JVM 引擎、官方词包和离线模型上分别测试加载前后。每次输入清空上下文，不模拟个人学习。',
          '排名 0 表示前五个候选中没有整段命中。只算消耗完整输入的候选，截短候选保留位置。简拼取每字首字母，混拼保留首音节，其余字取首字母。九键使用全拼对应的数字串。',
          '','同一词出现在多个词包时分别计分。组合单列，玩家口语和同好口语都是独立包的子集。数值反映本批词条的可输入性，不能推算聊天频率或真实用户满意度。','']
    for role,title,note in [('target','词包内的词', '每条记录各测四种输入。'),
                           ('common','固定常用词',f'每个包重复测基础词表中按原序取的前 {common} 个不同多字词。'),
                           ('rival','同码常用词',f'从基础词表前 {fingerprint["rivals"]} 个不同多字词中，取与本包有相同全拼或九键码、且不在本包的词。与固定样本可能重叠。')]:
        md.extend(['## '+title,'',note,'','|范围|输入|样本|首选 前 → 后|前三 前 → 后|前五 前 → 后|加载后前五率|失去首选|移出前五|',
                   '|---|---|---:|---:|---:|---:|---:|---:|---:|'])
        for group in ('独立','玩家口语','同好口语','组合'):
            for mode in MODES:
                c = stats.get((group,role,mode))
                if not c: continue
                md.append('|'+ '|'.join([group,MODES[mode],str(c['n']),
                          *[str(c['before'+n])+' → '+str(c['after'+n]) for n in ('1','3','5')],
                          f"{c['after5']/c['n']:.3%}",str(c['lost1']),str(c['lost5'])])+'|')
        md.append('')
    md.extend(['## 连打未进前五的词', '',
               '[分音复查](分音复查.tsv) 仅检查上表中全拼或九键全码未进前五的词。全拼显式分隔各音节，九键先锁定首音节再输入余下数字。复查命中单列，原结果不变。', ''])
    for mode in ('full','t9'):
        subset = [r for r in splits if r[2] == MODES[mode]]
        if subset:
            md.append(f"- {MODES[mode]}在独立包和组合中共 {len(subset)} 次未进前五，分音后 {sum(r[6] > 0 for r in subset)} 次进入前五。")
    md.extend(['','## 复查','','[分包明细](分包评测.tsv) 和 [汇总](汇总.tsv) 可按输入方式筛选。'
               '[未进前五](未进前五.tsv) 列出遗漏，[常用词变动](常用词变动.tsv) 同时保留升降和首选变化。',
               '逐词结果.tsv.gz 按 target（词包）、common（固定常用词）、rival（同码常用词）记录原始排名。文件摘要与目录中的 SHA-256 对应。',
               '引擎和模型文件摘要见 [测试环境](测试环境.json)。本测试没有连接手机，也没有测试任意自选组合。',''])
    (folder/'评测报告.md').write_text('\n'.join(md),encoding='utf-8')
    for mode in MODES:
        print(mode,stats['独立','target',mode])


def numbers(c):
    return [c[k] for k in 'n before1 after1 before3 after3 before5 after5 lost1 lost5 gained5 changed'.split()]


def main():
    ap=argparse.ArgumentParser(description='使用本地 JVM 和中文引擎离线对测独立包与组合')
    ap.add_argument('folder',type=Path)
    ap.add_argument('--common',type=int,default=250)
    ap.add_argument('--rivals',type=int,default=15000)
    ap.add_argument('--jobs',type=int,default=2)
    ap.add_argument('--cache',type=Path)
    args=ap.parse_args()
    if min(args.common,args.rivals,args.jobs)<1: ap.error('参数须为正数')
    folder=args.folder.resolve()
    data=verify(folder)
    records=data['packs']+data['bundles']
    report=folder/'evaluation'
    require(not report.exists(),'输出目录已有评测，请使用全新构建目录')
    with tempfile.TemporaryDirectory(prefix='domain-eval-') as tmp:
        cache=args.cache.resolve() if args.cache else Path(tmp)
        cache.mkdir(parents=True,exist_ok=True)
        cache,fingerprint=batch(records,folder,cache,args.common,args.rivals,args.jobs)
        with tempfile.TemporaryDirectory(dir=folder) as dest:
            stage=Path(dest)/'evaluation'
            stage.mkdir()
            summary(stage,records,cache,fingerprint)
            stage.rename(report)


if __name__ == '__main__':
    main()
