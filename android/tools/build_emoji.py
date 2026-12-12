#!/usr/bin/env python3
"""从 Unicode CLDR 中文 annotations 生成 emoji 触发词表 android/emoji/emoji.tsv（词\t表情1 表情2 表情3）。
数据：https://github.com/unicode-org/cldr-json  cldr-annotations-full/annotations/zh/annotations.json（Unicode License V3）
用法：python3 -I build_emoji.py annotations.json ../emoji/emoji.tsv
规则：只取 2–6 个汉字的词；同一个词对应超过 8 个表情的（如"动物""食物"）太泛，丢弃；名称(tts)命中的排前面，每词最多 3 个。
设备上再用 Paint.hasGlyph 过滤系统字体显示不了的表情。"""
import json, re, sys
from collections import defaultdict

src, out = sys.argv[1], sys.argv[2]
ann = json.load(open(src, encoding='utf-8'))['annotations']['annotations']
cjk = re.compile(r'^[一-鿿]{2,6}$')
by_word = defaultdict(list)
for emo, v in ann.items():
    if not any(ord(ch) >= 0x2190 for ch in emo):   # 跳过 ©、® 等普通符号
        continue
    tts = set(v.get('tts', []))
    for w in v.get('tts', []) + v.get('default', []):
        if cjk.match(w):
            by_word[w].append((0 if w in tts else 1, emo))
rows = []
for w, lst in sorted(by_word.items()):
    uniq = []
    for _, e in sorted(lst, key=lambda x: x[0]):
        if e not in uniq:
            uniq.append(e)
    if len(uniq) > 8:
        continue
    rows.append(w + '\t' + ' '.join(uniq[:3]))
with open(out, 'w', encoding='utf-8') as f:
    f.write('# 生成自 Unicode CLDR zh annotations（Unicode License V3），见 tools/build_emoji.py\n')
    f.write('\n'.join(rows) + '\n')
print(len(rows), 'words')
