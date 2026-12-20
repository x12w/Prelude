"""Reader-oriented notes, counts and examples derived from the exported tables."""

from collections import Counter
from common import HERE, read, require, write
from materials import VOCAB, STYLE, SETS, EVIDENCE, TRIAL
from evaluation import NAMES

LABELS = dict(
    full='全拼',
    initial='纯简拼',
    mixed='仅末字简拼',
    first='仅首字全拼',
    t9='九键全拼',
    t9_initial='九键简拼',
)
UNITS = ('对话首条', '紧邻后条', '过滤断点后')


def put(file, text):
    file.write_text(text.strip() + '\n', encoding='utf-8')


def split_line(group):
    return ' / '.join(str(group[k]) for k in ('train', 'dev', 'test'))


def patterns(out, s):
    counts = {
        (r['位置'], r['维度'], r['字面特征']): int(r['消息量']) for r in read(HERE / 'rhythm.tsv')
    }
    rows = []
    for g in UNITS:
        den = s['rhythm'][g]
        values = [
            s['short'][g],
            counts[g, '分句数', '1段'],
            counts[g, '尾标', '无尾标'],
            den - counts[g, '连写哈', '无连写哈'],
            counts[g, '同字三连', '有同字三连'],
        ]
        rows.append('| ' + ' | '.join([g, f'{den:,}', *(f'{v/den:.2%}' for v in values)]) + ' |')
    numer = Counter()
    base = Counter()
    small = {'1字', '2字', '3至4字'}
    for r in read(HERE / 'transition.tsv'):
        typ, before, after, num = r.values()
        key = typ, before
        test = (
            after in small
            if typ == '汉字数'
            else after != '无连写哈' if typ == '连写哈' else after == '含问号'
        )
        base[key] += int(num)
        if test:
            numer[key] += int(num)
    expect = {'汉字数': '后条至多四字', '连写哈': '后条有连写哈', '尾标': '后条尾标含问号'}
    write(
        out / EVIDENCE / '相邻消息按条件汇总.tsv',
        '维度 前条特征 观察项 后条符合次数 相邻总次数 占比',
        (
            (k[0], k[1], expect[k[0]], numer[k], base[k], format(numer[k] / base[k], '.3%'))
            for k in base
        ),
    )

    def rate(k, v):
        return f'{numer[k,v]/base[k,v]:.2%}'

    return '\n'.join(rows), rate


