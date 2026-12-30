"""Pick infrequent specialist nouns for exact spellings, offline only.

A word must occur verbatim in a pinned dictionary or in a public Chinese
Wikidata label. The contrast model limits the index size. It never invents
entries or inspects benchmark data, user history or downloaded dictionaries.
"""
from collections import Counter
import csv
from pathlib import Path
from urllib.parse import quote
import hashlib
import math
import re
import urllib.request

from training import build_lexicon as lex

LABELS = 'https://huggingface.co/datasets/permutans/wikidata-labels/resolve/51005b1a1495beae6371838584ad73eaf170ebc9/'
ZH = {
    'zh': '7a96d3968470c5bd2f23b4b581c5ec39bce84a97562904e854dff28d664a2636',
    'zh-cn': '5015a1818fd7babfa5a0488ddfe3f1922363fe92c4a44bcec810eda391384d2c',
    'zh-hans': '8f45869c8f61bf7853d9fcb64dec79cd85fa8a2f599b0761eb3528d673b71609',
}
SPECIAL = {
    'huaxue': 'b52d7872b5a56af3518a88151facc71f9ebadf591bf2cd77262dd31829235675',
    'yaopin': 'c6be437ba6f4bf97af50e3f2af17b5770740cf1bc11478b3442c3d09cfcc9d48',
    'yixue': 'eaebd3e1e21be7d0ee8beb0cf337752a76ff8f21118bd77a14bdbd997159afa1',
    'wuzhong': '43fba7285d34b9195c8ece5d40a6488672a0620949354c55929424cb491f4747',
}
BUDGET = 1_712_000  # Record payload, leaving headroom for new character/reading pairs.
NAMES = re.compile('公司|学校|中学|小学|大学|学院|市立|国立|政府|俱乐部|村民|委员|乐队|铁路|大桥|高速公路|大楼|町|省道|国道|'
                   '机场|运动员|教堂|天主教|球场|足球|古迹|社区|区划|博物馆|遗址|自治|人民共和|'
                   '[岛乡县镇城村路桥街湾馆省殿河寺站团市区郡港宫旅庙队社局园邨州王党堂湖校奖]$')


def notices():
    """Attribution for the exact versions used for the built-in word index."""
    lines = [
        '中文术语与搭配统计 · 资料来源及显名声明', '',
        '此開放資料依政府資料開放授權條款 (Open Government Data License) 進行公眾釋出，使用者於遵守本條款各項規定之前提下，得利用之。',
        '政府資料開放授權條款 第 1 版  https://data.gov.tw/license', '',
        '以下各项列出提供机关、首次上架年份、资料集名称、元数据版本日期与资料集网址。',
        '闻弦使用公开术语的简体译名或转简后的词形，结合独立词源生成读音索引、频次分档与搭配参数。',
        '学位论文书目仅用题名栏统计词语及搭配，不分发书目或论文文本。提供机关未对本产品作出背书。', '',
        '國家圖書館  2015  國家圖書館臺灣博碩士論文知識加值系統  102–113 學年度  2026-12-18  https://data.gov.tw/dataset/14024',
    ]
    for file in ('naer.tsv', 'collocations.tsv'):
        with Path(__file__).with_name(file).open(encoding='utf-8', newline='') as src:
            for d in csv.DictReader(src, delimiter='\t'):
                lines.append(f"國家教育研究院  {d['issued'][:4]}  {d['dataset']}  {d['metadata']}  https://data.gov.tw/dataset/{d['id']}")
    return '\n'.join(lines) + '\n'


def pinned(args, name, url, sha):
    path = args.cache / name
    if not path.exists():
        if not args.fetch:
            raise SystemExit(f'缺少 {path}，加 --fetch 下载')
        with urllib.request.urlopen(url, timeout=120) as response:
            data = response.read(92 << 20)
        if hashlib.sha256(data).hexdigest() != sha:
            raise SystemExit(f'{name} 散列不符')
        path.write_bytes(data)
    elif hashlib.sha256(path.read_bytes()).hexdigest() != sha:
        raise SystemExit(f'{name} 散列不符')
    return path


def term_rows(args, manifest):
    path = Path(__file__).with_name(manifest)
    with path.open(encoding='utf-8', newline='') as fp:
        for info in csv.DictReader(fp, delimiter='\t'):
            url = info['url']
            if not info['id'].isdecimal() or not url.startswith('https://opendata.naer.edu.tw/學術名詞/'):
                raise ValueError('bad NAER reference')
            source = pinned(args, 'naer-' + info['id'] + '.csv', quote(url, safe=':/%'), info['sha256'])
            with source.open(encoding='utf-8-sig', newline='') as stream:
                rows = csv.DictReader(stream)
                count = 0
                for count, row in enumerate(rows, 1):
                    yield info['id'], row
            if count != int(info['rows']):
                raise ValueError('wrong NAER row count')


