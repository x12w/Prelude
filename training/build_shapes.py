#!/usr/bin/env python3
"""Derive U-mode lookup rows from 開放詞典's CC BY 3.0 dictionary and CC0 stroke order."""
import argparse
from collections import defaultdict
from functools import lru_cache
import hashlib
import itertools
from pathlib import Path
import re
import urllib.request

from pypinyin import lazy_pinyin

SOURCES = {
    "chaizi-jt.txt": ("kfcd/chaizi/e177ab54ce4edf255315a60593ffecbd8167e96b/chaizi-jt.txt",
                      "c341a99fc6a4a4f3169279c451ca55057a22603a5d7a520094378f65e817ad26"),
    "order.tsv": ("takushun-wu/han-ideographs-stroke-order/9fda75e04642ea9aec17afa0434c91b2fd6a90df/order.tsv",
                  "6fd0eb71a25d9e5387702a523df2e14312fd8f853d8a321ed7dc0f1db2c9e169"),
}
LEXICON = "bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c"
HSPNZ = str.maketrans("12345", "hspnz")
ALIASES = {
    "亻":"ren danrenpang danren", "彳":"chi shuangrenpang shuangren", "忄":"xin shuxinpang shuxin",
    "扌":"shou tishoupang tishou", "辶":"chuo zouzhi zouzhidi", "氵":"shui sandianshui",
    "冫":"bing liangdianshui", "灬":"huo sidian sidianhuo sidiandi", "礻":"shi shizipang",
    "衤":"yi yizipang", "讠":"yan yanzipang", "犭":"quan fanquan fanquanpang",
    "艹":"cao caozitou caotou", "宀":"mian baogaitou baogai", "冖":"mi tugaitou",
    "纟":"si jiaosipang jiaosi", "钅":"jin jinzipang", "⺮":"zhu zhuzitou", "竹":"zhu zhuzitou",
    "饣":"shi shizipang", "刂":"dao lidao lidaopang", "阝":"er fu shuangerpang",
    "囗":"wei kou fangkuang", "疒":"ne bing bingzitou", "爫":"zhao zhuazitou",
    "月":"yue rou", "女":"nv nu", "口":"kou kouzipang", "土":"tu tutipang tuzipang",
    "木":"mu muzipang", "王":"wang yu wangzipang", "日":"ri rizipang",
    "心":"xin xinzidi", "贝":"bei beizipang", "示":"shi shizipang",
    "丨":"shu gun", "一":"yi heng", "丿":"pie", "丶":"dian na", "乙":"yi zhe",
}
PIN = {"mumu":"林", "mumumu":"森", "mulin":"森", "riyue":"明", "renmu":"休", "jinjinjin":"鑫",
       "huohuo":"炎", "huohuohuo":"焱", "shuishuishui":"淼", "ririri":"晶", "koukoukou":"品",
       "nvzi":"好", "nuzi":"好", "renren":"从", "renrenren":"众", "niuniuniu":"犇", "tututu":"垚",
       "yuyang":"鲜", "yueyue":"朋", "risheng":"星", "sandianshuiqing":"清",
       "shuiqing":"清", "kouyu":"国", "menkou":"问", "menri":"间", "xiaoda":"尖"}


def read(args, name):
    url, sha = SOURCES[name]
    path = args.cache/name
    if args.fetch and not path.exists():
        args.cache.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen("https://raw.githubusercontent.com/"+url, timeout=120) as stream:
            data = stream.read()
        if hashlib.sha256(data).hexdigest() != sha:
            raise ValueError(name)
        path.write_bytes(data)
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != sha:
        raise ValueError(name)
    return data.decode("utf-8-sig").splitlines()


@lru_cache(None)
def names(part):
    if part in ALIASES:
        return ALIASES[part].split()
    py = "".join(lazy_pinyin(part))
    return [py] if re.fullmatch("[a-z]{1,8}", py) else []


def build(args):
    raw = args.lexicon.read_bytes()
    if hashlib.sha256(raw).hexdigest() != LEXICON:
        raise ValueError("lexicon")
    frequency = defaultdict(int)
    for s in raw.decode().splitlines():
        word, _, weight = s.split("\t")
        if len(word) == 1:
            frequency[word] += int(weight)
    tables = defaultdict(set)
    for row in read(args, "chaizi-jt.txt"):
        ch, *variants = row.strip().split("\t")
        if not re.fullmatch("[一-鿿]", ch):
            continue
        for spelling in variants:
            parts = spelling.split()
            if not 2 <= len(parts) <= 5:
                continue
            for combination in itertools.islice(itertools.product(*(names(x) for x in parts)), 20):
                code = "".join(combination)
                if 2 <= len(code) <= 40:
                    tables["c"+code].add(ch)
    pinned = {"c"+k:v for k,v in PIN.items()}
    for key, ch in pinned.items():
        tables[key].add(ch)
    for row in read(args, "order.tsv"):
        _, ch, _, _, primary, variant, _ = row.split("\t")
        if re.fullmatch("[一-鿿]", ch):
            for code in (primary, variant):
                if re.fullmatch("[1-5]{1,40}", code):
                    tables["s"+code.translate(HSPNZ)].add(ch)
    # Store prefix favourites separately so typing a stroke never scans an entire bucket.
    prefix = defaultdict(set)
    for key, chars in tables.items():
        if key[0]=="s":
            for i in range(2, min(len(key), 12)):
                prefix["p"+key[1:i]].update(chars)
    tables.update(prefix)
    output = []
    for key in sorted(tables):
        chars = sorted(tables[key], key=lambda c:(c!=pinned.get(key), -frequency[c], c))
        output.append(key+"\t"+"".join(chars[:12 if key[0]=="p" else 32])+"\n")
    data = "".join(output).encode("utf-8")
    args.out.write_bytes(data)
    print("characters", *(len(set().union(*(v for k,v in tables.items() if k[0]==p))) for p in "cs"),
          "rows",len(output),"bytes",len(data),hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--cache", type=Path, required=True)
    ap.add_argument("--fetch", action="store_true")
    ap.add_argument("--lexicon", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    build(ap.parse_args())
