"""Build traceable lexical, style and two different prediction datasets."""

from collections import Counter, defaultdict
from hashlib import sha256
import json
import re
import unicodedata
from urllib.parse import urlsplit

from aggregate import LABELS, KINDS, key_hash
from common import BLOCK, CHANT, HAN, HERE, read, require, write
from phonetic import NINE, codes, normalized, segmentable
from replay import brief_rows, pilot_rows

VOCAB = '01-对话词表'
STYLE = '02-语言风格'
SETS = '03-预测样本'
EVIDENCE = '04-统计与出处'
TRIAL = '05-模型回放'
SPLITS = ('train', 'dev', 'test')
TAGS = '主题 意图 位置 适用 语体 对象 语气 提示'.split()
RANGES = ('日常', '轻松', '限场景', '仅分析')


def lines(path, records):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('w', encoding='utf-8', newline='\n') as f:
        for item in records:
            print(json.dumps(item, ensure_ascii=False, separators=(',', ':')), file=f)


def table(name, header):
    rows = list(read(HERE / (name + '.tsv'), header))
    require(rows and len({tuple(x.values()) for x in rows}) == len(rows), 'empty or duplicate ' + name)
    for i, x in enumerate(rows, 2):
        for field in x.values():
            require(
                field
                and field == field.strip()
                and unicodedata.is_normalized('NFC', field)
                and not BLOCK.search(field)
                and not re.search(r'[\x00-\x1f]', field),
                f'{name}:{i} invalid text',
            )
    return rows


def copy_table(folder, name, rows):
    write(folder / (name + '.tsv'), list(rows[0]), (x.values() for x in rows))


def split_by_scene(rows, key):
    """Whole scene blocks only. Keep identical prompts together, including punctuation variants."""
    scenes = defaultdict(dict)
    prompts = {}
    for r in rows:
        theme, scene = r['主题'], r['场景']
        normalized_key = ''.join(
            c for c in unicodedata.normalize('NFKC', r[key]).casefold() if c.isalnum()
        )
        normalized_key = normalized_key or r[key]
        require(
            prompts.setdefault(normalized_key, (theme, scene)) == (theme, scene),
            'move identical prompt into one scene ' + r[key],
        )
        scenes[theme].setdefault(scene, 0)
        scenes[theme][scene] += 1
    assignments = {}
    for theme, sizes in sorted(scenes.items()):
        n = len(sizes)
        require(n >= 3, 'need three scenes for topic ' + theme)
        target = sum(sizes.values()) * 0.15
        remaining = set(sizes)
        for split in ('dev', 'test'):
            # Use scene sizes only, never candidate ranks or model predictions.
            held = set()
            while len(remaining) > (2 if split == 'dev' else 1):
                total = sum(sizes[k] for k in held)
                closest = min(
                    remaining,
                    key=lambda k: (
                        abs(total + sizes[k] - target),
                        sha256((key + '|' + theme + '|' + split + '|' + k).encode()).digest(),
                    ),
                )
                if held and abs(total + sizes[closest] - target) >= abs(total - target):
                    break
                remaining.remove(closest)
                held.add(closest)
                assignments[theme, closest] = split
        for scene in remaining:
            assignments[theme, scene] = 'train'
    return [assignments[x['主题'], x['场景']] for x in rows]


def split_files(folder, kind, data):
    sizes = {}
    for split in SPLITS:
        selected = [x for x in data if x['split'] == split]
        require(selected, 'empty ' + kind + ' ' + split)
        sizes[split] = len(selected)
        lines(folder / kind / (split + '.jsonl'), selected)
    return sizes


