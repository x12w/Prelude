#!/usr/bin/env python3
"""重建中文基础词典 data/lexicon.tsv（词\t拼音\t词频，按词频降序）。

来源（版本和散列固定在 SOURCES 里，--fetch 只补缺少的文件）：
  - 万象词库 amzxyz/rime-wanxiang-data（数据 CC BY 4.0）：zi / jichu / duoyin 为主表，diming / mingren 为实体层
  - THUOCL 清华开放中文词库（MIT）：领域词，实体层
  - jieba dict.txt（MIT）：单字的独立成词频率；万象没有的词作回退
  - 万象主表之外的长尾（--tail-out）：交给 build_rare.py 并入 prediction/rare.tsv，只在完整拼音精确匹配时列在最后
  - 维基百科标题（fcitx5-pinyin-zhwiki 打包的 zhwiki all-titles，CC BY-SA 4.0）：可选 --wiki-out。约 130 万条且没有
    词频（浏览量数据下载不到），整份会让 rare.tsv 涨到约 40MB，所以默认不进包

只用上游的数据文件，不用万象仓库里的程序代码（那部分未授权）。

词频口径：
  - 引擎打分是 log(词频/总词频)，固定常数（新词包、简拼罚分等）是按旧词典的刻度调的，所以新词频换到旧词典的刻度上：
    多字词用两边都有的词做分位对应（--mapping value，默认），旧词典已有的词基本保持原来的概率，万象独有的短语和
    新词按它们在万象里的值落到同一刻度；尾部按对数线性外推。单字按 jieba 独立成词频率排名，取旧词典同名次单字的
    词频（万象单字是字在所有词里出现的总次数，不能当独立成词概率）。万象数值做过对数压缩，不能直接相加。
  - 万象偏低的词用 jieba 往上修（几何平均），同音词权重互换和语料偏置见 training/lexicon_adjust.tsv。
  - 一词多音：按万象"词+读音"的统计比例分配；单字读音占比下限 1/2000。
  - 回退和实体层先映射到同一刻度再降一档（×0.5），实体层还要低于同音的主表常用词（≤ 0.6 × 同音最高主表词）。

用法：
  python3 training/build_lexicon.py --cache DIR [--fetch] --old 旧lexicon.tsv --out OUT/lexicon.tsv --tail-out OUT/tail_pinyin.txt
  python3 training/build_rare.py OUT/lexicon.tsv large_pinyin.txt,OUT/tail_pinyin.txt pinyin_dict.json prediction/rare.tsv
--old 是原数据包里的旧词典，只用来取词频刻度和旧字集。pinyin_dict.json 由 pypinyin 0.53.0 的 pinyin_dict 导出。
"""
import argparse
import hashlib
import math
import re
import tarfile
import gzip
import unicodedata
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WX = "https://raw.githubusercontent.com/amzxyz/rime-wanxiang-data/aea2b289f60833f1a34c75a4cf16ecb42062802e/"
THU = "https://raw.githubusercontent.com/thunlp/THUOCL/a30ce79d895d01ab5132a5c74c29703ff7efb4cc/"
JIEBA = "https://raw.githubusercontent.com/fxsjy/jieba/67fa2e36e72f69d9134b8a1037b83fbb070b9775/jieba/dict.txt"
ZHWIKI = ("http://archive.ubuntu.com/ubuntu/pool/universe/f/fcitx5-pinyin-zhwiki/"
          "fcitx5-pinyin-zhwiki_0.3.0.20260416.orig-zhwiki.tar.gz")
