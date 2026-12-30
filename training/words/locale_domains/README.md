# 多语言兴趣词库

这里维护 2026 年 12 月 28 日的中文、英语、日语、韩语、西班牙语、法语、德语、葡萄牙语和俄语补充词表。按游戏、爱好和使用地区选用，默认不启用。构建和评测都在本地完成。线上可下载内容仍由签名频道决定。

## 九语社交用语与网文

两套目录合计 1,023 个词包和 486 个组合。相较兴趣词库 Beta 第 2 版，新增 281 个包，修订 68 个包。原包保留 ID。扩展目录 [源表](terms.tsv) 中的单词、联想和短语按行统计，客户端目录则按每个包内去重后的词条统计。两者的数字不同。两个目录的发布统计见[兴趣词库](../../../docs/interest-dictionaries.md)。

- [社交用语整理](social/segments.tsv)按 9 种语言、34 个语言或地区标识、137 个主题展开。新增 9,331 个词形，包括 6,550 个单词、775 个双词搭配、1,775 个短语和 231 个特殊写法。另有 13 个日语联想复用已有整词，444 条圈内用法指向已收录的词形，保留不同的适用场景。
- [中文网文词库](social/segments.tsv)给出 18 个主题。原有的 157 个网文词形补齐了释义和出处。本轮新增 1,309 个，另在其他领域复用 141 个不同词形。合计 1,607 个词形，其中 1,557 个可作拼音个人词库。拼音包按用户选择导入，已有个人词库时先合并。
- [用法对照](social/compare.tsv)共 352 组，两侧均能回查公开写法。地区标识描述收集语境，不限制其他地区也这样说。[近期动态](social/events.tsv)区分招募、测试、公测、正式发售和报道时间。[公开例证](social/recent.tsv)和[带语境的补充例证](social/uses.tsv)合计为 2,392 个词形标注了用例年份，其中 2,159 个精确到日，1,701 个可定位到 2026 年的具体日期。897 个补充例证给出了整理后的上下文，62 个词形在两个年份各有不同出处。日期按原帖、评论、视频或文章标注，不能推断最早出处、流行度或全体使用者习惯。
- [原创对话用例](social/dialogues.tsv)含 688 组问答和回应，其中 258 组为中文。另有 444 条[复用词对话](social/reuse_dialogues.tsv)，其中 300 条为中文。两者合计 1,132 条，中文子集 558 条。另有 521 条[中文续接样本](social/continuations.tsv)，由编辑对完整词形划分前文和目标，适合做词库加载前后对照。样本与收录词重叠，成绩仅反映这些表达的可输入性。这里没有训练或替换预测模型。
- [桌面简码](social/shortcuts.tsv)收录 2,806 组键与词条的对应关系，适用于桌面短语。另为中文独立词库补入 [50 个既有写法的简码](social/collection_keys.tsv)与[相应的释义出处](social/collection_notes.tsv)。已在分包或复用表收录的释义直接沿用。可分别导出单个语言、网文、火影手游、聊天和完整中文圈子的短语表。输入方案及导入范围见使用说明。

按用法查词可从[社交语境](social/uses.tsv)和[复用词义](social/reuse.tsv)查找原文、出处与使用场景。

### 中文分包和离线回放