def writing(out, info, forms, py):
    s = out / STYLE
    a = table('aliases', '主题 原样 释读 环境 歧义与限制')
    aliases = {}
    for item in a:
        for w in item['原样'].split():
            require(w in forms and w not in aliases, 'invalid alias ' + w)
            aliases[w] = item
    write(
        s / '原样写法与歧义.tsv',
        '原样 主题 释读 环境 歧义与限制',
        ((w, x['主题'], x['释读'], x['环境'], x['歧义与限制']) for w, x in aliases.items()),
    )
    families = table('families', '词族 变化 处理 写法 提示')
    by_form = defaultdict(list)
    for x in families:
        require(x['词族'] in forms, 'missing family root ' + x['词族'])
        for w in x['写法'].split():
            require(w in forms and x not in by_form[w], 'missing family spelling ' + w)
            by_form[w].append(x)
    write(
        s / '核心说法与变体.tsv',
        '写法 词族 变化 处理 提示',
        (
            (w, x['词族'], x['变化'], x['处理'], x['提示'])
            for w, labels in by_form.items()
            for x in labels
        ),
    )
    styles = table('styles', '主题 比较 左式 右式 左侧用法 右侧用法 共同要点 建议')
    require(all(x['左式'] != x['右式'] for x in styles), 'style pair')
    copy_table(s, '说法对照', styles)
    reg = table('register', '主题 意图 情境 平叙 随口 客气 熟人玩笑 连发一 连发二 限制')
    require(
        all(len({x[k] for k in ('平叙', '随口', '客气', '熟人玩笑')}) == 4 for x in reg), 'style repeat'
    )
    copy_table(s, '同一情境的五种写法', reg)
    lines(
        s / '同一情境的五种写法.jsonl',
        (
            dict(
                id=f'R{i:03}',
                topic=x['主题'],
                intent=x['意图'],
                situation=x['情境'],
                options={
                    **{k: [x[k]] for k in ('平叙', '随口', '客气', '熟人玩笑')},
                    '本人连发': [x['连发一'], x['连发二']],
                },
                note=x['限制'],
            )
            for i, x in enumerate(reg, 1)
        ),
    )
    info.update(
        aliases=len(aliases),
        families=len({x['词族'] for x in families}),
        family_forms=len(by_form),
        styles=len(styles),
        registers=len(reg),
    )
    return aliases, by_form


def authored(out, info, py):
    parts = out / SETS
    turn = table('dialogues', '主题 场景 关系 情境 对方发言 可选一 可选二 可选三 提示 不宜优先 原因')
    part = split_by_scene(turn, '对方发言')
    data = []
    for i, (r, which) in enumerate(zip(turn, part, strict=True), 1):
        answers = [r[k] for k in ('可选一', '可选二', '可选三')]
        require(len(set(answers + [r['不宜优先']])) == 4, 'duplicate response ' + str(i))
        data.append(
            dict(
                id=f'D{i:04}',
                split=which,
                topic=r['主题'],
                scene=r['场景'],
                interlocutor=r['关系'],
                situation=r['情境'],
                other_message=r['对方发言'],
                alternatives=answers,
            )
        )
    info['reply_split'] = split_files(parts, '接话', data)
    write(
        parts / '接话及不宜优先的对照.tsv',
        '编号 分区 主题 场景 对方关系 情境 对方发言 可选一 可选二 可选三 提示 不宜优先 原因',
        ((q['id'], q['split'], *r.values()) for q, r in zip(data, turn, strict=True)),
    )
    cont = table('continuations', '主题 场景 本人前文 续写 备注')
    part = split_by_scene(cont, '本人前文')
    cont_items = []
    seen = set()
    complete = {}
    for i, (r, which) in enumerate(zip(cont, part, strict=True), 1):
        ctx = r['本人前文']
        words = r['续写'].split()
        require(
            HAN.fullmatch(ctx)
            and 2 <= len(ctx) <= 8
            and ctx not in seen
            and all(HAN.fullmatch(t) and 1 <= len(t) <= 4 for t in words)
            and words
            and len(set(words)) == len(words),
            'continuation ' + ctx,
        )
        seen.add(ctx)
        for w in words:
            require(
                complete.setdefault(ctx + w, which) == which,
                'full continuation crosses partitions ' + ctx + w,
            )
        cont_items.append(
            dict(
                id=f'C{i:04}',
                split=which,
                topic=r['主题'],
                scene=r['场景'],
                left_context=ctx,
                acceptable_suffixes=words,
            )
        )
    info['suffix_split'] = split_files(parts, '续写', cont_items)
    write(
        parts / '本人前文与续写.tsv',
        '编号 分区 主题 场景 本人前文 可接受续写 备注',
        ((q['id'], q['split'], *r.values()) for q, r in zip(cont_items, cont, strict=True)),
    )
    homophones = table('homophones', '主题 模式 输入码 本人前文 目标 读音 判断依据')
    keys = defaultdict(set)
    for r in homophones:
        mode, word, k = r['模式'], r['目标'], r['输入码']
        require(
            mode in ('initial', 'full')
            and codes(r['读音'])[mode] == k
            and len(r['读音'].split()) == len(word)
            and HAN.fullmatch(r['本人前文']),
            'invalid code ' + k + ' ' + word,
        )
        if word in py:
            require(r['读音'] in py[word][0], 'unexpected homophone reading ' + word)
        keys[k].add(word)
    require(all(len(s) >= 2 for s in keys.values()), 'single word collision group')
    copy_table(parts, '同码不同语境', homophones)
    info.update(
        dialogues=len(data),
        topics=len({r['主题'] for r in turn}),
        scenes=len({(r['主题'], r['场景']) for r in turn}),
        prompts=len({r['对方发言'] for r in turn}),
        replies=3 * len(data),
        suffixes=sum(len(x['acceptable_suffixes']) for x in cont_items),
        prefixes=len(cont),
        code_cases=len(homophones),
        keys=len(keys),
    )


