#!/usr/bin/env python3
"""从 Unicode CLDR 中文 annotations 生成表情触发词表 android/emoji/emoji.tsv（词\t表情1 表情2 …）。
数据：https://github.com/unicode-org/cldr-json  cldr-annotations-full/annotations/zh/annotations.json（Unicode License V3）
用法：python3 -I build_emoji.py annotations.json ../emoji/emoji.tsv
规则（0.1.24）：
  - 每个表情的标准名称（tts）一定收录，且该表情排在这个词的第一位，保证所有表情都能用名称打出来；
  - 关键词（default）收录 1–6 个汉字的词；一个关键词对应超过 12 个表情的太泛（如"动物"），只保留名称命中的；
  - 每词最多 6 个表情，名称命中的排前面；
  - 文字默认样式的单码位符号（❤ ☀ ✌ 等）补上 U+FE0F，按彩色表情显示。
设备上再用 Paint.hasGlyph 过滤系统字体显示不了的表情。"""
import json, re, sys
from collections import defaultdict

src, out = sys.argv[1], sys.argv[2]
ann = json.load(open(src, encoding='utf-8'))['annotations']['annotations']
cjk = re.compile(r'^[一-鿿]{1,6}$')

def norm(e):
    if len(e) == 1 and ord(e) < 0x1F000:
        return e + '️'
    return e

tts_of = defaultdict(list)    # 词 -> 以它为名称的表情
kw_of = defaultdict(list)     # 词 -> 以它为关键词的表情
for emo, v in ann.items():
    if not any(ord(ch) >= 0x2190 for ch in emo):   # 跳过 ©、® 等普通符号
        continue
    e = norm(emo)
    for w in v.get('tts', []):
        for part in re.split(r'[:：，,\s]+', w):
            if cjk.match(part) and e not in tts_of[part]:
                tts_of[part].append(e)
    for w in v.get('default', []):
        if cjk.match(w) and e not in kw_of[w]:
            kw_of[w].append(e)
rows = []
for w in sorted(set(tts_of) | set(kw_of)):
    lst = list(tts_of.get(w, []))
    kws = kw_of.get(w, [])
    if len(kws) <= 12:
        lst += [e for e in kws if e not in lst]
    if not lst:
        continue
    rows.append(w + '\t' + ' '.join(lst[:6]))
with open(out, 'w', encoding='utf-8') as f:
    f.write('# 生成自 Unicode CLDR zh annotations（Unicode License V3），见 tools/build_emoji.py\n')
    f.write('\n'.join(rows) + '\n')
print(len(rows), 'words', file=sys.stderr)
