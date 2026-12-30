"""Make the localised editorial indexes. Preserve the context of homographs."""
from collections import Counter, defaultdict
import json
from adapter import CODES, HERE, check, identity, key, initials, read, save
from library import LANG, TYPES, SNAPSHOT, SOURCE_FILES, domain, effective_zh_weight

INDEX = "语言 地区或范围 分类 包ID 包名 词条 场景 类型 层级 读音或词典拼写 输入码 韩语首辅音键 权重 适配状态 预览词形 释义 依据 公开链接1 公开链接2 交流场景 常见对象 用法提示"
STATUS = {"reserved": "保留原有联想", "outside_window": "已有但在候选窗口外", "new": "拟增", "old": "已有", "added": "拟增联想", "existing": "已有联想",
          "capacity": "联想容量不足", "repeat": "重复搭配", "phrase": "保留短语",
          "form": "保留写法", "zh": "中文可导入"}
MODE = {"en": "en", "ja": "ext.ja.romaji", "ko": "ext.ko.standard", "de": "ext.de.qwertz",
        "es": "ext.es.es", "fr": "ext.fr.azerty", "pt": "ext.pt.pt", "ru": "ext.ru.regular"}


def write_json(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def file_info(root, path):
    data = path.read_bytes()
    return dict(file=path.relative_to(root).as_posix(), bytes=len(data), sha256=domain.digest(data))


def keys_for(code, row):
    if row["type"] == "word":
        return row["reading"].replace(" ", "") if code == "zh" else key(code, row["reading"])
    if row["type"] == "pair":
        return " ".join(key(code, w.lower()) for w in row["term"].split())
    return ""


def scope_labels(lib):
    """Return explicit local subsets. A language-only tag is its own common subset."""
    slots = defaultdict(list)
    for k, r in lib.catalog.items():
        slots[r["locale"]].append(k)
    return slots


def activity_order(usage):
    """Keep the original conversation order, then show specialist contexts in source order."""
    activities = ["招募组队", "进房问候", "语音沟通", "队内报点", "协调行动", "请求帮忙", "简短回应",
                  "致歉道谢", "赛后致意", "离开与告别", "观赛交流", "直播互动", "周边交换", "同好交流", "熟人玩笑",
                  "当地寒暄", "语气提醒"]
    actual = dict.fromkeys(r["activity"] for r in usage)
    check(set(activities) <= actual.keys() and all(actual), "conversation categories")
    return {label: i for i, label in enumerate(dict.fromkeys([*activities, *actual]))}


def japanese_pairs(lib):
    for row in lib.ja_examples:
        k, a, b = row["id"], row["left"], row["right"]
        yield {"包ID": k, "包名": lib.catalog[k]["zh"], "上词": a, "下词": b, "原文写法": row["form"],
               "原文读音": row["reading"], "衔接": "连续" if a + b == row["form"] else "中间有助词",
               "整体释义": row["note"], "词形位置": row["position"], "公开链接": row["url"]}


def write_scenarios(root, lib, selected):
    save(root / "九语场景对照.tsv", ["领域", "场景", *LANG.values(), "提示"],
         ((lib.catalog["zh-" + row["suffix"]]["category"], row["intent"],
           *(row[code] for code in LANG), row["guidance"]) for row in lib.scenarios))
    # INDEX already includes the term's own scene within its original pack.
    save(root / "九语场景出处.tsv", ["对照场景", *INDEX.split()],
         ((row["intent"], *selected[code + "-" + row["suffix"], row[code]])
          for row in lib.scenarios for code in LANG))


def generate(lib, root, weights):
    for name in SOURCE_FILES:
        (root / "data").mkdir(exist_ok=True)
        (root / "data" / name).write_bytes((lib.folder / name).read_bytes())
    words, pairs = {}, {}
    for code in CODES:
        path = root / "delta" / code
        for row in read(path / "inventory.tsv"):
            k = (code, *identity(code, row["requested"], row["reading"]))
            check(k not in words, k)
            words[k] = row
        for row in read(path / "transitions.tsv"):
            k = code, row["left"].lower(), row["right"].lower()
            check(k not in pairs, k)
            pairs[k] = row
    rows, packs, groups, annotated, fan = [], [], [], [], []
    selected, lookup, all_keys = {}, defaultdict(list), defaultdict(set)
    totals = defaultdict(Counter)
    cat = []
    for k, p in lib.catalog.items():
        code = p["lang"]
        summary = Counter()
        scope = p["locale"]
        pack = []
        for r in lib.by_pack[k]:
            w, reading, kind = r["term"], r["reading"], r["type"]
            keystrokes = keys_for(code, r)
            consonants = initials(code, reading)
            links = lib.links(k, w)
            label = "公开词形" if links else "人工整理"
            values = [code, scope, p["category"], k, p["zh"], w, r["scene"], TYPES[kind],
                      r["tier"], reading, keystrokes, consonants]
            state, weight, display = kind, "", ""
            if kind == "word":
                if code == "zh":
                    weight, state, display = effective_zh_weight(r, weights), "zh", w
                else:
                    item = words[code, *identity(code, w, reading)]
                    state, weight, display = item["status"], item["weight"], item["display"]
                    check(k in item["packs"].split() and item["keys"] == keystrokes, (k, w))
                all_keys[code, keystrokes].add(w)
            elif kind == "pair":
                item = pairs[(code, *w.lower().split(" "))]
                state, weight = item["status"], item["weight"]
                if state in ("added", "existing"):
                    display = item["left"] + " " + item["right"]
                check(k in item["packs"].split(), (w, k))
            tip = lib.usage.get((k, w), {})
            result = [*values, weight, STATUS[state], display, r["note"], label, *links, *([""]*(2-len(links))),
                      *(tip.get(col, "") for col in ("activity", "audience", "guidance"))]
            selected[k, w] = result
            lookup[code, w.lower()].append(result)
            pack.append(result)
            if r["note"]:
                annotated.append(result)
            if k.endswith(("-naruto", "-storm")) or k.startswith("zh-naruto-"):
                fan.append(result)
            summary.update({kind: 1, "count": 1, "notes": int(bool(r["note"])), "linked": int(bool(links)),
                            "addedWords": int(state == "new"), "links": len(links)})
        totals[code].update(summary)
        rows.extend(pack)
        file = root / "packs" / code / (k + ".tsv")
        save(file, INDEX, pack)
        samples = [r[5] for r in pack if r[15] and r[17]][:4] or [r[5] for r in pack[:3]]
        meta = dict(p, refs=p["refs"].split(), counts=dict(summary), examples=samples, **file_info(root, file))
        packs.append(meta)
        cat.append([code, LANG[code], scope, p["category"], k, p["title"], p["zh"], len(pack),
                    *[summary[x] for x in ("word", "pair", "phrase", "form", "notes", "linked")],
                    len(meta["refs"]), " · ".join(samples), p["usage"], meta["file"]])
    save(root / "选包目录.tsv", "语言 语种 地区或范围 分类 包ID 本地名称 中文名称 词条 单词 双词联想 短语 特殊写法 释义 有公开词形 来源数 例词 用法说明 文件", cat)
    save(root / "词条索引.tsv", INDEX, rows)
    save(root / "火影忍者专题.tsv", INDEX, fan)
    save(root / "保留写法与短语.tsv", INDEX, (r for r in rows if r[7] in (TYPES["form"], TYPES["phrase"])))
    save(root / "口语释义.tsv", INDEX, annotated)
    # Put equivalent situations next to one another while keeping the original
    # wording, the addressee and any qualifications particular to the locale.
    activities = activity_order(lib.usage.values())
    notes = [selected[kw] for kw in lib.usage]
    notes.sort(key=lambda r: (activities[r[19]], list(LANG).index(r[0])))
    save(root / "交流场景.tsv",
         "交流场景 语言 地区或范围 常见对象 词条 用法提示 释义 包名 读音或词典拼写 输入码 类型 适配状态 包ID 词形链接1 词形链接2",
         ([r[i] for i in (19, 0, 1, 20, 5, 21, 15, 4, 9, 10, 7, 13, 3, 17, 18)] for r in notes))
    save(root / "公开用例.tsv", "语言 地区或范围 包ID 中文名称 词条 场景 位置 匹配方式 站点 链接 来源ID",
         ((lib.catalog[k]["lang"], lib.catalog[k]["locale"], k, lib.catalog[k]["zh"],
           w, lib.terms[k, w]["scene"], row["position"], row["match"],
           lib.src[row["source"]]["site"], lib.src[row["source"]]["url"], row["source"])
          for (k, w), evs in lib.examples.items() for row in evs))
    save(root / "异词同码.tsv", "语言 输入码 不同词形数 词形",
         ((code, codekey, len(forms), " / ".join(sorted(forms)))
          for (code, codekey), forms in sorted(all_keys.items()) if len({w.lower() for w in forms}) > 1))
    unique, summary = [], []
    for (code, folded), items in sorted(lookup.items()):
        def distinct(i, sep=" / "):
            return sep.join(dict.fromkeys(r[i] for r in items if r[i]))
        unique.append([code, folded, distinct(5), distinct(9), distinct(10), distinct(7), len(items),
                       distinct(1, " "), distinct(3, " "), distinct(6), distinct(15)])
        totals[code].update(unique=1, uniqueWords=int(any(x[7] == "单词" for x in items)))
    save(root / "去重总表.tsv", "语言 小写检索词 原写法 读音或词典拼写 输入码 类型 包数 地区或范围 包ID 场景 释义", unique)
    for code, label in LANG.items():
        ids = [k for k, p in lib.catalog.items() if p["lang"] == code]
        subsets = list(dict.fromkeys(lib.catalog[k]["locale"] for k in ids))
        c = totals[code]
        c.update(packs=len(ids), scopes=len(subsets), sources=len({s for k in ids for s in lib.refs[k]}),
                 groups=sum(x["lang"] == code for x in lib.groups.values()))
        summary.append([code, label, c["packs"], c["groups"], c["count"], c["unique"], c["uniqueWords"],
                        c["word"], c["pair"], c["phrase"], c["form"], c["notes"], c["linked"],
                        c["sources"], " ".join(subsets)])
    save(root / "语言汇总.tsv", "语言 语种 独立包 组合包 词条 去重词形 去重单词 单词 双词联想 短语 特殊写法 释义 有公开词形 来源数 地区或范围", summary)
    save(root / "地区用语对照.tsv", "主题 范围一 包一 用词一 用词一读音或拼写 范围二 包二 用词二 用词二读音或拼写 用法与区别 词形链接一 词形链接二 包ID一 包ID二",
         ((x["theme"], a[1], a[4], a[5], a[9], b[1], b[4], b[5], b[9], x["note"], a[17], b[17], a[3], b[3])
          for x in lib.contrasts
          for a, b in [(selected[x["a"], x["first"]], selected[x["b"], x["second"]])]))
    write_scenarios(root, lib, selected)
    ja_rows = list(japanese_pairs(lib))
    save(root / "日语联想出处.tsv", list(ja_rows[0]), (row.values() for row in ja_rows))
    for k, group in lib.groups.items():
        code = group["lang"]
        packed = [selected[p, x["term"]] for p in group["members"] for x in lib.by_pack[p]]
        file = root / "groups" / code / (k + ".tsv")
        save(file, INDEX, packed)
        groups.append(dict(group, count=len(packed), unique=len({r[5].lower() for r in packed}),
                           **file_info(root, file)))
    save(root / "组合目录.tsv", "语言 组合ID 组合名 分包数 词条 去重词形 分包名 包ID 文件",
         ((g["lang"], g["id"], g["title"], len(g["members"]), g["count"], g["unique"],
           "、".join(lib.catalog[t]["zh"] for t in g["members"]), " ".join(g["members"]), g["file"]) for g in groups))
    locales = []
    for locale, ids in sorted(scope_labels(lib).items()):
        code = lib.catalog[ids[0]]["lang"]
        keys = set(ids)
        rows_scope = [x for x in rows if x[3] in keys]
        local = root / "locales" / (locale + ".tsv")
        save(local, INDEX, rows_scope)
        description = lib.scopes[locale]
        example = selected[description["pack"], description["term"]]
        options = [tag for tag in (code, "es-419") if tag in lib.scopes and tag != locale
                   and (tag == code or code == "es" and locale not in {"es", "es-ES"})]
        locales.append(dict(code=code, locale=locale, packs=ids, count=len(rows_scope),
                            label=description["label"], note=description["note"], optional=options,
                            example=dict(pack=example[3], term=example[5], note=example[15], url=example[17]),
                            **file_info(root, local)))
    save(root / "地区分包.tsv", "语言 地区或范围 中文名称 独立包数 词条 可另选范围 示例 释义 示例包ID 词形链接 使用提示 包ID 文件",
         ((g["code"], g["locale"], g["label"], len(g["packs"]), g["count"], " ".join(g["optional"]),
           g["example"]["term"], g["example"]["note"], g["example"]["pack"], g["example"]["url"],
           g["note"], " ".join(g["packs"]), g["file"]) for g in locales))
    subjects = []
    for item in lib.topics.values():
        langs = defaultdict(list)
        for p in item["packs"]:
            langs[lib.catalog[p]["lang"]].append(p)
        nlang = len(set(langs) | ({"zh"} if item["legacy"] else set()))
        subjects.append([item["title"], nlang, item["note"], " ".join(item["legacy"]),
                         *[" ".join(langs[c]) for c in LANG]])
    save(root / "同主题查词.tsv", ["主题", "语种数", "选用说明", "中文此前包ID",
         *(label + "本批包ID" for label in LANG.values())], subjects)
    # Retain every pack context for each spelling with multiple notes or readings.
    contextual = [r for _, items in sorted(lookup.items()) if len(items) > 1 and
                  (len({r[9] for r in items if r[9]}) > 1 or len({r[15] for r in items if r[15]}) > 1)
                  for r in items]
    save(root / "同词不同场景.tsv", INDEX, contextual)
    check(len(selected) == len(lib.terms) == sum(x["count"] for x in locales), "scope mismatch")
    return dict(format="PreludeLocaleDomains", schema=1, snapshot=SNAPSHOT, defaultEnabled=False,
                counts=dict(packs=len(packs), groups=len(groups), scopes=len(locales), records=len(rows),
                            unique=len(unique), words=sum(v["uniqueWords"] for v in totals.values()),
                            evidence=sum(len(v) for v in lib.examples.values()), linked=len(lib.examples),
                            notes=len(annotated), sources=len(lib.src), contrasts=len(lib.contrasts), naruto=len(fan),
                            usage=len(notes), activities=len(activities), notesLinked=sum(bool(r[17]) for r in annotated),
                            contrastsLinked=sum(bool(lib.links(r["a"], r["first"]) and lib.links(r["b"], r["second"]))
                                                for r in lib.contrasts),
                            topics=len(subjects), scenarios=len(lib.scenarios), japanesePairs=len(ja_rows),
                            contextRecords=len(contextual)),
                languages=totals, packs=packs, groups=groups, scopes=locales, topics=list(lib.topics.values()))


def guide(root, doc, measures):
    n, zh = doc["counts"], doc["zh"]
    cap = "、".join(LANG[c] for c, v in doc["trial"].items() if v["temporary_slots"])
    layouts = sum(len(v["layouts"]) for v in doc["trial"].values())
    cost = sum(v["temporary_slots"] for v in doc["trial"].values())
    slot_loss = sum(r[9] for r in measures if r[1] == "模拟让位词代价")
    counts = Counter(r["场景"] for r in read(root / "qa/外语未进前五.tsv"))
    same_key = {r[2]: r[9] for r in measures if r[1] == "同码常用词"}
    lines = [
        "# 多语言兴趣词库",
        "",
        f"本批整理 {len(LANG)} 种语言、{n['packs']:,} 个独立包和 {n['groups']} 个同语种组合。"
        f"共 {n['records']:,} 条分包记录，按语种和小写词形去重后有 {n['unique']:,} 种写法，"
        f"其中 {n['words']:,} 种是单词。组合、地区汇编和专题索引没有重复计入总量。",
        "",
        "## 先按场景选包",
        "",
        f"1. [同主题查词](同主题查词.tsv) 按 {n['topics']} 个专题列出各语种包 ID。"
        " 例如火影忍者的动画、国内手游和究极风暴分三行。也可以按快递、租房、录音和缝纫等用途横查九种语言。此前中文包只标出外部 ID，不重复打包。"
        " 空格隔开同栏多个包，空白表示本行未列举。全量请看选包目录。",
        "2. 在 [选包目录](选包目录.tsv) 按语言、地区、游戏或兴趣筛选。对应文件在 packs。"
        " [语言汇总](语言汇总.tsv) 给出单词、搭配、短语、特殊写法和释义各自的条数。",
        "3. 看 [地区用语对照](地区用语对照.tsv) 和 [口语释义](口语释义.tsv) 了解使用对象、书写方式与语气。"
        " 对照可能是同义、同形异义，也可能只是在相近场合使用。请先读说明。"
        f" [交流场景](交流场景.tsv) 另按 {n['activities']} 个场景排列 {n['usage']} 条用法提示，"
        " 例如进房问候、招募组队、赛后致意、熟人玩笑、周边交换和同好交流。"
        " 常见对象和语气是编辑提示，实际要看对话关系、频道和发送时机。",
        f"4. [地区分包](地区分包.tsv) 列出 {n['scopes']} 个语言适用范围，含跨地区项。每份 locales 文件只含本范围自己的条目。"
        " 例如选墨西哥可另外挑选 es 和 es-419 中合适的主题，选葡萄牙可以只用 pt-PT。"
        " 语言代码未带地区时表示未限定单一国家，不能推定所有地区都这样说。",
        "5. [组合目录](组合目录.tsv) 中每个组合均为可选建议，groups 保留分包上下文。"
        " [火影忍者专题](火影忍者专题.tsv) 专列本批作品和游戏词。国内手游的早期词包另见中文基础库。",
        "6. [词条索引](词条索引.tsv) 保留原写法、读音或词典拼写、输入码、场景和证据。"
        " [去重总表](去重总表.tsv) 用来查重。[同词不同场景](同词不同场景.tsv) 筛出同一语种内有多种读音或多条不同释义的记录。"
        " 不同释义可能仅有解释角度的区别，不能据此直接判断多义。",
        "",
        "## 本地化约定",
        "",
        "- 游戏术语按当地版本、社区和说话场景组织。版本变化、平台差异及不同译本可能造成别名。"
        " 地名和语言标签表示采样范围或使用环境，不限说话者籍贯。非正式称呼未必适合陌生人。",
        "- 日语同时保留原表记、假名和罗马字键序。韩语保留连写、分写及聊天辅音。"
        " 韩语两套式键序中的大写字母表示 Shift。",
        "- 中文用无调普通话拼音，ü 记作 v。地方口语使用汉字输入码，不作方言转写。"
        " 例如瞓觉用 fen jiao，两掺用 liang chan，咥面用 die mian。"
        " 日文专名在中文里按原字检索，如糸师冴用 mi shi ya，凪用 zhi，辻用 shi，瀞用 jing。"
        " 这些是本词表的输入选择，其他读法可在各语言包内另行处理。"
        " 重炮在赛马娘中用 zhong pao，在象棋中用 chong pao，分包装载会保留各自读音。"
        " 中文个人词表合并后每种写法只能保留一个读音，有冲突时请分包使用。",
        "- 西语重音和 ñ、法语连字、德语 ß 和变音、葡语鼻化及俄语 ё 均保留。"
        " 简化键序只供检索。异词同码.tsv 列出按键相同的不同单词，不按键序合并词条。",
        "- 英语引擎采用小写词形，原有大小写、专名、连字符、缩写和符号在原表中可查。"
        " 不能作为单词输入的文字保留在 [保留写法与短语](保留写法与短语.tsv)。"
        " 选中的双词搭配另测下一词联想，不能据此断言能一次性整句上屏。",
        f"- [日语联想出处](日语联想出处.tsv) 收录 {n['japanesePairs']} 组前后词，保留整词读音与助词。"
        "前词和后词用于检索，原文用法看“原文写法”一栏。",
        "",
        "## 词形与依据",
        "",
        f"共 {n['notes']:,} 条中文释义，其中 {n['notesLinked']:,} 条附有词形链接。"
        f"[九语场景对照](九语场景对照.tsv) 按 {n['scenarios']} 个使用场景并排查词，"
        "各地的对象和办事流程可能不同，逐词说明见 [场景出处](九语场景出处.tsv)。"
        f"{n['contrasts']} 组对照中，{n['contrastsLinked']} 组在两边都附有词形链接。"
        f"在 {n['sources']:,} 个公开网址的标题、正文或检索摘录中，{n['linked']:,} 条分包记录有可对应的字面词形。"
        " [公开用例](公开用例.tsv) 含位置、原样或大小写匹配、来源网址。"
        " 只保留必要词形和自行撰写的说明，不附原帖正文、评论库或账号清单。",
        "",
        "原样匹配按 Unicode NFC 文本查找。中日韩文字使用片段匹配，其他语言要求词边界。"
        " 单字只收录核过语境的日语和韩语释义用例，标为核读标题或核读摘录。"
        " 链接仅表明同一主题下的检索结果出现过该词形，"
        " 无法证明该处一定是指定含义，也不代表词频、流行度、出处或作者授权。"
        " 检索摘录可能含页面栏目、关联标题等，页面也会变更或需要登录。"
        " 标为人工整理的记录包括同主题补充、常用变体、屈折形式和邀约短句。"
        " 层级 1、2、3 是编辑优先级，3 较高，权重仅在对应输入引擎中有意义。",
        "",
        "## 格式和使用边界",
        "",
        f"- 中文共 {zh['packs']} 个补充包与 {zh['bundles']} 组组合，包含 {zh['unique']:,} 个去重可导入词。"
        f" 与此前 {zh['legacyPacks']} 包共有 {zh['sharedWords']} 个同形词，按各自场景保留。"
        " zh/packs 与 zh/bundles 下的文件是完整 PreludeWords1，选择需要的单包或组合，"
        " 不要直接拼接含表头的文件。合并后的个人词包上限为 5,000 词。"
        " 如已有个人词库，先保留原文件，按中文词库的合并工具生成新版。",
        "- zh/unsigned 收录未签名的 PreludeInterest1 内容和目录，仅用于离线验证。"
        " 该格式只随包写入可对应公开用例的词内释义，其余说明仍可在总索引查看。"
        " 已验证新旧中文包可共存，本批未复制原中文包。",
        "- 外语数据在 delta 下。每语种 inventory.tsv 列明目标词、模拟显示、键序、权重和所属包。"
        " new / old 表示新增 / 已有，后缀 _member 表示仅为双词联想补足的成分。"
        " transitions.tsv 记录 added、existing、capacity、repeat、reserved 和 outside_window 等判定。"
        " 所列搭配权重为提议值，已有联想沿用原值。"
        " 对已设置联想的前词暂缓加入新的搭配，仍在源表中保留原写法。"
        " 新词和可加入的联想分别写为无表头 words.tsv 与 phrases.tsv，英语使用 en_words.tsv 和 en_bigram.tsv。"
        " 这些文件供词库构建使用，不能作为独立语言包或中文个人词包导入。",
        "- 项目内的 training/words/locale_domains/select_packs.py 可按包 ID 提取。"
        " 中文输出 zh/personal.tsv，已有个人词表可以用 --existing 文件名指定。"
        " 外语只提取所选词及已接纳联想需要的内容，仍沿用整批权重和联想决定。"
        " 没有用整语种回放的排名来推断单独选包后的排名。",
        f"- 对照已有签名的 languages-beta-6 快照。{cap}各有 60,000 个词位，"
        " 同时加载全部兴趣词时容量不足。仅在临时模拟副本中移出部分低权重词，"
        " 不占用模型核心 ID，不移除受保护热词、既有联想引用和表情索引词。"
        f" 临时让位共 {cost:,} 项，其中 {slot_loss:,} 项在代表布局的完整输入中从前五消失。"
        " 明细见 qa 下各语种的 temporary_slots.tsv。"
        " 不应将模拟结果直接替换现有语言包，实际接入需按需选择或使用独立增量层。",
        "",
        "## 离线评测",
        "",
        f"用项目的 Android JVM 代码复读中文包和外语临时包。外语覆盖 {layouts} 种布局，表内每种语言只列一个代表布局，"
        " 中文逐包加载，外语按语种同时叠加全部拟增词。"
        " 评测使用词表本身和抽样对照，无个人历史。指标反映本次候选可达性，不能外推真实输入准确率。",
        "",
        "|语言|测试|样本|原前五|后前五|后前五率|移出前五|",
        "|---|---|---:|---:|---:|---:|---:|",
    ]
    for c, scene, mode, ntest, _, _, before, after, gain, loss in measures:
        if c == "zh":
            if mode not in ("全拼", "九键全码") or scene != "独立包内目标":
                continue
        elif scene not in ("新增单词完整输入", "新增双词联想"):
            continue
        else:
            mode = scene
        lines.append(f"|{LANG[c]}|{mode}|{ntest}|{before}|{after}|{after / ntest:.2%}|{loss}|")
    lines += [
        "",
        f"- [外语未进前五](qa/外语未进前五.tsv) 汇集代表布局中未命中的 {counts['新增单词完整输入']} 个拟增单词或读音、"
        f"{counts['搭配补入成分完整输入']} 个联想补词、{counts['新增双词联想']} 个拟增联想，保留包 ID、键序或前词以及实际前五。"
        " 双词联想按前词上屏后直接出现下一词计算。",
        "- 中文独立包的同码常用词对照中，"
        f"全拼出现 {same_key['全拼']} 次移出前五，九键全码出现 {same_key['九键全码']} 次。"
        " 这些对照词和目标词共用完整键序，跨包重复测试会重复计次。"
        " [常用词变动](zh/evaluation/常用词变动.tsv) 中可按包、编码和输入方式查看。",
        "- [外语增量](外语增量.tsv) 和 [评测汇总](评测汇总.tsv) 分开列出完整输入、约六成前缀、"
        " 少打一键、首辅音、联想、旧热词、普通词、临时让位词。新单词口径排除单为联想新增的成分，"
        " 日语同形新读音计入。英语单词完整输入查词典建议，其他语言查引擎候选。"
        " 仅回显原始输入且没有词典命中不计为成功。各布局的结果见 qa/all_layouts.tsv。",
        "- 每个外语 qa 目录中的 ranks.tsv 逐条列出前后排名。0 表示未在本次返回的有效候选中找到。"
        " inspect.tsv 列出完整输入或下一词的遗漏和降位样本，composition.tsv 专列组合检查异常。"
        " 常用词抽样为基础表每 37 项取一项并剔除重复目标、临时让位词和另测的热词。"
        " 英语原联想对照限于有可加入或为保护原联想而暂缓加入提议的前词，其他外语检查原有正向词项提示。",
        "- 英语新词用四档权重回放，兼顾完整输入、少打一键和约六成前缀，达到相同比较结果时选较小的权重。"
        " qa/en/weights.tsv 记录试算时的排名，合并后的实际结果以 ranks.tsv 为准。"
        " 日语在已有较多同音词的读音下降低新词权重，韩语对以部分高频短音节起头的新增词限重。"
        " 这些权重用本批样本校准过，需结合未参与调权的样本另行验证。",
        ("- 中文沿用兴趣词包目录的分包权重，见 [权重记录](qa/zh/catalog_weights.tsv)。未覆盖的词按词长和编辑优先级计算。"
         if (root / "qa/zh/catalog_weights.tsv").is_file() else
         "- 中文对常用词同码项做了权重试算，见 qa/zh/weights.tsv。"
         " 相同九键全码的词分开试算，再带上同包内其他同码词和以该键序开头的长词复查。"
         " same_key 和 longer 列分别为同码词数和长词数。试算与正式复测的词有交集，结果用于取舍候选顺序。"
         " 同包内有三种以上同音写法时，降低争用相同前缀的长词权重，详见 qa/zh/prefix_limits.tsv。")
        + " [中文评测](zh/evaluation/评测报告.md) 分开统计独立包和组合，包含同码和固定常用词对照。",
        "- 所有表采用 UTF-8、制表符分列。data 目录含可编辑源表，catalog.json 记录各包索引。"
        " SHA256SUMS 可用于核对文件完整性。未写入客户端，未对外发布。",
    ]
    text = "\n".join(lines).replace("。 ", "。").replace("， ", "，")
    (root / "使用说明.md").write_text(text + "\n", encoding="utf-8")