def is_bin(n, low):
    return n >= low and n & (n - 1) == 0


def aggregates(out, info, forms, py):
    path = out / EVIDENCE
    sample = json.loads((HERE / 'sample.json').read_text(encoding='utf-8'))
    keys = sorted(w for w in forms if HAN.fullmatch(w))
    require(
        len(keys) == sample['terms'] and key_hash(keys) == sample['keys'], 'refresh corpus statistics'
    )
    closed = set(keys)
    counts = table('counts', '写法 ' + LABELS)
    require([x['写法'] for x in counts] == keys, 'count order')
    byword = {}
    for x in counts:
        vs = {k: int(x[k]) for k in LABELS.split()}
        require(all(not n or is_bin(n, 8) for n in vs.values()), 'unexpected count interval')
        total, bound, first, last, clause, msg, start, end = vs.values()
        require(
            total >= bound >= clause
            and total >= first >= clause
            and total >= last >= clause
            and msg <= min(start, end),
            'inconsistent counts ' + x['写法'],
        )
        byword[x['写法']] = vs
    copy_table(path, '写法出现位置', counts)
    adj = table('adjacent', '来源 前段 后段 对话数下界')
    require(
        all(
            x['来源'] in KINDS
            and x['前段'] in closed
            and x['后段'] in closed
            and is_bin(int(x['对话数下界']), 16)
            for x in adj
        ),
        'invalid adjacency',
    )
    copy_table(path, '相邻片段', adj)
    marks = table('marks', '写法 尾标 对话数下界')
    require(
        all(
            is_bin(int(x['对话数下界']), 16) and int(x['对话数下界']) <= byword[x['写法']]['整条消息']
            for x in marks
        ),
        'invalid punctuation support',
    )
    copy_table(path, '整句尾标', marks)
    rhythm = table('rhythm', '位置 维度 字面特征 消息量 位置总量')
    totals = Counter()
    at = {}
    short = Counter()
    for x in rhythm:
        group, total, n = x['位置'], int(x['位置总量']), int(x['消息量'])
        require(at.setdefault(group, total) == total and 0 < n <= total, 'position sizes')
        totals[group, x['维度']] += n
        if x['维度'] == '汉字数' and x['字面特征'] in ('1字', '2字', '3至4字'):
            short[group] += n
    require(
        sum(at.values()) == sample['accepted']
        and len(totals) == 18
        and all(n == at[k] for (k, _), n in totals.items()),
        'unbalanced style histogram',
    )
    write(
        path / '消息长度与书写习惯.tsv',
        list(rhythm[0]) + ['位置内占比'],
        ((*r.values(), format(int(r['消息量']) / int(r['位置总量']), '.3%')) for r in rhythm),
    )
    pairs = table('transition', '维度 前条特征 后条特征 相邻次数')
    totals = Counter()
    marginal = Counter()
    for r in pairs:
        totals[r['维度']] += int(r['相邻次数'])
        marginal[r['维度'], r['后条特征']] += int(r['相邻次数'])
    require(len(totals) == 3 and set(totals.values()) == {at['紧邻后条']}, 'transition sizes')
    for r in rhythm:
        if r['位置'] == '紧邻后条' and r['维度'] in totals:
            require(int(r['消息量']) == marginal[r['维度'], r['字面特征']], 'transition mismatch')
    copy_table(path, '相邻消息书写特征', pairs)
    cond = table('conditioned', '前条维度 前条特征 后条整句 对话数下界 前条适用对话数下界')
    for r in cond:
        num, den = int(r['对话数下界']), int(r['前条适用对话数下界'])
        require(
            is_bin(num, 64)
            and is_bin(den, 64)
            and den >= num
            and num <= byword[r['后条整句']]['整条消息'],
            'invalid condition',
        )
    copy_table(path, '前条末尾与后条短句', cond)
    web = table('evidence', '写法 位置 词界 平台 网址')
    seen = set()
    cost = Counter()
    sites = defaultdict(list)
    for r in web:
        w, url = r['写法'], r['网址']
        parts = urlsplit(url)
        require(
            w in forms
            and (w, url) not in seen
            and parts.scheme in ('http', 'https')
            and parts.netloc
            and not parts.username
            and not parts.fragment
            and (
                not parts.query
                or (parts.hostname == 'www.hanspub.org' and re.fullmatch(r'paperid=\d+', parts.query))
            )
            and r['位置'] in ('标题', '检索摘录', '合集条目')
            and r['词界'] in ('两侧有界', '单侧有界', '连续字串'),
            'invalid web pointer ' + w,
        )
        seen.add((w, url))
        cost[url] += len(w)
        require(r['平台'] not in sites[w], 'duplicate platform for ' + w)
        sites[w].append(r['平台'])
    require(max(cost.values()) <= 20, 'citation size')
    copy_table(path, '公开用例索引', web)
    info.update(
        aggregate=sample,
        adjacent=dict(Counter(r['来源'] for r in adj)),
        marks=len(marks),
        rhythm=at,
        short=dict(short),
        conditions=len(cond),
        transitions=len(pairs),
        web_forms=len(sites),
        web_urls=len(cost),
        web_links=len(web),
        web_types=dict(Counter(r['位置'] for r in web)),
        platforms=dict(Counter(r['平台'] for r in web)),
    )
    return byword, sites