可运行 [social.py](social.py) 导出分主题词表和中文网文合集。只需单个词包时，使用 [按需提取](#按需提取) 的脚本。

在项目根目录复核源表。传入 `--out` 时请使用新目录。导出的词表与语料供离线整理，手机上的下载内容由签名目录决定。

```sh
S=training/words/locale_domains
python3 -B "$S/social.py"
python3 -B "$S/social.py" --out output/my-social-words
(cd "$S" && python3 -B -m unittest test_social)
```

[主题目录](social/segments.tsv)用 `segment` 标识这次采集的圈子，`pack` 才是可选的词包 ID。[新增记录](social/items.tsv)只引用两套词库源表中的词。对本轮新增，程序在同一语言中跨地区、跨目录用 Unicode 兼容归一化、大小写折叠和字母数字比较，排除只差分隔符、全半角或大小写的重复项。保留原文中的重音、假名、习惯大小写和空格。旧包本来就有的同形词继续保留。[复用词义](social/reuse.tsv)另记原包、语境和出处。[同场景对照](social/compare.tsv)记录 234 组补充用法，导出时再选取 `contrasts.tsv` 里两侧都在本轮收录的 118 组。

核对词形时保留帖子、评论所在讨论、视频标题、公开公告及检索摘录的链接，不保存发言人资料或整段评论。标题与公开摘录分列，部分旧帖只能回查到当时的检索结果。中文基础目录另有 12 个本轮写法因混写或过长留在附录。桌面短语是可选的独立文件。

## 此前的分领域补充

[目录](catalog.tsv)列出语言、地区、主题和示例。[组合](groups.tsv)记录合并选择的包 ID，词库加入多个组合不导致重复下载。

该批新增 214 个包和 124 个组合，另有 10 个原包升为第 2 版。扩展目录共 731 个包，含 68,109 条分包记录。与原有 225 个中文包合计为 956 个包、425 个组合。签名频道的历史快照不变。

- 该批新增 14,350 条分包记录，含 10,112 个单词、2,793 个双词联想、1,280 个短语和 165 种特殊写法。另补 205 个日语联想。按语种和原写法转小写合并，同批有 14,315 种写法，其中 14,155 种在原有 742 个兴趣包中未收录。这里保留重音、假名和文字变体，不按输入码合并。
- 14 个共同领域包括快递、租住、高校、办公、无障碍、录音、骑行、缝纫、观星、宠物、陶艺、借阅、排版和回收。用[九语场景对照](scenarios.tsv)查找同一场景的九种表达，结合[出处](evidence.tsv)核对本地写法。
- 中文火影手游的两个包和八种外语的聊天、组队包沿用原 ID。此次保留全部原词和已有注释，另为 996 条旧词补释义、546 条旧词补出处。这两项有重叠。另核对并更换了 5 条英语组队旧词的链接。新增记录都有编辑释义和可追溯的公开词形。部分记录的证据来自搜索引擎收录的标题或摘要，原网页可能变化。释义和用法由编辑整理，不代表词频、来源方认可或整页内容的再分发许可。
- [日语联想](ja_pairs.tsv)的写法、读音和用例见[联想说明](ja_pair_notes.tsv)。说明不另计为新增单词。

## 按需提取

先按[复现与复核](#复现与复核)构建完整目录，再从项目根目录运行下列命令。输出目录须为新名称。

```sh
S=training/words/locale_domains
PKG=output/locale-domains-rebuilt
python3 -B "$S/build.py" --verify "$PKG" --zip
python3 -B "$S/select_packs.py" --source "$PKG" --out output/my-interest-words \
  bundle-zh-naruto ja-genshin en-gbcraft es-lollat
```

- `selection.json` 记录所选包。`词条.tsv` 保留原文、输入码、领域、地区、解释和词形链接。重复指定同一包只处理一次。各语言的文件分开写入。
- 中文直接使用 `zh/personal.tsv`，或从成品的 `zh/packs`、`zh/bundles` 取单个文件。已有个人词表时，可在命令中加 `--existing 路径/原词表.tsv` 指向原有 PreludeWords1 文件。已有行和读音优先，新增词按权重取舍，同权保留先选项。新增内容时默认递增版本。冲突见 `zh/同形异读.tsv`。超过 5,000 词或 512 KiB 会报错，不截断。
- 外语输出所选包相对基线的增量和联想，文件名与各自构建器一致。单靠这些文件不能替换语言包。`inventory.tsv` 区分直接选择和联想引用。例如日语原神词包的「聖遺物 → 厳選」只补所需的词，不导入另一整个游戏词包。`transitions.tsv` 保留暂缓和已有的词对。
- 组合表区分各个地区，但手选允许自行搭配。若两套术语有不同含义，建议分别提取。例如只选英式钩针 `en-gbcraft`，或只选美式 `en-uscraft`。外语子集沿用整批试算建议，单独载入一个子集的排名还需实际回放。

## 维护数据

所有源表用 UTF-8、NFC、LF 和制表符，无 BOM。首行是表头。先编辑项目里的源表，再重新构建。下列多语言源表对应完整成品的 `data` 目录。跨目录的社交索引由 `social.py` 单独导出。

|源表|用途|
|---|---|
|[catalog.tsv](catalog.tsv)|标识、语言、使用范围、分类、本地名称、中文名称、适用场合、来源 ID|
|[terms.tsv](terms.tsv)|一行一个包内词形。`word` 有读音或词典拼写，`pair` 表示双词联想候选，`phrase` 和 `form` 保留暂时无法直接输入的写法。`tier` 是 1 到 3 的编辑优先级，3 最高|
|[ja_pairs.tsv](ja_pairs.tsv)、[ja_pair_notes.tsv](ja_pair_notes.tsv)|日语前后词按整词关联。缺少完整词形、释义或出处时，在附表补原文、假名、说明和链接，连浊与助词按原文保留|
|[groups.tsv](groups.tsv)|同语种组合。地区包可以与该语言的跨地区词包搭配。拉美范围可与当地西语搭配，西班牙版另选|
|[scopes.tsv](scopes.tsv)|每个范围的说明和示例。`es-419` 指拉美西语范围，`en` 等语言级标记表示未限定单个国家|
|[topics.tsv](topics.tsv)|按同一作品或用途关联不同语种，以及此前的中文包 ID|
|[usage.tsv](usage.tsv)|按交流场景和交谈对象记录语气、时机与容易误会的地方。使用已有词形和链接，随所选词包提取|
|[scenarios.tsv](scenarios.tsv)|一个共同使用场景对应九种语言的本地词形。以语言代码、连字符和 suffix 组成包 ID，逐项关联词形、释义与来源|
|[contrasts.tsv](contrasts.tsv)|成对说明地区词、不同场景、同形异义和相近说法。左右两边引用实际分包与词形|
|[sources.tsv](sources.tsv)、[evidence.tsv](evidence.tsv)|按网址摘要关联公开词形。每个包内词形最多两个链接，位置区分标题和公开摘录|

整理时参考当地游戏公告、玩家与同好讨论、公共机构、媒体和词典。外链只用于回查，不分发整篇帖子或评论。中文、日文和韩文使用连续字串匹配，其他语言要求词边界。单字用例只在核对上下文后标为核读。字面出现不能证明流行度或准确释义。没有对应链接的词形另标为人工整理。原写法独立于检索键，不能用去掉重音后的键序来去重。

例如，《英雄联盟》在[西班牙版本](https://www.leagueoflegends.com/es-es/news/game-updates/patch-26-1-notes/)和[拉美版本](https://www.leagueoflegends.com/es-mx/news/game-updates/patch-26-1-notes/)中对上路的用词不同。日语的「譲」「求」按[周边交换帖的习惯](https://news.mynavi.jp/article/20250507-3198988/)解释。中文火影手游玩家的[对战玩笑](https://www.bilibili.com/video/BV1DrUsB3EHY/)只进手游包。英式和美式钩针的同名缩写根据[针法体系](https://www.knitpro.eu/en/usa/blog/uk-vs-us-crochet-terminology)另列。

## 复现与复核

本次在 Linux 上用 Python 3.14、JDK 21 和 OpenSSL 3.6 运行。`java`、`javac` 与 `openssl` 需要在命令搜索路径中。Python 脚本直接复用本项目的 `training/languages` 和 `training/words/domains`。完整回放还依赖 `data`、`prediction`、Android 源码、`android/jvmtest/onnxruntime-1.20.0.jar`、`server/words/releases/languages-beta-6` 历史快照和 `server/words/words-signing-pub.pem` 公钥。离线复核历史签名时允许清单已过有效期，不读取签名私钥。

```sh
S=training/words/locale_domains
python3 -B "$S/build.py" --check
(cd "$S" && python3 -B -m unittest test_locale test_social)
PKG=output/locale-domains-rebuilt
python3 -B "$S/build.py" --out "$PKG" --cache /tmp/locale-domain-replay-cache --jobs 3 --catalog-weights --zip
python3 -B "$S/build.py" --verify "$PKG" --zip
python3 -B "$S/check_selections.py" "$PKG"
```

`--check` 只校验源表。`--catalog-weights` 复用 [目录权重](../domains/locale_weights.tsv) 并将其保存到 `qa/zh/catalog_weights.tsv`。省略该选项会重新对全量中文包试算，结果可供比较。两种路径都使用 [版本表](../domains/locale_versions.tsv) 生成中文独立包。完整构建时，`--jobs` 控制中文回放的 JVM 数量，内存较少时可以用 1。缓存参数可省，测试输入、引擎和模型摘要变化时会另算。`--verify` 读成品内的源表和校验清单，加 `--zip` 还会逐文件比对同名压缩包。单元测试覆盖大小写、重音、同形异读、地区组合、单字出处、旧联想和文件保护。`check_selections.py` 对每个单包和建议组合核对词条集合，另测跨包联想、中文旧词表保留和冲突报告。

## 评测怎么读

1. 中文评测 分开统计单包、组合、固定常用词和同码常用词。权重试算先隔开不同包的同码词，再复查同包里的同码及长词竞争。全拼、九键、简拼和混拼分开看。相同词形在不同包中会分别测一次。
2. 外语增量 区分拟增词、已有词、双词成分和临时让位。外语回放以每个语种整批叠加为压力测试。容量已满时仅在临时副本中移出部分低权重词，代价单独计入 `slot_cost`。这个试验与实际兴趣词库的独立索引分开。单包或同语种全部选中时的原生候选结果见本次增量评测。
3. 评测汇总 为各语种代表布局。`qa/all_layouts.tsv` 列出所有外语布局，`qa/<语言>/ranks.tsv` 保留每轮排名，0 表示没有在对应窗口内命中。`qa/runtime.json` 和 `zh/evaluation/测试环境.json` 记录环境摘要。调权和回放有词条重叠，数字只反映这批测试词在当前引擎上的候选位置，不能外推真实打字准确率。
