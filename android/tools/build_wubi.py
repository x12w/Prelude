"""从 rime-wubi 的 wubi86.dict.yaml（LGPL-3.0）生成 wubi.tsv：字词\t编码\t权重（去掉注释行、z 键编码和扩展区生僻字）"""
import sys
src, dst = sys.argv[1], sys.argv[2]
body = False
n = 0
with open(src, encoding='utf-8') as f, open(dst, 'w', encoding='utf-8') as o:
    for line in f:
        line = line.rstrip('\n')
        if not body:
            body = line == '...'
            continue
        if not line or line.startswith('#'):
            continue
        p = line.split('\t')
        if len(p) < 2 or not p[1].isalpha() or not p[1].islower() or len(p[1]) > 4:
            continue
        if any(ord(ch) > 0xFFFF or 0x3400 <= ord(ch) <= 0x4DBF for ch in p[0]):
            continue  # 生僻字（扩展区）多数手机字体显示不了
        w = p[2] if len(p) > 2 and p[2].isdigit() else '0'
        o.write(f'{p[0]}\t{p[1]}\t{w}\n')
        n += 1
print(n, 'entries')
