# 简体中文分领域词库

首批数据整理于 2026 年 12 月 17 日。这里保存词源、公开用例、中文释义和离线校验工具。词包使用项目现有的 [PreludeWords1 格式](../../../docs/word-pack-format.md)，只在用户选择后生效。脚本在本地运行，不改应用、内置词典和官方更新服务。

## 12 月 28 日增补

基础目录现有 257 个词包和 91 个组合，含 28,961 行拼音词、25,522 个不同词形及 1,875 条附录写法。这一轮新增 32 个包，给 8 个原包补词并更新版本。新增词都能从词形回查场景、释义和公开出处。游戏的预告、报名、测试与公测见[近期动态](../locale_domains/social/events.tsv)。

- 网文的 `novel-all` 组合包含基础目录的 17 个包。原 `web-fiction` 继续收录书荒、追更和书架交流。起点、番茄与晋江各有独立包。跨平台同形词的补充用法见[复用词义](../locale_domains/social/reuse.tsv)。
- 加上扩展目录的 `zh-snovel` 共 18 个网文主题。可用 [social.py](../locale_domains/social.py) 的 `--out` 选项导出中文网文合集。保留已有个人词库时先合并再导入。「入V」「1V1HE」等写法单独列出，不进入纯拼音文件。
- [九语社交用语](../locale_domains/README.md)提供两套目录共用的去重、用法对照和中文续接样本。按主题查看[本轮补充](../locale_domains/social/segments.tsv)，选择时以 `pack` 列为准。

## 查看、构建和校验

从项目根目录执行。词源已标注拼音，生成包只需 Python 3.9 以上、项目的 `training/build_prediction.py`、音节表与四份对照词表。

```bash
src=training/words/domains
work=$(mktemp -d)
python3 -B "$src/domain.py" list
python3 -B "$src/domain.py" build "$work/dicts"
python3 -B "$src/domain.py" verify "$work/dicts"
python3 -B "$src/domain.py" verify "$work/dicts/bundles/naruto-speech.tsv"
python3 -B "$src/test_domain.py" -v
```

构建目录须为空。`packs/` 和 `bundles/` 里的 TSV 可供“我的词库”导入。根目录的清单和索引供人阅读，`data/` 逐字节复制下列七份源表。`catalog.json` 收录包 ID、成员、数量、例词、相对路径、版本、文件摘要、正文摘要和对照词表摘要。构建不会改写已有词源。

## Android 应用中的选择

用户在[兴趣词库](../../../docs/interest-dictionaries.md)中选择单个词库或组合。无需先合成个人包。两种 APK 构建都调用 `stage_android.py`，使用同一套 `Lexicons` 校验和 `encode` 编码。可以单独检查构建结果。

```bash
stage=$(mktemp -d)
python3 -B training/words/domains/stage_android.py "$stage/interests" --locales
```

0.2.7 起的基础目录在 `interests/catalog.tsv`。多语言版本另带 `interests/locales.tsv`，使用 `stage_android.py --locales` 构建。后者读取 [多语言词库源表](../locale_domains/README.md)，以 `locale_weights.tsv` 中复核过的拼音冲突权重生成 197 个中文扩展包，以各语种的拼写、读音和搭配生成 569 个其他语言包。保存或修改读音后，应重新复核冲突表。两个目录收录浏览目录、版本、文件大小与摘要、少量示例和组合成员。完整词条和释义只进独立下载包。用例、来源表和 `extras.tsv` 留在仓库中。更新时保留原 ID，应用用它恢复选择。已下载的词库可离线开关或删除。

扩展目录由 [locale_feed.py](locale_feed.py) 生成。它使用多语言源表的固定 ID、原词和读音。中文部分保留此前 195 个包的原词和权重，另对新增词做同码回放。遇到不同拼音时先复核 [locale_weights.tsv](locale_weights.tsv)。外语搭配补齐必要的组成词，日语同形多读按读音区分。独立索引叠加在当前语言上，不替换基础模型词表。572 个扩展包还带有 1,399 条特殊写法和 4,641 条短语，供用户确认后加入快速输入。基础目录的 257 个中文包沿用原有格式。

扩展包默认为第 1 版。[locale_versions.tsv](locale_versions.tsv) 只列出另行指定版本的包，每行一个 ID、一个制表符和一个十进制正整数。比如更改 `fr-groupe` 的词条、搭配、释义或快捷短语时，把该 ID 的版本从 1 提升到 2。应用的示例目录和签名工具共用此表。其他包保留各自的版本号，下一次检查只需获取新目录，待用户确认后再下载发生变化的包。后续生成必须传入 `--previous` 并保留 `--locales`。

### 生成和复核更新目录