def term_lists(args, manifest, column, *, by_list=False):
    # Do not expand parentheses or join unrelated synonyms.
    for source, row in term_rows(args, manifest):
        for term in re.split('[;，；、,]', row[column] or ''):
            word = term.strip()
            yield (source, word) if by_list else word


def terminology(args):
    # Only use the supplied simplified translation as a dictionary word.
    return {w for w in term_lists(args, 'naer.tsv', '中國大陸譯名') if re.fullmatch('[一-鿿]{2,8}', w)}


def simplified_chars():
    import opencc

    cc = opencc.OpenCC('t2s')
    return str.maketrans({chr(i): cc.convert(chr(i)) for i in range(0x4e00, 0xa000)})


def labels(args):
    import duckdb

    files = [str(pinned(args, f'{lang}.parquet', LABELS + lang + '/part-0-of-1.parquet', sha))
             for lang, sha in ZH.items()]
    # Prefer explicit simplified labels. Convert traditional variants at
    # character level only. Keep the oldest entity ID as a weak tie-breaker.
    simplified = simplified_chars()
    with duckdb.connect(config={'threads': 3, 'memory_limit': '1200MB'}) as db:
        records = db.execute("""
            SELECT value, min(CAST(substr(id, 2) AS INTEGER)), bool_or(language!='zh')
            FROM read_parquet(?) WHERE left(id,1)='Q' AND regexp_full_match(value,'[一-鿿]{2,8}')
            GROUP BY value ORDER BY 2, 1
        """, [files])
        while rows := records.fetchmany(50000):
            for text, item, hans in rows:
                yield text if hans else text.translate(simplified), item, hans


def rates(positive, neutral):
    def counts(words):
        single, pair, first, end = (Counter() for _ in range(4))
        for w in words:
            single.update(w)
            pair.update(w[i:i+2] for i in range(len(w) - 1))
            first[w[0]] += 1
            end[w[-1]] += 1
        return single, pair, first, end

    for a, b in zip(counts(positive), counts(neutral)):
        scale = b.total() / a.total()
        yield {k: math.log2((v + .7) * scale / (b[k] + 8)) for k, v in a.items()}


def special_dictionaries(args):
    for source, sha in SPECIAL.items():
        filename = source + '.dict.yaml'
        yield source, pinned(args, 'wanxiang-' + filename, lex.WX + 'dicts/' + filename, sha)


def rank(args, nouns, useful, suffixes, eligible):
    # Only learn topic cues from the source nouns. Counterexamples include
    # unrelated labels, places and people, common among Wikidata items.
    items = list(labels(args))
    letters, pairs, starts, ends = rates(nouns, (w for w, _, _ in items if len(w) > 2))

    def score(w):
        n = len(w)
        value = sum(letters.get(c, -2.) for c in w) / n
        value += .8 * sum(pairs.get(w[i:i+2], -1.) for i in range(n - 1)) / (n - 1)
        value += .3 * ends.get(w[-1], -2.) + .13 * starts.get(w[0], -2.)
        if n >= 4:
            cuts = range(2, n - 1)
            if any(w[:i] in useful and w[i:] in useful for i in cuts):
                value += 2.
            if any(w[:i] in nouns or w[i:] in nouns for i in cuts):
                value += 1.
        elif n == 3:
            if w[:2] in nouns or w[1:] in nouns:
                value += .9
        else:
            value -= 1.55
        return value + 1.5 * (w[-1] in suffixes) + .5 * (4 <= n <= 6) - .45 * max(0, n - 5)

    choices = {}
    for source, path in special_dictionaries(args):
        for w, py, n in lex.rime_rows(path):
            if not eligible(w) or not lex.good(w, py):
                continue
            value = .28 * score(w) + .45 * math.log2(1 + n) + 1.9
            value -= {'wuzhong': 1.9, 'yaopin': .7}.get(source, 0.)
            if w not in choices or value > choices[w][0]:
                choices[w] = value, py, False

    for w, item, hans in items:
        if w in choices and choices[w][1]:
            old, py, _ = choices[w]
            choices[w] = old, py, True
            continue
        if NAMES.search(w) or not eligible(w):
            continue
        value = score(w) + .36 * hans + .36 * math.log2(600_000 / (item + 55_000))
        if value >= 1. and (w not in choices or value > choices[w][0]):
            choices[w] = value, '', False

    return sorted(choices.items(), key=lambda r: (-r[1][0], r[0]))
