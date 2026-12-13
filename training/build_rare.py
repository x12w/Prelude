#!/usr/bin/env python3
"""生僻词/生僻字补充表：只在完整拼音精确匹配时按需加入候选（排在最后）。
来源：mozillazg/phrase-pinyin-data large_pinyin.txt（MIT）、pypinyin pinyin_dict（MIT），
可选追加维基标题（training/build_lexicon.py --wiki-out 生成，CC BY-SA 4.0）。
用法：build_rare.py lexicon.tsv large_pinyin.txt[,wiki_pinyin.txt] pinyin_dict.json out.tsv
输出：每行 "拼音(空格分隔)\t词1 词2 ..."，只含基础词典里没有的 (词, 拼音)。"""
import sys, json, unicodedata, re
lex, large, pdict, out = sys.argv[1:5]
known = set(); chars = set()
for line in open(lex, encoding='utf-8'):
    w, py, _ = line.rstrip('\n').split('\t')
    known.add((w, py)); chars.update(w)
def plain(s):
    s = s.replace('ü', 'v').replace('ǖ','v').replace('ǘ','v').replace('ǚ','v').replace('ǜ','v')
    s = ''.join(c for c in unicodedata.normalize('NFD', s) if unicodedata.category(c) != 'Mn')
    return s.replace('ü', 'v').lower()
SYL = re.compile(r'^[a-z]+$')
han = re.compile(r'^[一-鿿]+$')
groups = {}
def add(w, py):
    if (w, py) in known: return
    groups.setdefault(py, []).append(w)
# 单字：所有基本区汉字的所有读音
d = json.load(open(pdict, encoding='utf-8'))
for code, readings in d.items():
    ch = chr(int(code))
    if not han.match(ch): continue
    for r in readings.split(','):
        p = plain(r.strip())
        if SYL.match(p) and p != 'm' and p != 'n' and p != 'ng': add(ch, p)
# 词：2–6 字，所有字都在基础词典的字集里（排除繁体和怪字）
for line in (l for path in large.split(',') for l in open(path, encoding='utf-8')):
    if line.startswith('#') or ':' not in line: continue
    w, py = line.split(':', 1)
    w = w.strip(); sy = [plain(x) for x in py.split()]
    if not (2 <= len(w) <= 6) or not han.match(w) or len(sy) != len(w): continue
    if any(c not in chars for c in w) or not all(SYL.match(x) for x in sy): continue
    add(w, ' '.join(sy))
n = 0
with open(out, 'w', encoding='utf-8') as f:
    for py in sorted(groups):
        ws = list(dict.fromkeys(groups[py])); n += len(ws)
        f.write(py + '\t' + ' '.join(ws) + '\n')
print('keys', len(groups), 'words', n, file=sys.stderr)
