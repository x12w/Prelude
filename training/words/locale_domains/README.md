# 多语言兴趣词库

这里维护 2026 年 12 月 17 日的中文、英语、日语、韩语、西班牙语、法语、德语、葡萄牙语和俄语补充词表。按游戏、爱好和使用地区选用，默认不启用。构建和评测都在本地完成，不改客户端、已有中文库、签名语言包或发布目录。

成品在 [多语言兴趣词库](../../../output/locale-domains-2026-12-17/使用说明.md)。先看 [选包目录](../../../output/locale-domains-2026-12-17/选包目录.tsv)，同一个游戏的各地用词可以按 [同主题查词](../../../output/locale-domains-2026-12-17/同主题查词.tsv) 查找。此前的 [中文词库](../domains/) 有独立 ID，本批只在专题表引用，不重复分发原包。

## 按需提取

在项目根目录运行。命令中的输出目录须为新名称，生成的文件不会覆盖原词表。

```sh
S=training/words/locale_domains
PKG=output/locale-domains-2026-12-17
python3 -B "$S/build.py" --verify "$PKG" --zip
python3 -B "$S/select_packs.py" --source "$PKG" --out output/my-interest-words \
  bundle-zh-naruto ja-genshin en-gbcraft es-lollat
```

- `selection.json` 记录所选包。`词条.tsv` 保留原文、输入码、领域、地区、解释和词形链接。重复指定同一包只处理一次。各语言的文件分开写入。
- 中文直接使用 `zh/personal.tsv`，或从成品的 `zh/packs`、`zh/bundles` 取单个文件。已有个人词表时，可在命令中加 `--existing 路径/原词表.tsv` 指向原有 PreludeWords1 文件。已有行和读音优先，新增词按权重取舍，同权保留先选项。新增内容时默认递增版本。冲突见 `zh/同形异读.tsv`。超过 5,000 词或 512 KiB 会报错，不截断。
- 外语输出所选包相对基线的增量和联想，文件名与各自构建器一致。单靠这些文件不能替换语言包。`inventory.tsv` 区分直接选择和联想引用。例如日语原神词包的「聖遺物 → 厳選」只补所需的词，不导入另一整个游戏词包。`transitions.tsv` 保留暂缓和已有的词对。
- 组合表区分各个地区，但手选允许自行搭配。若两套术语有不同含义，建议分别提取。例如只选英式钩针 `en-gbcraft`，或只选美式 `en-uscraft`。外语子集沿用整批试算建议，单独载入一个子集的排名还需实际回放。

## 维护数据

所有源表用 UTF-8、NFC、LF 和制表符，无 BOM。首行是表头。只在这里编辑，重新构建后再使用输出。源表和成品的 `data` 目录一一对应。

|源表|用途|
|---|---|
|[catalog.tsv](catalog.tsv)|标识、语言、使用范围、分类、本地名称、中文名称、适用场合、来源 ID|
|[terms.tsv](terms.tsv)|一行一个包内词形。`word` 有读音或词典拼写，`pair` 表示双词联想候选，`phrase` 和 `form` 保留暂时无法直接输入的写法。`tier` 是 1 到 3 的编辑优先级，3 最高|
|[ja_pairs.tsv](ja_pairs.tsv)|日语单独记录前词与后词，不要求日语句子本身带空格|
|[groups.tsv](groups.tsv)|同语种组合。地区包可以与该语言的跨地区词包搭配。拉美范围可与当地西语搭配，西班牙版另选|
|[scopes.tsv](scopes.tsv)|每个范围的说明和示例。`es-419` 指拉美西语范围，`en` 等语言级标记表示未限定单个国家|
|[topics.tsv](topics.tsv)|按同一作品或用途关联不同语种，以及此前的中文包 ID|
|[usage.tsv](usage.tsv)|按交流场景和交谈对象记录语气、时机与容易误会的地方。使用已有词形和链接，随所选词包提取|
|[contrasts.tsv](contrasts.tsv)|成对说明地区词、不同场景、同形异义和相近说法。左右两边引用实际分包与词形|
|[sources.tsv](sources.tsv)、[evidence.tsv](evidence.tsv)|按网址摘要关联公开词形。每个包内词形最多两个链接，位置区分标题和公开摘录|