def guide(out, s):
    has_trial = 'model_cases' in s
    jump = (
        f'可从[常用短回复全拼查缺]({TRIAL}/查缺/常用短回复全拼查缺.tsv)挑出待补的写法，再读[模型回放报告]({TRIAL}/回放报告.md)。'
        if has_trial
        else ''
    )
    stats = s['sources']
    agg = s['aggregate']
    rows, rate = patterns(out, s)
    put(
        out / '使用说明.md',
        f"""
# 闻弦 · 中文对话词表与语言风格

2026 年 12 月 19 日整理，供中文输入法选词、预测和离线评测。共 **{s['forms']:,} 种写法**、{s['tag_rows']:,} 条用法标注，涵盖 {s['thematic_count']} 个主题、{s['intent_count']} 组主题与意图、{s['tone_count']} 种语体。{jump}

## 先挑哪张表

| 要解决的问题 | 先看这里 | 如何用 |
| --- | --- | --- |
| 短句打不出来 | [常用短回复]({VOCAB}/常用短回复.tsv)，{s['short_list']:,} 条 | 可独立、日常或轻松，至少 64 段训练对话有整条用例，先看完整输入 |
| 起句后接什么 | [常用开头]({VOCAB}/常用开头.tsv)，{s['starter_list']:,} 条 | 标为常作开头、至少 64 个训练行在分句首出现。像「我还以为」常要接下文 |
| 老语料缺了哪些说法 | [网聊补充]({VOCAB}/网聊补充.tsv)，{s['web_list']:,} 条 | 包含「何意味」「我没招了」等，需进一步辨别场景和时效 |
| 语气为什么不像聊天 | [句尾与语气词]({VOCAB}/句尾与语气词.tsv)，{s['end_list']:,} 条 | 观察「吧、啦、呢、嘛」和组合，含仅供分析的形式 |
| 取全量数据 | [中文对话常用词]({VOCAB}/中文对话常用词.tsv) · [对话词条 JSONL]({VOCAB}/对话词条.jsonl) | 每种写法一行，程序优先读 JSONL，保留一词多用和多种键序 |
| 查标签或读音 | [逐条用法]({VOCAB}/逐条用法.tsv) · [按主题统计]({VOCAB}/按主题统计.tsv) · [拼音与九键]({VOCAB}/拼音与九键.tsv) | 按写法联结。主表的合并字段不能按下标配对，具体对象和语气要看同一条用法 |

四张筛选表可重叠，每种写法在各表取一条符合条件的标注。网聊补充要求至少两个字符，语体为玩梗、游戏、吐槽、围观、打趣、简写或拟声，整条消息未达统计门槛或不在统计范围，并有标题用例或至少两个平台的字面记录。平台数受定向检索和限额影响，不代表流行度。

## 从「何意味」看语气与语序

同一张看不懂的图，发给不同的人可以有不同说法。下面是[五种写法]({STYLE}/同一情境的五种写法.tsv)里的一个自编例子。

| 平叙 | 随口 | 客气 | 熟人玩笑 | 自己分两条发 |
| --- | --- | --- | --- | --- |
| 这是什么意思？ | 这啥意思啊 | 请问这里表示什么？ | 这波何意味 | 这图 → 我没太看懂 |

- **求解释与接梗。** 朋友分享反常操作，能说「何意味」。第一次问同事图中某条线的含义，直接问「这条线代表什么」更清楚。公开例子可看[虎扑体育讨论](https://bbs.hupu.com/644022281.html)和 [TapTap 问卷讨论](https://www.taptap.cn/moment/827142711336239936)。字面写法在这份训练统计中未达 8 档，公开用例补上了这一类表达。
- **语序与接续。** 「这是何意味」「何意味这是」都可作为完整输入。已有「何意」时要单测「味」，已有「何意味这」才考虑「是」。[倒装用例](https://www.taptap.cn/moment/853995482756680427)与[词族表]({STYLE}/核心说法与变体.tsv)可一起看。另有「有何意义」和「有何意味」的意图区分。
- **确认与承诺。** 「嗯嗯」可以表示在听，「收到」表示知悉，「我来做」才承诺行动。「好的」「好吧」「好哒」在关系和语境变化后感受不同。可参照[用法对比研究](https://www.hanspub.org/journal/paperinformation?paperid=87163)及[有关“好哒”“好滴”的讨论](https://www.thepaper.cn/newsDetail_forward_25932840)。
- **标点与省略。** 保留「好」「好。」「好～」及「？」「？？？」等原样，不把符号个数直接转成情绪强度。[聊天标点讨论](https://www.v2ex.com/t/1190826)也展示了理解差异。字母 `hyw` 已上屏时可以是原样缩写，正在输入时还要保留「还以为、还有我、很意外」等候选。

[说法对照]({STYLE}/说法对照.tsv)有 {s['styles']} 组成对例子，[同一情境的五种写法]({STYLE}/同一情境的五种写法.jsonl)有 {s['registers']} 组，其中「本人连发」的两个气泡来自同一个人。另有 {s['families']} 个词族、{s['family_forms']} 种相关写法及 {s['aliases']} 条[原样写法与歧义]({STYLE}/原样写法与歧义.tsv)。语体标签描述表达习惯，不能据此推断用户年龄、性格、地域或真实态度。

## 续一个词，或只改一个尾字

- [常用开头的下一词]({EVIDENCE}/常用开头的下一词.tsv)有 {s['next_pairs']:,} 组，覆盖 {s['next_heads']} 个开头和 {s['next_tails']} 种后续词。每组都出现在至少 32 个已去重的训练行中。比如「我还以为」后接「你」「是」「我」，「要不」后接「你」「我」「就」。下一词受预设词表与分词方式限制，表中每一行只保留两个已知片段及档位。
- [短答末字对照]({STYLE}/短答末字对照.tsv)有 {s['short_roots']} 个短式和 {s['short_contrasts']} 对写法。短式和长式都在训练数据中有独立成句的记录。比如「到家了」和「到家了吗」区分告知与询问，「好」和「好吧」可能涉及让步。另有[末字语气用例]({STYLE}/末字语气用例.tsv)，可对比「你在哪呢」和「在家呢」里的同一个尾字。不能只按长短判断是否同义。

## 这批对话里有哪些书写习惯

从项目已有 LCCC-base 原始训练分区的 {agg['dialogues']:,} 段对话、{agg['messages']:,} 条消息中，按纯汉字和限定标点等条件保留 {agg['accepted']:,} 条。另在项目清洗过的 {agg['training_lines']:,} 个训练行上核对写法所在位置。两种视图来源相同。

| 位置 | 合格消息数 | ≤4 汉字 | 单分句 | 无尾标 | 含连写的哈 | 同字至少三连 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
{rows}

- 前条只有两个字时，后一条至多四个字的比例为 **{rate('汉字数','2字')}**。前条有 17 至 32 个字时为 **{rate('汉字数','17至32字')}**。可分别检查短答和较长解释的候选覆盖。
- 前条末尾连写「哈」时，后条也有连写「哈」的比例为 **{rate('连写哈','末尾连写哈')}**。前条没有连写「哈」时为 **{rate('连写哈','无连写哈')}**。可以单测叠字的保留与截断。详见[按条件汇总]({EVIDENCE}/相邻消息按条件汇总.tsv)。
- 这是特定训练数据过滤后的相关性。相邻消息未必来自不同人，无法辨别间隔。表情、字母、数字和许多符号被过滤，不能拿这些数估计今天所有聊天软件里的占比。

## 给预测模型的数据分成两种任务

| 任务 | 自编样本 | train / dev / test | 输入和可接受答案 |
| --- | ---: | ---: | --- |
| [本人续写]({SETS}/本人前文与续写.tsv) | {s['prefixes']} 个前文 | {split_line(s['suffix_split'])} | `left_context` 为本人已输入的 2 至 8 个汉字，`acceptable_suffixes` 列出 1 至 4 字的合理后缀，共 {s['suffixes']} 条 |
| [情境接话]({SETS}/接话及不宜优先的对照.tsv) | {s['dialogues']} 组情境 | {split_line(s['reply_split'])} | `other_message`、`interlocutor` 和 `situation` 共同限定场景，`alternatives` 的三个答法任选其一，共 {s['replies']:,} 条 |

只有本人输入可用时，先看[续写训练文件]({SETS}/续写/train.jsonl)。[接话样本]({SETS}/接话/train.jsonl)只适用于明确有对方消息与情境的离线任务，不预设输入法能读取聊天记录。保留 {s['prompts']} 条不同的对方发言，有些相同发言故意配不同关系或条件。不能把三个可选答案串成一段话。「不宜优先」仅在特定情境中成立，留在对照 TSV，不进入正例 JSONL。

两个任务各自按主题内整组场景分区，规范化后相同提示不跨区，完整续写结果也不跨区。每个子目录都含 `train.jsonl`、`dev.jsonl` 与 `test.jsonl`。分区只约束各任务内部，词表、两任务、原模型和试验选词间可能重合。这些是可复查的自编用例，不能替代独立的自然留出评测。另有 [{s['code_cases']} 条同码语境]({SETS}/同码不同语境.tsv)，可从 {s['keys']} 组输入码检查误抢首选。

## 读入和筛选

1. **证据。** 有训练统计和公开用例的写法 {stats['统计及网页']:,} 种，仅统计 {stats['仅统计']:,} 种，仅公开用例 {stats['仅网页']:,} 种，[整理补充]({VOCAB}/中文对话常用词.tsv) {stats['整理补充']:,} 种。任一统计达到 8 档就算有统计线索，可能只命中子串。整条消息达到门槛的共 {s['seen_message']:,} 种。可按[出现位置]({EVIDENCE}/写法出现位置.tsv)复核。0 表示少于 8，数值为档位下界。
2. **出处。** [公开用例索引]({EVIDENCE}/公开用例索引.tsv)含 {s['web_links']:,} 条对应记录，涉及 {s['web_urls']:,} 个公开网址、{len(s['platforms'])} 个来源分组和 {s['web_forms']:,} 种写法。记录字面出现位置，未汇入原帖或评论。标题、摘录、字面匹配都不能证明对应语气或频率。
3. **语体。** 先筛「日常」和「轻松」，再看「可独立」或「常作开头」。「限场景」留作可选风格测试。「仅分析」可用于研究倒装、重复、语气或符号，不要整列注入候选。
4. **键序。** {s['pinyin']:,} 种写法附普通话键序，含备读共 {s['key_rows']:,} 行。有 {s['reviewed']} 条[读音复核]({VOCAB}/读音复核.tsv)，其中 {s['revised']} 条调整首选。无声调，简拼取每音节首字母，九键按字母键位换算。仅有粤语或港台与闽南相关标签的写法、混合文字和符号不强加普通话键序。结构检查通过仅说明首选读音可用基础词典切分，不能保证出现或排名。
5. **模型。** 原口语表指本次基线 `spoken.bin`，共 {s['psr1_entries']:,} 条，和本词表有 {s['psr1_overlap']:,} 种交集。标为「未收」仍可能从基础词典、整句模型等其他路径出现。试验批次只用于离线比较。
6. **格式。** 所有文件用 UTF-8。TSV 按制表符切分，不解析引号。原样写法含 `+1`、`=_=`、`0.0` 等颜文字及表情。用表格工具查看时所有字段按文本导入，防止误转数字或公式。机器读取推荐 JSONL，每行是一条完整记录。用 `sha256sum -c SHA256SUMS` 可核验解压后的文件。

[统计口径和来源许可]({EVIDENCE}/统计口径.md) · [汇总与输入指纹](summary.json)

限本地研究和评测。上游社交对话的商用权限未明确。包内没有原始语料、模型二进制或上线配置。
""",
    )
    if has_trial:
        replay_report(out / TRIAL, s)


