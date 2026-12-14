#!/usr/bin/env python3
"""Build the small, replaceable reading/continuation index. No definitions, examples or translations."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import struct
import urllib.parse
import urllib.request

from opencc import OpenCC
from pypinyin import lazy_pinyin
from pypinyin.contrib.tone_convert import to_normal

ROOT = Path(__file__).resolve().parents[1]
POETRY = "chinese-poetry/chinese-poetry/b8594f81a89752241442f2ce267d6f66f96704ee/"
DICT = "mapull/chinese-dictionary/e804ada333b68afddfdccbe8dcc938a72da157a7/"
SOURCES = {
    "idiom": (DICT+"idiom/idiom.json", "54f0cefb5b7d3ea9a3b357bcd7d53877f5a4c11d1c68ff1790f831800c000ace"),
    "tang": (POETRY+"全唐诗/唐诗三百首.json", "d77a145f7470da2ed2f79515944563c062ffc43fceda07f195a36ead66b7e5c7"),
    "song": (POETRY+"宋词/宋词三百首.json", "ca5d74f7fdb9d5a6acc22a7c8b4395228cad4bb8be53df44c19ba83ab6983b20"),
    "shijing": (POETRY+"诗经/shijing.json", "3c7ca54d59424542ada99adfcc85420287fbbd5c8a511e9baf705cb2b04051e7"),
    "lunyu": (POETRY+"论语/lunyu.json", "bc336a3839706377892719db44c48a09794a493190535a42bf1c7d4c4233e96c"),
}
LEXICON = "bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c"
COMMON = set("""
画蛇添足 亡羊补牢 守株待兔 叶公好龙 井底之蛙 一鸣惊人 一心一意 一见钟情 一举两得 一丝不苟
一帆风顺 一马当先 一石二鸟 一诺千金 一鼓作气 一日千里 一针见血 一言九鼎 一蹴而就 一目了然
一模一样 一如既往 一无所有 一往无前 一往情深 一言为定 一言难尽 一视同仁 一箭双雕 一塌糊涂
掩耳盗铃 画龙点睛 杯弓蛇影 狐假虎威 自相矛盾 刻舟求剑 滥竽充数 买椟还珠 拔苗助长 揠苗助长
杞人忧天 塞翁失马 井井有条 坐井观天 朝三暮四 对牛弹琴 闻鸡起舞 盲人摸象 指鹿为马
惊弓之鸟 南辕北辙 愚公移山 精卫填海 夸父逐日 破釜沉舟 望梅止渴 卧薪尝胆 四面楚歌 三顾茅庐
草船借箭 胸有成竹 三心二意 走马观花 鹬蚌相争 东施效颦 负荆请罪 完璧归赵 纸上谈兵 风声鹤唳
望洋兴叹 囫囵吞枣 半途而废 感同身受 悬梁刺股 凿壁偷光 退避三舍 水滴石穿 水到渠成 海阔天空
百发百中 百折不挠 百花齐放 百里挑一 大器晚成 大公无私 大智若愚 大惊小怪 大快人心 大同小异
千军万马 千言万语 千山万水 千变万化 万紫千红 五颜六色 五光十色 五花八门 九牛一毛 十全十美
七上八下 八仙过海 四通八达 三思而行 三言两语 三生有幸 九死一生 孜孜不倦 欣欣向荣 比比皆是
心想事成 万事如意 新年快乐 恭喜发财 万事大吉 马到成功 龙马精神 龙飞凤舞 龙腾虎跃 生龙活虎
风和日丽 春暖花开 春华秋实 春风得意 风雨无阻 风雨同舟 风吹草动 冰天雪地 秋高气爽 鸟语花香
山清水秀 山高水长 高山流水 天长地久 海枯石烂 海纳百川 无与伦比 无可奈何 无忧无虑 无能为力
自强不息 厚德载物 锲而不舍 坚持不懈 持之以恒 全力以赴 脚踏实地 再接再厉 事半功倍 事倍功半
顺其自然 随遇而安 自由自在 自言自语 名副其实 不可思议 不约而同 不知不觉 不以为然 不言而喻
不忘初心 不负众望 不耻下问 如鱼得水 如虎添翼 迫不及待 豁然开朗 恍然大悟 美不胜收 美轮美奂
喜出望外 喜上眉梢 兴高采烈 欢天喜地 和蔼可亲 垂头丧气 忐忑不安 心旷神怡 心有余悸 心照不宣
目瞪口呆 耳目一新 眼花缭乱 眉开眼笑 眉飞色舞 津津有味 异口同声 满载而归 精益求精 专心致志
半信半疑 见义勇为 见微知著 小心翼翼 聚精会神 聚少离多 形影不离 转瞬即逝 乘风破浪 任重道远
当机立断 豁然开朗 惊天动地 天经地义 天衣无缝 天涯海角 天南地北 天道酬勤 前程似锦 出类拔萃
出人意料 相得益彰 相辅相成 相濡以沫 恰到好处 叹为观止 莫名其妙 流连忘返 草木皆兵 惊涛骇浪
爱不释手 安居乐业 安然无恙 别出心裁 触类旁通 此起彼伏 得不偿失 独一无二 翻天覆地 肝胆相照
刻骨铭心 乱七八糟 柳暗花明 锦上添花 雪中送炭 破镜重圆 青梅竹马 青出于蓝 人山人海 人来人往
实事求是 时光荏苒 熟能生巧 随心所欲 望子成龙 温故知新 心灵手巧 言而有信 意想不到 有条不紊
源远流长 争先恐后 志同道合 众志成城 自知之明 谈笑风生 水落石出 息息相关 得心应手 弄巧成拙
矢志不渝 博大精深 守望相助 调虎离山 乐极生悲 长风破浪 落英缤纷 饮水思源 朝花夕拾 乐不思蜀
振聋发聩 相见恨晚 期期艾艾 不胜枚举 参差不齐 曾经沧海 朝朝暮暮 重见天日 藏龙卧虎
""".split())
# Character-to-syllable exceptions checked in context. Keep accepted alternatives.
READINGS = {
    "梦游天姥吟留别": "meng you tian mu yin liu bie", "越人语天姥": "yue ren yu tian mu",
    "马作的卢飞快": "ma zuo di lu fei kuai", "了却君王天下事": "liao que jun wang tian xia shi",
    "一曲新词酒一杯": "yi qu xin ci jiu yi bei", "一去三十年": "yi qu san shi nian",
    "湖光秋月两相和": "hu guang qiu yue liang xiang he", "风正一帆悬": "feng zheng yi fan xuan",
    "八月秋高风怒号": "ba yue qiu gao feng nu hao", "卷我屋上三重茅": "juan wo wu shang san chong mao",
    "安得广厦千万间": "an de guang sha qian wan jian", "轻解罗裳": "qing jie luo chang",
    "醉里挑灯看剑": "zui li tiao deng kan jian", "不亦说乎": "bu yi yue hu", "是知也": "shi zhi ye", "君子好逑": "jun zi hao qiu",
    "一行白鹭上青天": "yi hang bai lu shang qing tian", "千里江陵一日还": "qian li jiang ling yi ri huan",
    "轻舟已过万重山": "qing zhou yi guo wan chong shan", "万里长征人未还": "wan li chang zheng ren wei huan",
    "江枫渔火对愁眠": "jiang feng yu huo dui chou mian", "朝辞白帝彩云间": "zhao ci bai di cai yun jian",
    "朝如青丝暮成雪": "zhao ru qing si mu cheng xue", "明月何时照我还": "ming yue he shi zhao wo huan",
    "钟山只隔数重山": "zhong shan zhi ge shu chong shan", "会当凌绝顶": "hui dang ling jue ding",
    "少小离家老大回": "shao xiao li jia lao da hui", "乡音无改鬓毛衰": "xiang yin wu gai bin mao cui",
    "花重锦官城": "hua zhong jin guan cheng", "飞鸟相与还": "fei niao xiang yu huan",
    "长风破浪会有时": "chang feng po lang hui you shi", "又岂在朝朝暮暮": "you qi zai zhao zhao mu mu",
    "两岸猿声啼不住": "liang an yuan sheng ti bu zhu", "白头搔更短": "bai tou sao geng duan",
    "不教胡马度阴山": "bu jiao hu ma du yin shan", "北冥有鱼": "bei ming you yu",
    "谁知盘中餐": "shui zhi pan zhong can", "远上寒山石径斜": "yuan shang han shan shi jing xie",
    "人生得意须尽欢": "ren sheng de yi xu jin huan", "十年树木": "shi nian shu mu",
    "秋水共长天一色": "qiu shui gong chang tian yi se", "予独爱莲之出淤泥而不染": "yu du ai lian zhi chu yu ni er bu ran",
    "择其善者而从之": "ze qi shan zhe er cong zhi", "先天下之忧而忧": "xian tian xia zhi you er you",
    "后天下之乐而乐": "hou tian xia zhi le er le", "江船火独明": "jiang chuan huo du ming",
    "江山如画": "jiang shan ru hua", "怒发冲冠": "nu fa chong guan", "子曰": "zi yue",
    "叶公好龙": "ye gong hao long", "一模一样": "yi mu yi yang", "买椟还珠": "mai du huan zhu",
    "参差不齐": "cen ci bu qi", "朝三暮四": "zhao san mu si", "会于会稽山阴之兰亭": "hui yu kuai ji shan yin zhi lan ting",
}
ALTERNATE = {
    "不亦说乎": ["bu yi shuo hu"], "乡音无改鬓毛衰": ["xiang yin wu gai bin mao shuai"],
    "谁知盘中餐": ["shei zhi pan zhong can"], "远上寒山石径斜": ["yuan shang han shan shi jing xia"],
    "叶公好龙": ["she gong hao long"], "荷叶罗裙一色裁": ["he ye luo qun yi se cai"],
}


def load(name, args):
    url, sha = SOURCES[name]
    path = args.cache / (name+".json")
    if not path.exists() and args.fetch:
        path.parent.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen("https://raw.githubusercontent.com/"+urllib.parse.quote(url), timeout=120) as stream:
            data = stream.read()
        if hashlib.sha256(data).hexdigest() != sha:
            raise ValueError(name)
        path.write_bytes(data)
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != sha:
        raise ValueError(name)
    return json.loads(data)


def build(args):
    lexicon = args.lexicon.read_bytes()
    if hashlib.sha256(lexicon).hexdigest() != LEXICON:
        raise ValueError("lexicon")
    frequencies = Counter()
    for line in lexicon.decode().splitlines():
        word, _, weight = line.split("\t")
        frequencies[word] += int(weight)
    java = (ROOT/"android/src/com/shurufa/ime/WordPack.java").read_text(encoding="utf-8")
    inventory = java.split("SYLLABLES = new", 1)[1].split(').split(" ")', 1)[0]
    syllables = set("".join(re.findall(r'"([a-z ]+)"', inventory)).split())
    if not {"a", "ai", "zuo", "zhuang"} <= syllables or len(syllables) < 390:
        raise ValueError("incompatible Android syllable inventory")
    converter = OpenCC("t2s")
    entries = {}

    def add(text, kind, priority, following="", reading=None):
        if not re.fullmatch("[一-鿿]{2,16}", text):
            return
        best = READINGS.get(text, reading)
        if best is None or len(best.split()) != len(text) or set(best.split()) - syllables:
            best = " ".join(lazy_pinyin(text))
        for i, py in enumerate([best]+ALTERNATE.get(text, [])):
            if len(py.split()) != len(text) or set(py.split()) - syllables:
                continue
            key = (kind, text, py)
            value = (priority-i, following)
            if key not in entries:
                entries[key] = value
            else:
                rank, link = entries[key]
                # A popular excerpt may end in the middle of a longer source.
                # A missing continuation must not erase an attested one.
                if not link or priority-i > rank and following:
                    link = following
                entries[key] = max(rank,priority-i), link

    known = set()
    for row in load("idiom", args):
        word = row["word"]
        if len(word) != 4:
            continue
        known.add(word)
        reading = " ".join(to_normal(x.lower()) for x in row.get("pinyin", "").split())
        score = 92 if word in COMMON else min(78, 45+frequencies[word].bit_length()*3) if word in frequencies else 18
        add(word, 0, score, reading=reading)
    for word in sorted(COMMON-known):
        add(word, 0, 87)

    def excerpt(clauses, priority, title=""):
        # Invalid/unknown clauses break the chain. Never connect two different works.
        for i, line in enumerate(clauses):
            add(line, 1, priority, clauses[i+1] if i+1 < len(clauses) else "")
        if title and title != "-" and clauses:
            add(title, 2, priority, clauses[0])

    for name, priority in [("tang", 64), ("song", 52), ("shijing", 50), ("lunyu", 58)]:
        works = load(name, args)

        def work_title(work):
            title = converter.convert(work.get("title", "")).strip()
            return title.split()[-1] if name == "tang" and title else title

        titles = Counter(map(work_title, works))
        for work in works:
            paragraphs = work.get("paragraphs", work.get("content"))
            clauses = []
            for paragraph in paragraphs:
                line = converter.convert(paragraph).replace("牀", "床")
                line = re.sub("[“”‘’「」『』\\s]", "", line)
                current = [x for x in re.split("[，。？！；：、,.!?:;]+", line) if x]
                if name == "lunyu":
                    excerpt(current, priority)
                else:
                    clauses.extend(current)
            if clauses:
                # Rhythmic labels are sometimes shared by many unrelated songs.
                # Only index individually named works, never attach an arbitrary
                # poem to a tune. Remove category prefixes in titles from 唐诗.
                title = work_title(work)
                excerpt(clauses, priority, title if titles[title] == 1 else "")
    for row in Path(__file__).with_name("classic_examples.txt").read_text(encoding="utf-8").splitlines():
        if row and not row.startswith("#"):
            title, *clauses = row.split()
            excerpt(clauses, 99, title)

    rows = sorted(entries.items(), key=lambda x:(-x[1][0], x[0]))
    index = {}
    for i, ((kind, text, _), _) in enumerate(rows):
        if kind == 1:
            index.setdefault(text, i)
    vocabulary = sorted({s for ((_, _, py), _) in rows for s in py.split()})
    ids = {s:i for i, s in enumerate(vocabulary)}
    data = bytearray(b"PCL1" + struct.pack(">IH", len(rows), len(ids)))
    for s in vocabulary:
        data.extend(bytes([len(s)]) + s.encode("ascii"))
    counts = Counter()
    for i, ((kind, text, py), (priority, nxt)) in enumerate(rows):
        target = index.get(nxt, -1)
        if target == i or nxt == text:
            target = -1
        data.extend(struct.pack(">BBBi", kind, priority, len(text), target))
        for ch, syl in zip(text, py.split()):
            data.extend(struct.pack(">HH", ord(ch), ids[syl]))
        counts[("idioms", "clauses", "titles")[kind]] += 1
        counts["links"] += int(target >= 0)
    args.out.write_bytes(data)
    print(dict(counts), "syllables", len(ids), "bytes", len(data), hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--cache", required=True, type=Path)
    p.add_argument("--lexicon", required=True, type=Path)
    p.add_argument("--out", required=True, type=Path)
    p.add_argument("--fetch", action="store_true")
    build(p.parse_args())