def usage_bucket(tags):
    slots = {r['位置'] for r in tags if r['适用'] != '仅分析'}
    if not slots:
        positions = {r['位置'] for r in tags}
        if '句尾' in positions:
            return '句尾观察'
        if '句内' in positions:
            return '句内观察'
        return '原样与分析'
    if '可独立' in slots:
        return '整句或短答'
    if '常作开头' in slots:
        return '开头'
    if '句尾' in slots:
        return '句尾'
    if '称呼' in slots:
        return '称呼'
    return '句内'


def key_rows(forms, py, base, current):
    parts = {(w, p) for w, p in base if len(w) <= 5}
    report = {}
    keys = []
    for w, (alternates, label, raw) in py.items():
        choices = []
        for i, syl in enumerate(alternates):
            c = codes(syl)
            value = [
                syl,
                c['full'],
                c['initial'],
                c['full'].translate(NINE),
                c['initial'].translate(NINE),
            ]
            keys.append((w, '首选' if i == 0 else '备选', *value, label))
            choices.append(value)
        sound = alternates[0]
        if len(w) < 2 or len(w) > 12:
            flags = '长度不适用'
        elif CHANT.search(w):
            flags = '同字三连'
        elif label == '改读':
            flags = '需核对默认读音'
        elif not segmentable(w, sound, parts):
            flags = '基础读音未对齐'
        else:
            flags = '可编码'
        if w in current and normalized(sound) != current[w][1]:
            flags = '现模与首选有别'
        report[w] = (choices, flags)
    return keys, report