THU_FILES = ["IT", "caijing", "car", "chengyu", "food", "law", "medical", "animal", "lishimingren", "diming"]
SOURCES = {
    "wanxiang-zi.dict.yaml": (WX + "dicts/zi.dict.yaml", "72d19be950e11a71688b1991534f35ddc9a56fcbf6692baa7524cdf8be478777"),
    "wanxiang-jichu.dict.yaml": (WX + "dicts/jichu.dict.yaml", "4adcc29b11bab03019e8de0b31164974ced95d393068221a67b4e910636d6f9f"),
    "wanxiang-duoyin.dict.yaml": (WX + "dicts/duoyin.dict.yaml", "b1a4ecf0ce2d9cb047b186f5bc1c1c48e21cd22537d0104bc0a4390736331222"),
    "wanxiang-diming.dict.yaml": (WX + "dicts/diming.dict.yaml", "86052a3f42cabd25b31ff1e114028f29e3867e93a58e1c8b0a96f7200c708f8f"),
    "wanxiang-mingren.dict.yaml": (WX + "dicts/mingren.dict.yaml", "57b18decd3247f487c1f4e5ca0b5c3ccee981c0f631b2efe512ddcc895e90880"),
    "wanxiang-LICENSE": (WX + "LICENSE", "9e5f1b3c610b9c2da5c313bf81d577a7d1acec686bdb0384edefa6df0f90cd94"),
    "jieba-dict.txt": (JIEBA, "7197c3211ddd98962b036cdf40324d1ea2bfaa12bd028e68faa70111a88e12a8"),
    "THUOCL-LICENSE": (THU + "LICENSE", "db4b8cca414db4cf487b933d07a0514f77caf44f9f3d392f2bc9d7ba0d511c58"),
    "THUOCL_IT.txt": (THU + "data/THUOCL_IT.txt", "e8cd42c9f5559735fa3bfb91515cbe051f991efd4a803038a1d5c0da85af3526"),
    "THUOCL_caijing.txt": (THU + "data/THUOCL_caijing.txt", "68e63d2009e59c6f388eeaa789d19b6a681657de3e8e56cc3479b21cd8548542"),
    "THUOCL_car.txt": (THU + "data/THUOCL_car.txt", "58ffd756b89e8574852bc72c254276a1d7fa8821342eb3cbf3be73ca33ab921c"),
    "THUOCL_chengyu.txt": (THU + "data/THUOCL_chengyu.txt", "c339d5d6e37d4f8ecdcb82f2a02b7fdfc66796f0a5215155f2aff8a77e89a7eb"),
    "THUOCL_food.txt": (THU + "data/THUOCL_food.txt", "084caa96ad4f976720003e9420097ba7cb5ddbb17f9f8c8f76bc4b8e0cc777fd"),
    "THUOCL_law.txt": (THU + "data/THUOCL_law.txt", "8ef1a5f41052ac95dedde88b167c5031a43b3e0211bf128b6125736cc76ef7b2"),
    "THUOCL_medical.txt": (THU + "data/THUOCL_medical.txt", "a01f39f1677af0b6a620bbc68bf293e8e436f06248b74adb625cd61d9ad7bbcd"),
    "THUOCL_animal.txt": (THU + "data/THUOCL_animal.txt", "bcdc95a32fe713d4bc32957ae26174e3b464908e318e821c9abb295e90249145"),
    "THUOCL_lishimingren.txt": (THU + "data/THUOCL_lishimingren.txt", "d0e5094016e6db8c55d363dc022f48f7b1753cf6d07e216f63cf522ce8e53605"),
    "THUOCL_diming.txt": (THU + "data/THUOCL_diming.txt", "ca5574399da5750a2c36dc373f36e31a66ed1f8a4b21646df6ca44ec0b888d89"),
    "zhwiki.tar.gz": (ZHWIKI, "47de9132eba9a45b908c6035db18792d315b0016f3de309981b2aa01e6e9c65d"),
}
HAN = re.compile(r"^[一-鿿]+$")
MAX_LEN = 6
SYL = set((ROOT / "prediction" / "syllables.txt").read_text(encoding="utf-8").split())


def fetch(args, name):
    url, expected = SOURCES[name]
    path = args.cache / name
    if not path.exists():
        if not args.fetch:
            raise SystemExit(f"缺少 {path}，加 --fetch 下载")
        with urllib.request.urlopen(url, timeout=120) as r:
            path.write_bytes(r.read())
    actual = hashlib.sha256(path.read_bytes()).hexdigest()
    if actual != expected:
        raise SystemExit(f"{name} 散列不符：{actual}")
    return path


