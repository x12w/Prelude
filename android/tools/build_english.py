"""英文候选数据：
- en_words.tsv：wordfreq 3.1.1 large_en（代码 Apache-2.0，数据 CC BY-SA 4.0，见其 README）前 5 万个纯字母词，频率×1e9 取整
- en_bigram.tsv：NLTK Gutenberg 语料（公有领域）统计的二元组，只保留两词都在词表里、次数≥2 的
用法：python3 build_english.py <large_en.msgpack.gz> <gutenberg 目录> <输出目录>
"""
import gzip, msgpack, re, sys, os, collections

src, gut, out = sys.argv[1:4]
data = msgpack.unpackb(gzip.open(src).read(), raw=False)
words = []
for cb, bucket in enumerate(data[1:]):
    f = 10 ** (-cb / 100)
    for w in bucket:
        if re.fullmatch(r"[a-z]+(?:'[a-z]+)?", w):
            words.append((w, f))
    if len(words) >= 50000:
        break
words = words[:50000]
vocab = {w for w, _ in words}
with open(os.path.join(out, 'en_words.tsv'), 'w') as o:
    for w, f in words:
        o.write(f'{w}\t{max(1, int(f * 1e9))}\n')
bi = collections.Counter()
for fn in sorted(os.listdir(gut)):
    if not fn.endswith('.txt'):
        continue
    text = open(os.path.join(gut, fn), encoding='latin-1').read().lower()
    for sent in re.split(r"[.!?;:\n]{1,}\s*", text):
        toks = re.findall(r"[a-z]+(?:'[a-z]+)?", sent)
        for a, b in zip(toks, toks[1:]):
            if a in vocab and b in vocab:
                bi[(a, b)] += 1
with open(os.path.join(out, 'en_bigram.tsv'), 'w') as o:
    n = 0
    for (a, b), c in bi.most_common():
        if c < 2:
            break
        o.write(f'{a}\t{b}\t{c}\n'); n += 1
print(len(words), 'words', n, 'bigrams')