def support(counts):
    if counts is None:
        return '此视图不计'
    for field in ['整条消息', '整分句', '首段', '末段', '分句首', '分句尾', '词界', '内含']:
        if counts[field]:
            return field + '有档'
    return '未达门槛'


def vocab(out, info, forms, py, base, current, byword, sites, aliases, families):
    folder = out / VOCAB
    keylist, report = key_rows(forms, py, base, current)
    write(folder / '拼音与九键.tsv', '写法 顺序 拼音 全拼 简拼 九键全拼 九键简拼 标注', keylist)
    samples = {r['写法']: r for r in pilot_rows() + brief_rows()}
    fields = [
        '写法',
        '用途',
        '适用',
        '主题',
        '意图',
        '语体',
        '对象',
        '语气',
        '位置',
        '用法数',
        '拼音',
        '全拼',
        '简拼',
        '九键全拼',
        '九键简拼',
        '读音来源',
        '结构检查',
        '原口语表',
        '试验批次',
        '统计线索',
        '用例平台数',
        '依据',
        '用法提示',
    ]
    words = []
    tags = []
    docs = []
    full_count = Counter()
    for w, labels in forms.items():
        roles = usage_bucket(labels)
        modes, check = report.get(w, ([], '不标普通话键序'))
        keys = modes[0] if modes else [''] * 5
        origin = py[w][1] if w in py else '不标'
        old, psyl = current.get(w, ('未收', ''))
        pilot = samples.get(w, {}).get('批次', '')
        if pilot:
            require(
                check == '可编码'
                and old == '未收'
                and roles == '整句或短答'
                and (sites.get(w) or any(byword[w].values())),
                'bad pilot ' + w,
            )
        ct = byword.get(w)
        present = bool(ct and any(ct.values()))
        public = bool(sites.get(w))
        flag = (
            ('统计及网页' if public else '仅统计') if present else ('仅网页' if public else '整理补充')
        )
        full_count[flag] += 1
        uses = sorted(
            labels,
            key=lambda x: (x['适用'] == '仅分析', x['位置'] != '可独立', RANGES.index(x['适用'])),
        )
        main = uses[0]

        def join(k):
            return '、'.join(dict.fromkeys(x[k] for x in uses))

        words.append(
            (
                w,
                roles,
                join('适用'),
                join('主题'),
                join('意图'),
                join('语体'),
                join('对象'),
                join('语气'),
                join('位置'),
                len(labels),
                *keys,
                origin,
                check,
                old,
                pilot,
                support(ct),
                len(sites.get(w, [])),
                flag,
                main['提示'],
            )
        )
        tags.extend((w, *(x[k] for k in TAGS)) for x in labels)
        docs.append(
            dict(
                form=w,
                uses=labels,
                input=[
                    dict(zip(('pinyin', 'full', 'initials', 't9', 't9_initials'), parts, strict=True))
                    for parts in modes
                ],
                reading_review=origin,
                psr1=dict(
                    encoding=check, baseline_kind=old, baseline_reading=psyl, pilot=pilot or None
                ),
                train_bins=ct,
                public_sites=sites.get(w, []),
                support=flag,
                shorthand=aliases.get(w, {}).get('释读'),
                families=[{k: v for k, v in x.items() if k != '写法'} for x in families.get(w, [])],
            )
        )
    write(folder / '中文对话常用词.tsv', fields, words)
    write(folder / '逐条用法.tsv', ['写法', *TAGS], tags)
    lines(folder / '对话词条.jsonl', docs)
    pronunciations = list(read(HERE / 'readings.tsv', '写法 原始标注 首选键序 备选键序 选择理由'))
    copy_table(folder, '读音复核', pronunciations)
    info.update(
        forms=len(words),
        tag_rows=len(tags),
        intent_count=len({(t[1], t[2]) for t in tags}),
        thematic_count=len({x[1] for x in tags}),
        tone_count=len({x[5] for x in tags}),
        usages=dict(Counter(w[1] for w in words)),
        sources=dict(full_count),
        base_words=len(base),
        psr1_entries=len(current),
        psr1_overlap=len(current.keys() & forms.keys()),
        psr1_types=dict(Counter(t[0] for t in current.values())),
        pinyin=len(py),
        key_rows=len(keylist),
        reviewed=len(pronunciations),
        revised=sum(r['原始标注'] != r['首选键序'] for r in pronunciations),
        seen_whole=sum(bool(x['整分句'] or x['整条消息']) for x in byword.values()),
        seen_message=sum(bool(x['整条消息']) for x in byword.values()),
        by_theme=dict(Counter(t[1] for t in tags)),
    )
    topics = []
    for topic, count in info['by_theme'].items():
        ws = {r[0] for r in tags if r[1] == topic}
        topics.append(
            (
                topic,
                len(ws),
                count,
                len({r[2] for r in tags if r[1] == topic}),
                sum(1 for w in ws if w in sites),
                sum(bool(byword.get(w, {}).get('整条消息')) for w in ws),
                len(ws & current.keys()),
            )
        )
    write(folder / '按主题统计.tsv', '主题 写法数 标签数 意图数 网页有例 整条有档 原口语表已有', topics)
    return words