def replay_report(folder, s):
    details = {
        (r['组'], r['模式'], r['本人前文'], r['目标']): r
        for r in read(folder / '重点短语与同码语境.tsv')
    }

    def showcase(kind, mode, ctx, w):
        row = details[kind, mode, ctx, w]
        where = ctx or '空'
        return (
            '| '
            + ' | '.join([where, row['实际按键'] or '无', w, *(row[k] for k in NAMES.values())])
            + ' |'
        )

    examples = [showcase('重点短语', m, '', '何意味') for m in LABELS]
    examples.extend(showcase('重点短语', 'initial', '', w) for w in ('还以为', '还有我'))
    examples.extend(
        [
            showcase('同码语境', 'full', '我刚刚', '和一位'),
            showcase('同码语境', 'initial', '这边好像', '还有位'),
            showcase('重点接续', 'next', '何意', '味'),
            showcase('重点短语', 'full', '', '我没招了'),
        ]
    )
    example_rows = '\n'.join(examples)
    tables = []
    suffix = []
    missing = []
    for key, name in NAMES.items():
        old = s['old_coverage'][key]
        guard = s['context_stats'][key]
        other = s['outside'][key]
        general = s['inventory_all'][key]

        def count(k):
            return s[k][key][3]

        tables.append(
            f"| {name} | {s['evictions'].get(key,0)} | {count('compact_stats')} | "
            f"{count('pilot_stats')} | {count('all_pilot_stats'):,} | {count('two_stats')} | "
            f"{old[3]:,} | {old[4]} / {old[5]} | {old[7]} |"
        )
        suc = s['suffix_stats'][key]
        low = s['without_family'][key]
        suffix.append(f"| {name} | {suc[1]} | {suc[2]} | {suc[3]} | {suc[5]} | {low[3]} |")
        missing.append(
            f'| {name} | {general[3]:,} | {other[3]:,} | {other[4]} / {other[5]} | '
            f'{other[7]} | {guard[3]} | {guard[4]} / {guard[5]} | {guard[7]} |'
        )
    trials = '\n'.join(tables)
    matrix = '\n'.join(suffix)
    shifts = '\n'.join(missing)
    modes = '\n'.join(
        f'| {LABELS[k]} | {n:,} | {a:,} | {b:,} | {c:,} | {c/n:.2%} |'
        for k in LABELS
        for n, a, b, c in [s['coverage'][k]]
    )
    checks = details['重点短语', 'initial', '', '何意味']
    feedback = details['重点接续', 'next', '何意', '味']
    reply_cases = s['short_stats']['prediction'][0]
    two = s['two_stats']['prediction'][0]
    outside = s['outside']['prediction'][0]
    total = s['inventory_all']['prediction'][0]
    guards = s['context_stats']['prediction'][0]
    old = s['old_coverage']['prediction'][0]
    n_compact = s['compact_stats']['prediction'][0]
    n_small = s['pilot_stats']['prediction'][0]
    n_all = s['all_pilot_stats']['prediction'][0]
    n_fewer = s['without_family']['prediction'][0]
    psr = s['psr1_types']
    orig = s['psr1_hashes']['prediction']
    counts = {k: s['two_by_mode'][k]['brief'][3] for k in s['two_by_mode']}
    brief = list(read(folder / '查缺/两字短答按键对照.tsv'))
    top = Counter(row['短答'] for row in brief if row['模式'] == 'full')
    same = sum(
        r['原表前五'].split(' / ')[0] == r['短答前五'].split(' / ')[0]
        for r in brief
        if r['模式'] == 'full'
    )
    require(sum(top.values()) == two, 'two-character summary')
    put(
        folder / '回放报告.md',
        f"""
# 中文对话预测 · 离线回放

本次把项目的口语表在临时目录按原流程重建，确认字节一致后，分别添加一批写法重新拟合。只改变副本里的 `spoken.bin`，没有修改应用、默认词表、已安装模型或线上语言包。结果衡量这些指定写法能否出现，**不能换算成用户输入准确率或上线收益**。

## 最值得保留的三个测试

1. **整词与前文一起测。** 空前文时，加入「何意味」能解决全拼缺词。已有「我刚刚」时，`heyiwei` 的「和一位」也可能成立。「这边好像」之后的 `hyw` 还可能要「还有位」。建议把这几种前文固定进排序回归。
2. **整词和无键续写分开测。** 「何意味这是」可按完整拼音选取，但「何意」之后的首要补字目标是「味」。只添加基式和同时添加很多变体的结果有明显差别，见下表。倒装和语气尾先按完整输入评测。
3. **先查日常漏词。** [常用短回复全拼查缺](查缺/常用短回复全拼查缺.tsv)列出 {s['common_misses']} 个主读全拼没进前五的写法。短答试验用 {two} 个可编码的两字词，单独检查「午安、谢啦、好哇、醒了」等和原候选的并存情况。

## 「何意味」和同码词

数字为候选名次。**0 表示本次返回列表没有完整命中**，不等于无法分次输入。这里的「单词」仅加入「何意味」。「短答」单独加入两字词，其余各列的选词范围见下节。

| 本人前文 | 实际按键 | 目标 | 原表 | 单词 | 精简 | 小样 | 扩展 | 短答 |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
{example_rows}

- 空前文 `hyw` 原有前五为「{checks['原表前五']}」，单词试验变为「{checks['单词前五']}」。保留简拼多义，避免自动展开已经上屏的字母。
- 本人已输入「何意」时，单词试验前五为「{feedback['单词前五']}」，扩展试验为「{feedback['扩展前五']}」。短尾和长尾在竞争有限的位置。
- [重点短语与同码语境](重点短语与同码语境.tsv)保留逐次排名和前五，[同码语境退步](同码语境退步.tsv)单列丢失首选或前五的反例。预览中「〔2键〕」表示只消耗了两键。「〔略〕」表示该预览命中排除项。

## 增加写法的代价

原口语表共有 {s['psr1_entries']:,} 个位置，其中组合 {psr['组合']:,} 条，手写 daily {psr['daily']} 条、casual {psr['casual']} 条。各试验均从原表单独拟合，移出的都是组合条目。单词、精简、小样和扩展的目标词集合逐级包含，短答独立。每一列按同一批目标比较。

| 版本 | 新增及移出各几条 | 精简目标前五 / {n_compact} | 小样目标前五 / {n_small} | 全扩展前五 / {n_all:,} | 两字全拼前五 / {two} | 旧表前五 / {old:,} | 旧表进 / 出前五 | 旧表丢首选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
{trials}

「小样」从原表全拼弱项中挑选，精简组参考早期回放，删去部分会干扰短尾或其他候选的写法。扩展组包含小样与其余扩展写法。试验词是已知目标，且部分选择利用过本轮结果。不能把上表理解为独立测试集上的泛化提升。组间会重叠，数值不能相加。

- 只加入「何意味」也会腾出一个位置，本轮原表「考试嘛」的 `kaosm` 跌出前五。小样加入「不要辣」后，「不要啦」的全拼和九键全拼均丢失首选。详见[移出明细](模型移出词.tsv)和[旧词退步](旧词首选或前五退步.tsv)。
- 短答从可回放的 {reply_cases:,} 种常用短回复中筛出 {s['two_misses']} 个两字全拼缺口。先排除首选读音需额外核对的「嗯呐、嗯哪、嗯是、谢咯」，余下 {two} 个以 daily 组试验。全拼 {top['2']} 个排第二，{top['3']} 个排第三，{same} 次保留原第一候选的文字。九键全拼前五命中 {counts['t9']} 个，纯简拼 {counts['initial']} 个。详见[短答逐项对照](查缺/两字短答按键对照.tsv)。两字 daily 只新增整拼。如「噢噢」的全拼和简拼都是 oo，部分模式会复用同一组按键。九键 66 只有两键，未触发当前口语表通路。
- [试验选词记录](试验输入/选词记录.tsv)的「批次」表示首次归入的组。`单词.txt`、`精简.txt`、`小样.txt`、`扩展.txt` 和 `短答.txt` 是相互独立的附加输入，**请勿合并追加**。每行以 daily 或 casual 开始，沿用本项目训练格式。仅作试验材料。

## 整张词表和同码语境

每种主读、每种输入模式各算一个案例。「未参与」排除了所有 {s['targeted_terms']} 个拟添加词，所有版本用同一集合。它仍是从本次词表派生的检查组。「同码」把每个自编语境分别按字母和九键回放。前五总量相同时也可能有首选变化。

| 版本 | 主读总前五 / {total:,} | 未参与前五 / {outside:,} | 未参与进 / 出 | 未参与丢首选 | 同码前五 / {guards} | 同码进 / 出 | 同码丢首选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
{shifts}

[主读分组对照](查缺/主读分组对照.tsv) · [主读回退项](查缺/主读首选或前五退步.tsv) · [全词表各版本排名](查缺/全词表各版本排名.tsv) · [按原表分组](各组对照.tsv) · [分模式](各模式对照.tsv)

## 本人前文续写

给出本人已输入的上下文，不传对方消息，不新增按键。前文命中按最靠前的任一合理后缀计一次，逐尾命中则每个后缀单独计。「去掉接梗」剔除 {s['prefixes']-n_fewer} 个专为「何意」词族编写的前文，仍保留「有何意」等其他意图。

| 版本 | 前文第一 / {s['prefixes']} | 前文前三 | 前文前五 | 逐尾前五 / {s['suffixes']} | 去掉接梗后的前文前五 / {n_fewer} |
| --- | ---: | ---: | ---: | ---: | ---: |
{matrix}

这里合并了自编任务各分区，目的在于检查覆盖与定位误差。没有用对话接话样本去模拟输入法访问聊天记录。[逐条续写](逐条续写.tsv)和[分主题续写](分主题续写.tsv)保留明细。

## 训练中常见的下一词

这部分与上面的自编后缀分开计数。取项目清洗训练行中的分句开头及紧邻的一个分词单位。对每个开头，取有记录的下一词中支持档位最高的一组。{s['next_ties']} 个开头出现并列，任一并列目标命中即可。这里看的是已见过的训练搭配，不能用来判断泛化。

原表在 {s['next_heads']} 个开头中有 {s['next_highest']['prediction'][1]} 个首选命中、{s['next_highest']['prediction'][3]} 个前五命中。各方案的最高档前五覆盖相同。[原表未进前五的 {s['next_misses']} 个开头](查缺/开头接词最高档未进前五.tsv)中，有 {s['next_alt_length']} 个能在原表前五里找到更长或更短的同前缀写法。「我们」后有「都是」但「都」排第八，「你要」后有「不」但「不要」排第六。长短目标均值得检查，不能自动判为错误或等价。

[按开头查看最高档](查缺/开头接词最高档.tsv) · [全部接词排名](查缺/训练开头接词逐项.tsv) · [评测输入](回放输入/训练开头接词.tsv)

## 基线覆盖与复核

[主读排名](查缺/各写法排名.tsv)覆盖 {s['probed']:,} 种写法。只测有普通话键序的 2 至 12 字写法，排除同字三连和仅分析项。两字的两种混拼相同，只算一次。备读仅在对应模式字母串有变化时另测。主读与备读合计 {s['inventory_cases']:,} 个标注案例。无结果同样计入分母。

| 主读模式 | 案例数 | 第一 | 前三 | 前五 | 前五占比 |
| --- | ---: | ---: | ---: | ---: | ---: |
{modes}

- 回放使用项目 JVM 引擎、默认聊天偏好、空个人历史，不加载兴趣词库。每次重设本人前文。输入走 `query(code, false)` 后的延迟重排，续写用 `predictNext(12)`。只有文字完全相同且消耗全部按键才计为命中。相同按键的不同目标、读音和模式属于不同检查条件，不能当作独立用户。
- [回放输入](回放输入/词表检查.tsv)、[口语表对照](回放输入/口语表对照.tsv)及[本人续写](回放输入/本人续写.tsv)是无表头五列文件，依次为分组、模式、本人前文、字母键串、目标。`t9` 与 `t9_initial` 的输入列仍为字母，由项目评测程序换成数字。`next` 的按键为空。
- 口语表对照每版有 {s['model_cases']:,} 个案例，含旧表、试验目标、同码词、重点例和项目自测。各表的「新进」「跌出」均逐项对比原表。「原有」组只覆盖口语表词目，不包括所有基础词典词。
- [项目自带评测器复核](回放输入/项目评测器复核.tsv)对每个版本另跑 {s['crosscheck']:,} 条，包含所有专门例、全部后缀、两字目标及固定步长抽样。按前五名次对齐，前五之外都归 0。引擎和数据相同，这项检查只核实评测实现。
- 基线 `spoken.bin` 的 SHA-256 为 `{orig}`。详见[项目文件指纹](回放输入/基线文件指纹.tsv)与[版本汇总](../summary.json)。这是 2026 年 12 月 19 日的本地快照。其他设备、参数、历史记录及后续版本的排名可能不同。
""",
    )
