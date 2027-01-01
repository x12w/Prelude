# 内置数据文件格式

随 APK 打包的基础引擎数据，构建时由 `android/stage-assets.sh` 复制进 assets。它们不能从“我的词库”导入；可导入的词库和官方词包格式见 [词库格式说明](word-pack-format.md)。

下列格式描述引擎读取的原始内容。APK 内的部分文件还需先[解压](#android-安装包内的压缩)。

下列 TSV 文件使用 UTF-8、LF 换行、制表符（TAB）分隔，不带 BOM。二进制索引与 ONNX 文件的格式单列在文末。拼音为无声调小写音节，音节之间一个空格，ü 写作 `v`，合法音节见 [prediction/syllables.txt](../prediction/syllables.txt)，一个汉字对应一个音节。

| 文件 | 位置 | 生成工具 |
| --- | --- | --- |
| 基础词典 `lexicon.tsv` | data/（不入库） | training/build_lexicon.py |
| 二元组 `bigram.tsv` | data/（不入库） | training/build_open_corpus.py |
| 生僻词补充表 `rare.tsv` | prediction/ | training/build_rare.py |
| 次常用词补充和调频 `common.tsv` | prediction/ | training/words/common/build.py |
| 全拼和九键整词索引 `exact-zh.bin` | prediction/ | training/words/common/exact.py |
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


## 12. 全拼和九键整词索引 exact-zh.bin

当前版本为 `PXT2`，仍可读旧版 `PXT1`。文件头由四个 ASCII 版本字节、正文长度和正文 CRC32 组成，后两项均为大端 u32。连同文件头最多 12 MiB。下表整数均为大端。

| 顺序 | 数据 | 编码 |
| --- | --- | --- |
| 1 | 音节数和字音对数 | 各一个 u16，音节数不超过 512 |
| 2 | 搭配参数，仅 PXT2 | u16 行数。按汉字码位严格递增，每行一个 u16 码位、12 个 i8 分量、左右各一个 i8 偏置，量化倍率 24 |
| 3 | 音节 | u8 字节数和 1 至 6 个 ASCII 小写字母 |
| 4 | 字音对 | 一个 u16 汉字码位和一个 u16 音节编号，编号从 0 开始 |
| 5 | 分桶偏移 | 65,537 个 u32，相对于后面的词条区，首个为 0，末尾为词条区长度 |
| 6 | 词条区 | 每条有一个 u8 标记、一个 u8 权重，随后每个字用一个 u16 引用字音对 |

标记低四位是字数，范围是 2 到 8。其余各位依次表示基础词典或补充表已有该读音、词频或来源支持较强、可作为名词性成分、属于专业领域。专业领域位要求名词性成分位同时置位。权重是把换算后的词频按 `round(8 × log2(1 + 词频))` 压缩到 1 至 255 的整数。每桶按权重降序存放，最大 4096 字节。

旧版使用完整的 16 位字音对编号。PXT2 使用低 14 位，最多 16,384 对。第一个编号的高两位记录独立学术来源数量，最多 3。三字以上的词再用第二、第三个编号的高两位记录口语频次档和简拼重码热度，其余未用高位必须为零。简拼索引及短数字组合的整词候选在载入时派生，命中后仍须核对读音。

去掉音节分隔符后，将拼音转为九键数字。每个数字按 ASCII 字节参与 `h = 31 × h + byte`，初值为 0。取 `h × 0x9e3779b9` 的低 32 位中的高 16 位作为桶号。查询时再次逐音节核对字母、数字和显式边界。比如 `luci` 和 `lvci` 同为 `5824`，输入字母时仍可区分“鸬鹚”和“屡次”。

Android 与桌面在内存中保存词条区。轻量原生资源在启动时验证整表，保留字音表、偏移、分桶校验值和只读文件句柄，每次仅读取对应桶。旧资源可缺省整词表。安装新资源时拒绝损坏或错配的文件，已启用的资源继续可用。生成与验证步骤见[中文补充词表](../training/words/common/README.md)。

## 13. 九键短码与短语

以下文件采用大端整数，配套模型的字表或词表变化后需重新生成。旧版只含数字简拼模型和排序表的资源仍可使用。短码和短语表只参与无上文预测。用户的按键、候选和历史不会写入这两张表。

- **短码 `nine-short.bin`** 使用 `P9S3`。四字节版本号后依次是 u32 文件总长度、u32 CRC32（从第 12 字节偏移开始）、u32 字表标识、两个 u16 分区行数。字表标识按含首个占位符的 4,096 个字符计算 Java `Arrays.hashCode(char[])`。两区各按无符号键值严格递增。键值从 1 开始，每个数字左移累积三位并加上数字减 2 的值，长度为 3 至 6。文件上限 2 MiB。
- 第一区每行 264 字节。u32 键值和 u32 排序信息之后有 16 条路径，每条为六个 u16 字符编号和一个 f32 对数分数，未用位置补零。三、四位组合沿用上一版整句模型和配套排序，兼顾高频短语的稳定性。
- 第二区每行 40 字节。u32 键值之后是 24 个 12 位字符编号，每两个合用三字节，高位在前。按输入长度依次取完整路径，剩余编号为零。它提供新版模型计算的其他整句读法。两区都会逐位校验字符与键码是否相容。
- **九键全拼搭配 `nine-spans.bin`** 由轻量原生引擎可选加载。版本号 `P9G1` 后为 u32 记录数、u32 CRC32（从第 12 字节偏移开始）。每行 8 字节，按七字节指纹严格递增，共 1～8,192 行。指纹为四个基本汉字依次按 UTF-16 码元计算的 64 位 FNV-1a 的高 56 位，末字节保存支持消息数除以 3 后取自然对数再乘 16 的正整数近似值。仅给无上文、等长、完整的多词路径加相对分，修正量限制在 ±4。见[数据生成与校验](../training/spoken/nine_rebuild.md)。
- **短语 `nine-phrases.bin`** 使用 `P9C2`，读取时也支持 `P9C1`。版本号后为 u32 行数、u32 CRC32。新版接着写入 u32 正文字节数。正文从 u32 词表标识开始，CRC32 覆盖完整正文。每行依次为 u32 键值、三个 u8 权重（独立短语、开头、结尾）与一至六个大端 u16 词表编号。编号范围为 2 至 16,383。新版把行内最后一个编号的最高位置 1，省去尾部填充。旧版无结束标记，编号不足六个时在尾部补零，每行固定 19 字节。数字键的编码同上，长度 2 至 10，两位组合只能用作片段。词表标识从零开始，以 31 为乘数，按词表顺序逐个累积 UTF-16 码元及每词末尾的换行符，保留低 32 位。首尾片段按出现次数计，独立短语同时参考分句、整条消息和首尾频次。权重为相应统计量加一取自然对数后乘 16 的量化值。独立短语权重达到 31 时可参与整句排序。1 至 30 用于五至十字的补充短句，只按独立分句出现次数量化。补充短句不能改变高频短语的排序和分差，也不参与全拼预测。同码按独立短语权重降序，最多 13 行。组合时核对实际重叠的汉字和整条读音。见[生成器](../training/spoken/nine_phrases.rs)和[短码导出](../training/spoken/NineOrders.java)。

## Android 安装包内的压缩

从 Android 0.2.21 起，`exact-zh.bin`、`rare.tsv`、`lexicon.tsv`、`common.tsv` 和 `hw.bin` 保留原文件名，在 APK 中用 `PBA1` 封装。基础词典和生僻词表按读音分组，整词索引按字音编号排序后压缩，手写模型使用特征编号差分。构建脚本在打包前校验原文件，并在打包后使用应用的解码器比对所有字节。原文件的 SHA-256 适用于解码后的内容。桌面端、训练工具及独立下载的资源沿用原格式。

加入语义和主题模型后，又为 `model.onnx` 及九项索引和文本资源增加了两种通用编码：

- 类型 5 用于 `model.onnx`。浮点数按字节位次分为四列，每列依次为 4 字节压缩长度和 zlib 数据。
- 类型 6 用于 `sentence.bin`、`daily-zh-links.bin`、`nine-short.bin`、`nine-phrases.bin`、`topics-zh.bin`、`classics.bin`、`context.tsv`、`chat-links.tsv` 和 `shapes.tsv`。内容依次为 1 字节 LZMA 参数 `(pb × 5 + lp) × 9 + lc`、4 字节压缩长度和带结束标记的原始 LZMA1 数据。

LZMA 比 deflate 省空间，但解码更慢，因此只用于节省明显的资源。编码使用 Python 标准库的 `lzma` 模块，解码器是 [BundledLzma.java](../android/src/com/shurufa/ime/BundledLzma.java)，不需要额外依赖。通过 `ModelAssets.open` 或 `ModelAssets.bytes` 读取即可得到原始内容，不要直接从 `AssetManager` 打开这些文件。

文件头依次为 4 字节 ASCII 标识 `PBA1`、1 字节类型、4 字节原始长度和 4 字节原始 CRC32。多字节整数使用大端序。类型 1 至 4 依次表示整词索引、生僻词表、常用或基础词表、手写模型，类型 5 和 6 见上文。每个文件解压后最多 16 MiB。编码器见 [pack_assets.py](../android/tools/pack_assets.py)，文件头和校验的读取见 [BundledData.java](../android/src/com/shurufa/ime/BundledData.java)，类型 1 至 5 的解码见 [BundledCodecs.java](../android/src/com/shurufa/ime/BundledCodecs.java)，构建检查见 [VerifyAssets.java](../android/tools/VerifyAssets.java)。

首次加载中文整词索引时，应用会尝试将解压后的 `exact-zh.bin` 写入应用私有缓存。缓存只包含随 APK 分发的整词索引，约 12 MiB。每次读取都会比对当前安装包给出的长度和校验值。缓存被清理、损坏、过期或无法写入时，应用可直接从 APK 还原索引。