def entry_points(out, info, forms, py, byword, sites, current):
    """Compact views are selections, not extra entries or learned recommendations."""
    folder = out / VOCAB
    titles = {x['写法'] for x in read(HERE / 'evidence.tsv') if x['位置'] == '标题'}

    def count(w, k):
        return byword.get(w, {}).get(k, 0)

    def item(w, tag):
        sound = py[w][0][0] if w in py else ''
        return (
            w,
            tag['主题'],
            tag['意图'],
            tag['语体'],
            tag['对象'],
            tag['语气'],
            tag['适用'],
            tag['位置'],
            sound,
            codes(sound)['initial'] if sound else '',
            *[byword[w][k] if w in byword else '' for k in ('整条消息', '整分句', '分句首', '词界')],
            len(sites.get(w, [])),
            '是' if w in titles else '否',
            current.get(w, ('未收',))[0],
            tag['提示'],
        )

    fields = '写法 主题 意图 语体 对象 语气 适用 位置 拼音 简拼 整条消息 整分句 分句首 词界 平台数 标题有例 原口语表 用法提示'
    short, opening, social, ends = [], [], [], []
    for w, group in forms.items():

        def first(f):
            return next((r for r in group if f(r)), None)

        reply = first(lambda r: r['适用'] in ('日常', '轻松') and r['位置'] == '可独立')
        prefix = first(lambda r: r['位置'] == '常作开头')
        final = first(lambda r: r['位置'] == '句尾')
        internet = first(
            lambda r: r['语体'] in ('玩梗', '游戏', '吐槽', '围观', '打趣', '简写', '拟声')
        )
        if reply and count(w, '整条消息') >= 64:
            short.append(item(w, reply))
        if prefix and count(w, '分句首') >= 64:
            opening.append(item(w, prefix))
        if final:
            ends.append(item(w, final))
        if (
            internet
            and len(w) >= 2
            and not count(w, '整条消息')
            and (len(sites.get(w, [])) >= 2 or w in titles)
        ):
            social.append(item(w, internet))
    short.sort(key=lambda r: (-r[10], -r[11], r[0]))
    opening.sort(key=lambda r: (-r[12], -r[13], r[0]))
    social.sort(key=lambda r: (-r[14], r[15] != '是', r[1], r[0]))
    ends.sort(key=lambda r: (r[2], -count(r[0], '分句尾'), r[0]))
    write(folder / '常用短回复.tsv', fields, short)
    write(folder / '常用开头.tsv', fields, opening)
    write(folder / '网聊补充.tsv', fields, social)
    write(
        folder / '句尾与语气词.tsv',
        '写法 意图 语气 分句尾 整条消息 提示',
        ((r[0], r[2], r[5], byword.get(r[0], {}).get('分句尾', ''), r[10], r[-1]) for r in ends),
    )
    info.update(
        short_list=len(short), starter_list=len(opening), web_list=len(social), end_list=len(ends)
    )
    require(
        '何意味' in {r[0] for r in social} and '我还以为' in {r[0] for r in opening},
        'expected illustrations missing',
    )