整理时参考当地游戏公告、玩家与同好讨论、公共机构、媒体和词典。外链只用于回查，不分发整篇帖子或评论。中文、日文和韩文使用连续字串匹配，其他语言要求词边界。单字用例只在核对上下文后标为核读。字面出现不能证明流行度或准确释义。没有对应链接的词形另标为人工整理。原写法独立于检索键，不能用去掉重音后的键序来去重。

例如，《英雄联盟》在[西班牙版本](https://www.leagueoflegends.com/es-es/news/game-updates/patch-26-1-notes/)和[拉美版本](https://www.leagueoflegends.com/es-mx/news/game-updates/patch-26-1-notes/)中对上路的用词不同。日语的「譲」「求」按[周边交换帖的习惯](https://news.mynavi.jp/article/20250507-3198988/)解释。中文火影手游玩家的[对战玩笑](https://www.bilibili.com/video/BV1DrUsB3EHY/)只进手游包。英式和美式钩针的同名缩写根据[针法体系](https://www.knitpro.eu/en/usa/blog/uk-vs-us-crochet-terminology)另列。

## 复现与复核

本次在 Linux 上用 Python 3.14、JDK 21 和 OpenSSL 3.6 运行。`java`、`javac` 与 `openssl` 需要在命令搜索路径中。Python 脚本直接复用本项目的 `training/languages` 和 `training/words/domains`。完整回放还依赖 `data`、`prediction`、Android 源码、`android/jvmtest/onnxruntime-1.20.0.jar`、`server/words/releases/languages-beta-6` 历史快照和 `server/words/words-signing-pub.pem` 公钥。离线复核历史签名时允许清单已过有效期，不读取签名私钥。

```sh
S=training/words/locale_domains
python3 -B "$S/build.py" --check
(cd "$S" && python3 -B -m unittest test_locale)
PKG=output/locale-domains-rebuilt
python3 -B "$S/build.py" --out "$PKG" --cache /tmp/locale-domain-replay-cache --jobs 3 --zip
python3 -B "$S/build.py" --verify "$PKG" --zip
python3 -B "$S/check_selections.py" "$PKG"
```

`--check` 只校验源表。完整构建时，`--jobs` 控制中文回放的 JVM 数量，内存较少时可以用 1。缓存参数可省，测试输入、引擎和模型摘要变化时会另算。`--verify` 读成品内的源表和校验清单，加 `--zip` 还会逐文件比对同名压缩包。单元测试覆盖大小写、重音、同形异读、地区组合、单字出处、旧联想和文件保护。`check_selections.py` 对每个单包和建议组合核对词条集合，另测跨包联想、中文旧词表保留和冲突报告。

## 评测怎么读

1. [中文评测](../../../output/locale-domains-2026-12-17/zh/evaluation/评测报告.md) 分开统计单包、组合、固定常用词和同码常用词。权重试算先隔开不同包的同码词，再复查同包里的同码及长词竞争。全拼、九键、简拼和混拼分开看。相同词形在不同包中会分别测一次。
2. [外语增量](../../../output/locale-domains-2026-12-17/外语增量.tsv) 区分拟增词、已有词、双词成分和临时让位。外语回放以每个语种整批叠加为压力测试。容量已满时仅在临时副本中移出部分低权重词，代价单独计入 `slot_cost`。正式接入时需另行选择增量或增加独立存储层。
3. [评测汇总](../../../output/locale-domains-2026-12-17/评测汇总.tsv) 为各语种代表布局。`qa/all_layouts.tsv` 列出所有外语布局，`qa/<语言>/ranks.tsv` 保留每轮排名，0 表示没有在对应窗口内命中。`qa/runtime.json` 和 `zh/evaluation/测试环境.json` 记录环境摘要。调权和回放有词条重叠，数字只反映这批测试词在当前引擎上的候选位置，不能外推真实打字准确率。