def plain(s):
    s = unicodedata.normalize("NFD", s.replace("ü", "v"))
    s = "".join(c for c in s if unicodedata.category(c) != "Mn")
    return s.replace("ü", "v").lower()


def rime_rows(path):
    """Rime .dict.yaml 正文：词\t带调拼音\t权重。"""
    body = False
    for line in path.open(encoding="utf-8"):
        if line.startswith("..."):
            body = True
            continue
        if not body or line.startswith("#"):
            continue
        p = line.rstrip("\n").split("\t")
        if len(p) < 3 or not p[2].strip().isdigit():
            continue
        yield p[0], plain(p[1]), int(p[2])


def good(word, py):
    sy = py.split()
    return HAN.match(word) and len(sy) == len(word) and all(s in SYL for s in sy)


def curve(values):
    """降序的词频曲线 → 函数 名次(0 起)→词频。名次 ≥ lo（多字词 2 万）时用齐普夫律（log f 对 log 名次线性）外推，保证严格递减。"""
    v = sorted(values, reverse=True)
    lo = min(20000, len(v) // 5)
    hi = min(len(v) - 1, lo * 5)
    xs = [math.log(r + 1) for r in range(lo, hi, 50)]
    ys = [math.log(v[r]) for r in range(lo, hi, 50)]
    mx, my = sum(xs) / len(xs), sum(ys) / len(ys)
    slope = sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / sum((x - mx) ** 2 for x in xs)
    # 旧词典尾部是 jieba 的词频下限截出来的，偏陡（约 -2）；外推时放缓到 -1.5，免得新增的尾部词全挤在词频 1
    slope = max(slope, -1.5)
    base = math.log(v[lo]) - slope * math.log(lo + 1)

    def f(r):
        if r < lo:
            return float(v[r])
        return max(1.0, math.exp(base + slope * math.log(r + 1)))
    return f, slope


def interp_by_value(pairs):
    """pairs = [(原始值, 新词频)]，原始值降序。返回 原始值→新词频 的单调插值函数。"""
    keys = [k for k, _ in pairs]

    def f(x):
        lo, hi = 0, len(keys) - 1
        if x >= keys[0]:
            return pairs[0][1]
        if x <= keys[-1]:
            return pairs[-1][1] * max(x, 1) / max(keys[-1], 1)
        while hi - lo > 1:
            mid = (lo + hi) // 2
            if keys[mid] >= x:
                lo = mid
            else:
                hi = mid
        return pairs[hi][1]
    return f


def quantile_transfer(shared_src, shared_dst):
    """两个来源共有的词：把源刻度的值换到目标刻度（按分位）。"""
    a = sorted(shared_src, reverse=True)
    b = sorted(shared_dst, reverse=True)

    def f(x):
        lo, hi = 0, len(a)
        while lo < hi:
            mid = (lo + hi) // 2
            if a[mid] >= x:
                lo = mid + 1
            else:
                hi = mid
        return b[min(lo, len(b) - 1)]
    return f


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--fetch", action="store_true")
    ap.add_argument("--old", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--wiki-out", type=Path, help="可选：维基标题长尾（无词频，130 万条，体积大，默认不进包）")
    ap.add_argument("--tail-out", type=Path, help="万象主表之外的长尾词（large_pinyin 格式），给 build_rare.py")
    ap.add_argument("--tail", type=int, default=450000, help="长尾截到万象第几名")
    ap.add_argument("--words", type=int, default=215000, help="主表多字词条数（内存：25.5 万行时桌面 JVM 堆约 +31MB）")
    ap.add_argument("--entity-max", type=int, default=10000, help="万象地名/名人实体层上限")
    ap.add_argument("--thuocl-max", type=int, default=10000, help="THUOCL 领域词上限")
    ap.add_argument("--jieba-max", type=int, default=3000, help="jieba 回退上限")
    ap.add_argument("--mapping", choices=["rank", "value"], default="value", help="名次映射或按值映射到旧刻度")
    ap.add_argument("--repair-min", type=int, default=20, help="jieba 词频至少多少才参与修补")
    ap.add_argument("--repair-ratio", type=float, default=1.0, help="jieba 换算值高出万象多少倍才修补")
    ap.add_argument("--down-min", type=int, default=0, help="jieba 词频至少多少时也往下修（0=不往下修）")
    ap.add_argument("--down-ratio", type=float, default=4.0)
    ap.add_argument("--char-min", type=int, default=100, help="万象单字权重下限（旧字集总是保留）")
    args = ap.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    paths = {k: fetch(args, k) for k in SOURCES}

    # —— 旧词典：曲线与字集（原数据包 shurufa-data.tar.gz 里的 data/lexicon.tsv） ——
    OLD_SHA = "9e5771af0c7b90780a367bec4af551b9a17151ffcc92eb6dc7253f80e9cdc064"
    if hashlib.sha256(args.old.read_bytes()).hexdigest() != OLD_SHA:
        raise SystemExit(f"--old 应为原数据包里的 lexicon.tsv（sha256 {OLD_SHA[:12]}…），不要传新生成的词典")
    old_word, old_chars = {}, set()
    for line in args.old.open(encoding="utf-8"):
        w, py, f = line.rstrip("\n").split("\t")
        old_word[w] = max(old_word.get(w, 0), int(f))
        if len(w) == 1:
            old_chars.add(w)
    word_curve, wslope = curve([f for w, f in old_word.items() if len(w) > 1])
    char_curve, cslope = curve([f for w, f in old_word.items() if len(w) == 1])

    # —— 万象主表：按 (词, 无调拼音) 汇总 ——
    rows = {}
    for name in ("wanxiang-jichu.dict.yaml", "wanxiang-duoyin.dict.yaml"):
        for w, py, f in rime_rows(paths[name]):
            if 2 <= len(w) <= MAX_LEN and good(w, py):
                rows[(w, py)] = rows.get((w, py), 0) + f
    wx_word = {}
    for (w, py), f in rows.items():
        wx_word[w] = max(wx_word.get(w, 0), f)
    zi = {}
    for w, py, f in rime_rows(paths["wanxiang-zi.dict.yaml"]):
        if len(w) == 1 and good(w, py):
            zi[(w, py)] = zi.get((w, py), 0) + f
    zi_char = {}
    for (w, py), f in zi.items():
        zi_char[w] = max(zi_char.get(w, 0), f)

    # 修补：万象对一部分词明显偏低（如"老师"10767 而"老是"409258；政务、历史类词整体偏低，专名统一压到 10、46），
    # jieba 换算到万象刻度后更高时，取两者的几何平均。只往上修，不往下压（现代新词在 jieba 里普遍偏低或没有）。
    jieba = {}
    for line in paths["jieba-dict.txt"].open(encoding="utf-8"):
        p = line.split()
        if len(p) >= 2:
            jieba[p[0]] = int(p[1])
    shared = [w for w in wx_word if w in jieba and len(w) > 1]
    jieba_to_wx = quantile_transfer([jieba[w] for w in shared], [wx_word[w] for w in shared])
    keys_of = {}
    for key in rows:
        keys_of.setdefault(key[0], []).append(key)
    repaired = 0
    for w in shared:
        if jieba[w] >= args.repair_min:
            j = jieba_to_wx(jieba[w])
            down = args.down_min and jieba[w] >= args.down_min and wx_word[w] > args.down_ratio * j
            if j > args.repair_ratio * wx_word[w] or down:
                new = math.sqrt(j * max(wx_word[w], 1))
                scale = new / max(wx_word[w], 1)
                for key in keys_of[w]:
                    rows[key] = rows[key] * scale
                wx_word[w] = new
                repaired += 1

    # 人工调整表：系数行"词\t系数"；互换行"词\t=同音词"（万象里一批同音词的权重疑似互换，如 老师/老是、形成/行程）
    adjust = {}
    adj_path = ROOT / "training" / "lexicon_adjust.tsv"
    for line in adj_path.open(encoding="utf-8"):
        if line.startswith("#") or not line.strip():
            continue
        w, val = line.rstrip("\n").split("\t")[:2]
        if val.startswith("="):
            b = val[1:]
            if w not in wx_word or b not in wx_word:
                raise SystemExit(f"调整表互换项不在万象里：{w} {b}")
            fa, fb = wx_word[w], wx_word[b]
            for x, scale in ((w, fb / fa), (b, fa / fb)):
                for key in keys_of[x]:
                    rows[key] = rows[key] * scale
            wx_word[w], wx_word[b] = fb, fa
        else:
            adjust[w] = float(val)

    # —— 多字词：前 N 名按万象排名，取旧曲线同名次的词频 ——
    ranked = sorted(wx_word.items(), key=lambda kv: (-kv[1] * adjust.get(kv[0], 1.0), kv[0]))
    chosen = ranked[: args.words]
    F = {}
    if args.mapping == "rank":
        for r, (w, _) in enumerate(chosen):
            F[w] = word_curve(r)
    else:
        # 按值映射：用两边都有的词（多字）做分位对应，旧词典里已有的词基本保持原来的概率刻度，
        # 万象独有的短语、新词按它们在万象里的值落到同一刻度上。
        adj = lambda w: wx_word[w] * adjust.get(w, 1.0)
        both = [w for w, _ in chosen if w in old_word]
        a = sorted((adj(w) for w in both), reverse=True)
        b = sorted((old_word[w] for w in both), reverse=True)
        cut = int(len(a) * 0.9)
        xs = [math.log(a[i]) for i in range(len(a) // 2, cut)]
        ys = [math.log(b[i]) for i in range(len(a) // 2, cut)]
        mx, my = sum(xs) / len(xs), sum(ys) / len(ys)
        gamma = sum((x - mx) * (y - my) for x, y in zip(xs, ys)) / sum((x - mx) ** 2 for x in xs)
        q = quantile_transfer(a, b)
        for w, _ in chosen:
            x = adj(w)
            F[w] = float(q(x)) if x >= a[cut] else max(1.0, b[cut] * (x / a[cut]) ** gamma)
        wslope = gamma
    wx_to_F = interp_by_value([(wx_word[w] * adjust.get(w, 1.0), F[w]) for w, _ in chosen])

    # —— 单字：按 jieba 独立成词频率排名（万象单字是字在所有词里出现的总次数，不能当独立成词概率） ——
    chars = {c for c, f in zi_char.items() if f >= args.char_min} | (old_chars & set(zi_char))
    char_rank = sorted(chars, key=lambda c: (-jieba.get(c, 0), -zi_char.get(c, 0), c))
    for r, c in enumerate(char_rank):
        F[c] = char_curve(r) if jieba.get(c, 0) > 0 else min(char_curve(r), 3.0)

    layer = {w: "main" for w in F}
    readings = {}  # 词 → {拼音: 占比}
    for (w, py), f in rows.items():
        if w in F:
            readings.setdefault(w, {})[py] = f
    for (w, py), f in zi.items():
        if w in F:
            readings.setdefault(w, {})[py] = f

    # —— 回退与实体层 ——
    from pypinyin import lazy_pinyin

    cands = {}

    def add_extra(w, raw_wx, tag, py=None):
        if w in F or not (2 <= len(w) <= MAX_LEN) or not HAN.match(w):
            return
        old = cands.get(w)
        if old and old[1] >= raw_wx:
            return
        cands[w] = (tag, raw_wx, py)

    for name, tag in (("wanxiang-mingren.dict.yaml", "entity"), ("wanxiang-diming.dict.yaml", "entity")):
        for w, py, f in rime_rows(paths[name]):
            if good(w, py):
                add_extra(w, f, tag, py)
    # THUOCL：文档频率 DF，先按与万象共有词的分位换到万象刻度
    thu = {}
    for t in THU_FILES:
        for line in paths[f"THUOCL_{t}.txt"].open(encoding="utf-8"):
            p = line.split()
            if len(p) >= 2 and p[-1].isdigit():
                thu[p[0]] = max(thu.get(p[0], 0), int(p[-1]))
    tshared = [w for w in thu if w in wx_word]
    thu_to_wx = quantile_transfer([thu[w] for w in tshared], [wx_word[w] for w in tshared])
    for w, df in thu.items():
        if w not in wx_word:
            add_extra(w, thu_to_wx(df), "thuocl")
    # jieba 回退：万象 155 万词里都没有、jieba 词频 ≥ 20 的词
    for w, f in jieba.items():
        if f >= 20 and w not in wx_word:
            add_extra(w, jieba_to_wx(f), "jieba")

    limit = {"entity": args.entity_max, "thuocl": args.thuocl_max, "jieba": args.jieba_max}
    for tag in limit:
        group = sorted((kv for kv in cands.items() if kv[1][0] == tag), key=lambda kv: (-kv[1][1], kv[0]))
        taken = 0
        for w, (_, raw_wx, py) in group:
            if taken >= limit[tag]:
                break
            py = py or " ".join(lazy_pinyin(w))
            if not good(w, py):
                continue
            F[w] = 0.5 * wx_to_F(raw_wx) * adjust.get(w, 1.0)
            layer[w] = tag
            readings[w] = {py: 1}
            taken += 1

    # 实体层与回退不压过同音的主表词
    best_main = {}
    for w, rs in readings.items():
        if layer[w] == "main" and len(w) > 1:
            for py in rs:
                best_main[py] = max(best_main.get(py, 0), F[w])
    for w, tag in layer.items():
        if tag != "main":
            py = next(iter(readings[w]))
            if py in best_main:
                F[w] = min(F[w], 0.6 * best_main[py])

    # —— 输出：每个读音一行，按词频降序 ——
    out = []
    for w, rs in readings.items():
        top = max(rs.values())
        for py, f in rs.items():
            share = f / top if top else 1.0
            if len(w) == 1:
                share = max(share, 1 / 2000)
            elif share < 1 / 50:
                continue  # 多字词的偶发异读（多半是标注噪声）
            out.append((w, py, max(1, round(F[w] * share))))
    out.sort(key=lambda t: (-t[2], t[0], t[1]))
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("w", encoding="utf-8") as fo:
        for w, py, f in out:
            fo.write(f"{w}\t{py}\t{f}\n")
    counts = {}
    for t in layer.values():
        counts[t] = counts.get(t, 0) + 1
    print(f"lexicon.tsv {len(out)} 行，{len(F)} 词；分层 {counts}；修补 {repaired} 词；曲线斜率 词 {wslope:.3f} 字 {cslope:.3f}")

    if args.tail_out:
        n = 0
        with args.tail_out.open("w", encoding="utf-8") as fo:
            for w, _ in ranked[args.words: args.tail]:
                if w in F:
                    continue
                for (_, py) in keys_of[w]:
                    if rows[(w, py)] * 50 >= wx_word[w]:
                        fo.write(f"{w}: {py}\n")
                        n += 1
        print(f"长尾 {n} 条 → {args.tail_out}")

    if args.wiki_out:
        wiki_titles(paths["zhwiki.tar.gz"], args.wiki_out, set(F))


def wiki_titles(path, out, known):
    """维基标题 → large_pinyin.txt 同格式（词: 拼音），给 build_rare.py 作长尾来源。"""
    from opencc import OpenCC
    from pypinyin import lazy_pinyin
    cc = OpenCC("t2s")
    skip = re.compile(r"(列表|年表|一览|索引|消歧义|模板|列车|事件|年代|世纪)$")
    seen = set()
    with tarfile.open(path) as tar:
        member = next(m for m in tar.getmembers() if m.name.endswith("all-titles-in-ns0.gz"))
        raw = gzip.decompress(tar.extractfile(member).read()).decode("utf-8", "replace")
    n = 0
    with out.open("w", encoding="utf-8") as fo:
        for title in raw.splitlines():
            t = cc.convert(title.strip())
            if not (2 <= len(t) <= MAX_LEN) or not HAN.match(t) or skip.search(t) or t in known or t in seen:
                continue
            seen.add(t)
            py = lazy_pinyin(t)
            if len(py) == len(t) and all(p in SYL for p in py):
                fo.write(f"{t}: {' '.join(py)}\n")
                n += 1
    print(f"维基标题 {n} 条 → {out}")


if __name__ == "__main__":
    main()