使用 OpenSSL 和 P-256 签名密钥。下例只在临时目录中生成测试密钥与快照，不会联网。应用正式构建只信任内置公钥。字段、包体和上限见[兴趣词库格式](../../../docs/word-pack-format.md#兴趣词库-preludeinterests1)。

```bash
src=training/words/domains
tmp=$(mktemp -d)
openssl ecparam -name prime256v1 -genkey -noout -out "$tmp/test.pem"
openssl pkey -in "$tmp/test.pem" -pubout -out "$tmp/test.pub"
python3 -B "$src/interest_feed.py" "$tmp/beta-1" --sign "$tmp/test.pem" --channel beta --serial 1 --min-app 62 --locales
python3 -B "$src/interest_feed.py" "$tmp/beta-1" --verify "$tmp/test.pub" --channel beta
python3 -B "$src/test_interest_feed.py" -v
```

每个快照包含 `manifest.json`、按摘要命名的 `.catalog` 和一组 `.pdi`。生成后续版本时传入 `--previous "$tmp/beta-1" --serial 2`，写到新目录。更改词条、读音、权重或释义时递增相应词库版本。仅调整标题或组合时，递增目录序号即可。旧条目下架后保留已安装内容。需要停止使用问题文件时传入 `--revoke 文件摘要`，并从本次目录移除该文件或换成更高版本。撤回列表向后继承。默认清单有效期为 180 天，过期后需重新签发更高序号才能下载，已验证的本地词库仍可离线使用。

## 编辑源表

统一使用 UTF-8、LF 和制表符。首行为字段名。每个包 ID 由小写字母、数字和段间短横线组成。保留已有 ID，方便后续按领域更新。

| 文件 | 如何维护 |
| --- | --- |
| [catalog.tsv](catalog.tsv) | 每个独立包一行。依次写 ID、分类、标题、简介、检索标签、参考资料 ID 和版本。多标签和多个来源用半角空格隔开。 |
| [terms.tsv](terms.tsv) | 每行写包 ID、词、无调拼音、权重、场景和层级。每个词 2 至 8 个基本汉字，每字一个小写音节，用空格隔开，ü 写作 v。包内按字面去重。 |
| [extras.tsv](extras.tsv) | 保存包 ID、原写法、场景和另存原因。混写、符号、单字、超长词和基本区外汉字原样保留，不强行转写。 |
| [sources.tsv](sources.tsv) | 每个公开链接一行。ID 取 `ref-` 加网址 UTF-8 字节 SHA-256 的前 12 个十六进制字符。其余字段是平台、资料用途、简短说明和网址。 |
| [evidence.tsv](evidence.tsv) | 用包 ID 和词条关联公开用例的来源 ID，注明在标题、正文或公开摘录中命中，以及有无字形、大小写、空格或标点差异。玩家口语与同好口语两类连同扩展写法都要有用例。 |
| [glossary.tsv](glossary.tsv) | 每个包内按词条记一条中文释义。火影手游四个口语包及其扩展写法全部配有释义，其余按需要补充。 |
| [bundles.tsv](bundles.tsv) | 组合 ID、标题和以半角空格隔开的独立包 ID。不嵌套组合。 |

A、B、C 分别表示核心、补充和谨慎收录。权重是编辑给出的 1 至 100 的排序参数，综合考虑词长、基础词表覆盖、同音冲突、九键冲突和实测排名。层级、用例数和权重都不能换算为平台词频。

普通专题按资料和使用场景编选。口语类另做逐词核对，保留词条、用例位置、匹配方式和公开链接。链接能说明写法曾出现，无法用来认定梗的首创者或流行度。来源可能转为登录可见或失效。新增用例需先读上下文，确认对应的游戏、词义和写法。构建只检查本地关系，不在线重抓或保存用户主页和评论全文。

## 合成个人包

下例把火影手游与王者荣耀合在一起，再演示如何保留项目示例个人包的三个原词。每条命令都输出到新文件。

```bash
src=training/words/domains
work=$(mktemp -d)
python3 -B "$src/domain.py" merge naruto-all honor-all --out "$work/games.tsv"
python3 -B "$src/domain.py" merge naruto-all honor-all --existing prediction/examples/v1.tsv --out "$work/with-personal.tsv"
python3 -B "$src/domain.py" verify "$work/with-personal.tsv"
```

- 已有个人包中的词、拼音、权重、相对顺序均保留。重复合入同一内容，默认版本不变。有新增词时，在旧版本上加一。
- 新选词包的同形词取权重较高项，权重相同按独立包目录顺序决定。同形异读会提示所选拼音。比如柯南同好说的“平和”读 ping he，立直麻将里的“平和”读 ping hu。
- 去重后超过 5,000 词或文件超过 512 KiB 会报错，原文件不变。只替换先前选择的领域且不打算保留旧包时，可省略 `--existing` 并用 `--version` 指定高于已装包的版本。
- 新构建的组合默认取成员版本的最大值。更新时要检查组合内容变动和上次实际分发的版本，必要时显式递增版本，避免同版本不同摘要。

## 离线回归

另需 JDK 及仓库已有的 JVM 测试依赖、中文模型和官方词包。在全新构建目录上执行。可用 `--cache` 指向自己的临时目录，以便只重测变化的文件。

```bash
src=training/words/domains
work=$(mktemp -d)
python3 -B "$src/domain.py" build "$work/dicts"
python3 -B "$src/qa.py" "$work/dicts" --jobs 2 --cache "$work/cache"
```

[DomainEval.java](DomainEval.java) 通过应用的 WordPack 解析和合并词包，用现有 JVM 中文引擎对比加载前后排名。每次清空上下文。除全拼、九键全码、首字母简拼和首音节全拼加简拼外，还会对全拼和九键前五遗漏做分音复查。固定常用词与同码竞争词单独统计。缓存按包摘要、参数、运行时、编译产物及模型文件摘要区分。

`evaluation/` 保存分包结果、遗漏、常用词变动、压缩逐词记录和测试环境。普通构建和评测都不发布文件。
