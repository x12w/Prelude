# 内置数据文件格式

随 APK 打包的基础引擎数据，构建时由 `android/stage-assets.sh` 复制进 assets。它们不能从“我的词库”导入；可导入的词库和官方词包格式见 [词库格式说明](word-pack-format.md)。

下列 TSV 文件使用 UTF-8、LF 换行、制表符（TAB）分隔，不带 BOM。二进制索引与 ONNX 文件的格式单列在文末。拼音为无声调小写音节，音节之间一个空格，ü 写作 `v`，合法音节见 [prediction/syllables.txt](../prediction/syllables.txt)，一个汉字对应一个音节。

| 文件 | 位置 | 生成工具 |
| --- | --- | --- |
| 基础词典 `lexicon.tsv` | data/（不入库） | training/build_lexicon.py |
| 二元组 `bigram.tsv` | data/（不入库） | training/build_open_corpus.py |
| 生僻词补充表 `rare.tsv` | prediction/ | training/build_rare.py |
| 次常用词补充和调频 `common.tsv` | prediction/ | training/words/common/build.py |
| 上下文联想 `context.tsv` | prediction/ | training/build_prediction.py model |
| 简拼与混拼排序 `incomplete.tsv` | prediction/ | training/train_incomplete.py |
| 聊天词频 `chat.tsv` | prediction/ | training/chat_prior.py |
| 聊天接续 `chat-links.tsv` | prediction/ | training/chat_links.py |
| 成语与诗文 `classics.bin` | prediction/ | training/build_classics.py |
| 拆字与笔画 `shapes.tsv` | prediction/ | training/build_shapes.py |
| 笔画键盘 `strokes.tsv` | prediction/ | training/build_strokes.py |
| Android 字级重排 `candidates.onnx` | prediction/ | [旧模型投影转换](../training/daily/project.py) |
| 中英文整词模型 `daily-zh.bin`、`daily-en.bin` | prediction/ | [训练与打包](../training/daily/README.md) |
| 中文关联、简拼和整句索引 `daily-zh-links.bin`、`daily-initials.bin`、`sentence.bin` | prediction/ | [生成脚本](../training/daily/run.sh) 的 `lexical` 和 `reuse` 阶段 |
| 按键模型 `keys.onnx` | android/models/ | [按键训练](../training/daily/rotkey.py) |
| 官方词表 [official.tsv](../prediction/official.tsv) | prediction/ | 0.1.50 起内置 [PreludeWords2 第 3 版完整快照](word-pack-format.md#应用内置版本)，206 条词与读音组合 |
| 常用拼写 `spellings.tsv` | prediction/ | [规则表与签名更新格式](word-pack-format.md#常用拼写-preludespellings1)，用 training/spellings.py 校验 |
| 英文词频 / 二元组 | data/ | android/tools/build_english.py |
| 表情目录、中文触发词、补充读音 | android/emoji/ | [build_emoji.py](../android/tools/build_emoji.py) |
| 英文表情精确匹配 | android/emoji/emoji-en.tsv | [build_english_emoji.py](../android/tools/build_english_emoji.py) |
| 长句搜索索引 `sentence.bin` | prediction/ | [sentence_prior.py](../training/sentence_prior.py) |

## 1. 基础词典 lexicon.tsv

```
词<TAB>拼音<TAB>词频
了	le	2222175
银行	yin hang	123456
```

- 词频是正整数，越大越常用（引擎内部取对数）。按词频降序排列，但引擎不依赖顺序。
- 多音字每个读音一行；非首选读音的词频应明显低于首选读音（build_data.py 用 1/1000）。
- 拼音里出现 a–z 和空格以外的字符时整行跳过；拼音音节数必须等于字数。
- 约 25.5 万行，来源和许可见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)。

## 2. 二元组 bigram.tsv

```
前词<TAB>后词<TAB>次数
送	餐	1874
```

- 词必须在 lexicon.tsv 中才会生效；只保留次数 ≥ 2 的组合。
- 0.1.40 起由 CC0 语料统计（见 [corpus-replacement-2026-12-13.md](corpus-replacement-2026-12-13.md)）。

## 3. 生僻词补充表 rare.tsv

```
拼音<TAB>词 词 词 …
a ba	阿八 阿坝
```

- 按拼音字节序升序排列（引擎二分查找），每个拼音一行，同音词用空格分隔。
- 只收基础词典没有的 (词, 拼音)。不参与整句解码，只在完整拼音精确匹配时列在候选最后和展开表里；用户选过之后才像普通词一样参与解码。

### 次常用词补充和调频 common.tsv

```
词<TAB>拼音<TAB>词频
早上好	zao shang hao	2556
```

- 词频与 `lexicon.tsv` 同一刻度。基础词典已有的 (词, 拼音) 取两者中较大的词频，没有的追加在基础词典之后，参与整句、简拼和九键。
- 基础词典的行号被其他模型引用，因此不改动 `lexicon.tsv`。语料总词频保持不变。
- Android 在加载时读取，桌面和 iOS 由 `platforms/prepare.py` 并入 `pinyin.bin`。

## 4. 上下文联想 context.tsv

```
前缀<TAB>后续词<TAB>权重
!一	个	100
*	我	100
天	气	37
```

- 前缀为 `*`：句首推荐词。
- 前缀以 `!` 开头：整段短句（如只打了"一"）之后的推荐。
- 其他：光标前文字的最后 1–4 个字之后的推荐。
- 每个前缀最多 24 行，按权重降序。

## 5. 英文与表情

- `en_words.tsv`：`单词<TAB>词频`；`en_bigram.tsv`：`前词<TAB>后词<TAB>次数`，全部小写。
- `emoji.tsv` 每行是 `触发词<TAB>表情 表情 …`。保留全部规范名称，通用关联词只收录最多指向 12 个基础表情的条目。
- `emoji-catalog.tsv` 每行是 `分类序号<TAB>完整序列<TAB>基础序列<TAB>中文名称<TAB>连写读音`。分类序号为 1 到 10，0 留给最近使用。名称经过标点和数字规范化，肤色变体按基础序列归组。选择时提交完整序列，保留变体选择符与零宽连接符。
- `emoji-readings.tsv` 每行是 `连写读音<TAB>中文词`，补充普通词典可能缺少的读音。上面三张表均为 UTF-8，跳过以 `#` 开头的注释行。
- `sentence.bin` 使用大端序，文件以 `WX01` 和三个 32 位计数开头，分别给出汉字、二元组、三元组的数量。每条记录的字符编号占两字节，负对数概率乘以 16 后占一字节。前两层额外存两字节的子项数和一字节的回退代价。读取时校验规模、字表、每行编号顺序、子项计数和文件末尾。该文件由内置字表生成，不能从“我的词库”导入。

## 6. 非完整拼音排序参数 incomplete.tsv

从 Android 0.1.48 起内置的数字权重表，使用 ASCII 字符。共三行，首行为 `PreludeIncomplete1`，第二行由 `route` 和 11 个完整度分类系数组成，第三行由 `rank` 和 20 个排序系数组成。列以制表符分隔。数值必须有限且绝对值不超过 16。

字段顺序、裁剪范围和特征含义由 [IncompleteRanker.java](../android/src/com/shurufa/ime/IncompleteRanker.java) 定义，训练与推理共用。格式错误或表缺失时只使用原有排序。它随应用构建，不属于个人词库、官方词包或通用模型下载格式。详见[复现步骤](incomplete-input-ranking.md)。

## 7. 聊天词频 chat.tsv

Android 0.1.49 起随应用内置。表头依次为 `PreludeChat1`、基础词条总数、词频记录数和短回复记录数。列以制表符分隔。

- 词频行依次记录主词典的零起点索引、词的 Java 字符串校验值、总频次档位和句首频次档位。索引严格递增。
- 短回复行依次记录用空格分隔的多个词条索引、组合后的字符串校验值、整条回复的频次档位。
- 档位表示正整数计数的二进制位数。低于阈值的句首计数记为 0。索引依赖基础词典的顺序，词典改变时应重建并核验。文件损坏或不兼容时停用聊天词频，保留通用排序。

[生成脚本和数据来源](conversation-prediction.md#词频表来自哪里) · [格式检查](../android/src/com/shurufa/ime/ChatPrior.java)

## 8. 聊天接续 chat-links.tsv

首行为 `PreludeLinks1`、基础词条总数及记录数。正文每行五列，依次为前项索引、前项字符串校验值、后项索引、后项字符串校验值和对话数的二进制位数。句首用前项 `-1` 和校验值 `0` 表示。索引从零开始，校验值取 Java 的 `String.hashCode()`。同一个对话对同一接续组合只计一次，不保留对话文本。

按前项索引升序排列，组内按支持次数降序、后项索引升序。每组分别保留最多 10 个单字和 10 个词，句首分别为 32 项。至少 32 个对话支持才能入表。读取时复核词表大小、索引范围、重复、组长、档位和词条校验值。[生成规则](../training/chat_links.py)和[读取实现](../android/src/com/shurufa/ime/PredictionModel.java)

## 9. 成语与诗文 classics.bin

整数使用大端序。头部为四个 ASCII 字节 `PCL1`、4 字节记录数和 2 字节音节数。音节表按字母序排列，每项为一个长度字节和相应数量的 ASCII 字节。

每条记录前三个字节分别为类型（0 成语、1 分句、2 篇名）、优先级和字数。其后为 4 字节有符号的下一句记录号，无链接用 `-1`。再按顺序为每个字保存两个 2 字节无符号值，分别是基本汉字码位和从零开始的音节号。多音字可保留不同读音的记录。篇名指向首句，分句只能链接到同一篇中的下句。装载时建立全键、九键和文字前缀索引。[生成规则](../training/build_classics.py)和[读取实现](../android/src/com/shurufa/ime/Classics.java)

## 10. 拆字与笔画 shapes.tsv

无表头，按第一列升序排列。第一列是种类前缀和查询码，第二列为去重后的候选汉字串。前缀 `c` 表示拼音部件，`s` 表示完整笔画，`p` 表示笔画前缀。笔画字母为 `hspnz`。完整查询最多留 32 个字，前缀最多留 12 个字。用户输入的起始字母 `u` 不存入表中。[署名与改编说明](../licenses/shapes-NOTICE.txt)

`strokes.tsv` 供笔画键盘使用，每行是汉字和它的完整笔顺，按常用程度从高到低排列。读取时按前缀筛选，`*` 代表任意一笔。

## 11. Android 预测模型

- `prediction/candidates.onnx` 作为 `assets/model.onnx` 打包。沿用 4,264 项字表和原网络参数。[字级解码器](../android/src/com/shurufa/ime/Neural.java)把候选组成前缀树，分批提交，每批至多 16 条路径、160 个节点。一条路径最多看到含句首在内的 32 个标记，更长的输入用重叠窗口继续打分。
- 预览版图输入 `ids` 为一行节点编号，`depth` 是各节点在自己路径中的位置。方阵 `mask` 仅对自己和祖先取 0，其余为 −10000。`positions` 选出需要预测的父节点，`targets` 是相应输出中展平后的索引。除 `mask` 为 float32 外，以上均为 int64。输出为一维 float32 下一字对数概率，顺序与 `targets` 一致。解码器也接受仅输入 `ids`、返回每个位置全部字分数的旧模型。
- `daily-zh.bin` 和 `daily-en.bin` 使用大端 `PLW1` 文件头。其后为两字节语言代码、四字节词表长度、换行分隔的 UTF-8 词表，再接网络。0 和 1 保留给句首与未知项。中文 `PLQ3` 图支持分叉拼音候选共享上下文。英文 `PLQ1` 图按词读取。[内置模型加载器](../android/src/com/shurufa/ime/DailyWords.java)和[下载包加载器](../android/src/com/shurufa/ime/LanguageNetwork.java)分开，语言包只加载约定形状的参数。
- `daily-zh-links.bin` 的 `PLS6` 表使用主词表的 SHA-256 摘要绑定编号。包括词尾、相邻词、较早话题、重复词、额外词条和后续拼音首键分布。格式由 [DailyLinks](../android/src/com/shurufa/ime/DailyLinks.java) 校验。`daily-initials.bin` 的 `PLI1` 表为简拼按键补充统计。`sentence.bin` 的 `WX01` 表用于整句搜索，记录字及其前两字的条件分数。
- `nine-order.bin` 供 Android 与 iOS 的中文九键简拼使用，整数为大端序。`P9R2` 头后按 3～6 键的数字串依次存 299,520 个四字节表项。高 16 位校验字级候选顺序，低 16 位存四个候选下标。其后为 37,449 组数字历史，每组九个有符号字节，分别对应八个数字和结束标记，累加后除以 16 得到简拼相对全拼的对数似然比。
- `P9R3` 保留相同的基础表，再写入四字节记录数和按指纹严格递增的八字节频次记录。每条记录由 UTF-16 单元计算的 FNV-1a 值保留第 8～62 位，低八位为量化频次。新版尾段依次写入 `VOC1`、四字节词表校验值、四字节组合数和按数字编码升序排列的组合。校验值由包含末尾换行的 PLW1 词表文本按 Java 的 `String.hashCode()` 计算。每组为四字节编码和四个两字节词元编号，右侧补零。编码从 1 开始，每个数字追加三位，值为键号减 2。每个编码至多保留四组。词表不匹配时停用组合索引。兼容早期只有频次或未带词表标记的资源。见[生成器](../training/spoken/nine_usage.rs)、[读取校验](../android/src/com/shurufa/ime/NineOrder.java)和[对照测试](initials-ranking-2026-12-26.md)。
- `android/models/keys.onnx` 作为 `assets/keys.onnx` 打包。输入 `ids` 为 1 行 1 至 24 个 int64 标记。1、2、3 标识拼音、英文和九键，4 至 29 表示 a 到 z，30 至 37 表示 2 到 9。输出为最后位置的 34 项概率，按布局选择前 26 个字母或后 8 个数字。五笔使用码表。
- [构建校验表](../android/models/prediction.sha256)固定最终入包的权重、基础词典、字表和关联索引。更新任一文件时先按[复现实验](../training/daily/README.md)检查兼容性。应用内的通用重排更新仍只替换中文候选模型及对应字表。按键模型和这些新索引随应用更新。