def position_pairs(out, info, forms, byword):
    from next_word import HEADER, selection

    pairs = table('next', HEADER)
    heads, words = map(set, selection(byword))
    seen = {}
    tags = set()
    tails = set()
    for row in pairs:
        a, b, n, total = row.values()
        n, total = int(n), int(total)
        require(
            a in heads
            and b in words
            and not BLOCK.search(a + b)
            and (a, b) not in tags
            and seen.setdefault(a, total) == total
            and is_bin(n, 32)
            and is_bin(total, 32)
            and n <= min(byword[b]['词界'], total)
            and total <= byword[a]['分句首'],
            'invalid next word evidence ' + a + '/' + b,
        )
        tags.add((a, b))
        tails.add(b)
    copy_table(out / EVIDENCE, '常用开头的下一词', pairs)

    # Character contrasts, not morphological decomposition or interchangeable meanings.
    particles = table('particles', '末字 观察角度 示例一 示例二 场景与限制')
    cues = {x['末字']: x['观察角度'] for x in particles}
    require(len(cues) == len(particles) and all(len(k) == 1 for k in cues), 'ambiguous particles')
    require(
        all(
            r['示例一'] in forms and r['示例二'] in forms and r['示例一'].endswith(r['末字'])
            for r in particles
        ),
        'unlisted particle example',
    )
    copy_table(out / STYLE, '末字语气用例', particles)
    roots = {
        w
        for w in byword
        if byword[w]['整条消息']
        and any(t['位置'] == '可独立' and t['适用'] in ('日常', '轻松') for t in forms[w])
    }
    changes = []
    for w in sorted(roots):
        stem, suffix = w[:-1], w[-1]
        if (
            stem not in roots
            or suffix not in cues
            or (len(stem) == 1 and stem not in '好对行在嗯早是来去能走想要会有说没')
            or len(set(w)) == 1
            or stem[-1] == suffix
        ):
            continue
        use = next(t for t in forms[w] if t['位置'] == '可独立' and t['适用'] in ('日常', '轻松'))
        changes.append(
            (
                stem,
                suffix,
                w,
                byword[stem]['整条消息'],
                byword[w]['整条消息'],
                cues[suffix],
                use['意图'],
                use['语体'],
                use['语气'],
                use['提示'],
            )
        )
    changes.sort(key=lambda row: (row[0], -row[4], row[1]))
    write(
        out / STYLE / '短答末字对照.tsv',
        '较短写法 末字 较长写法 短式整条下界 长式整条下界 末字观察角度 长式意图 长式语体 长式语气 用法提示',
        changes,
    )
    info.update(
        next_pairs=len(pairs),
        next_heads=len(seen),
        next_tails=len(tails),
        next_eligible=len(heads),
        short_contrasts=len(changes),
        short_roots=len({r[0] for r in changes}),
    )
