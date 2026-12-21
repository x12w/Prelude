# Prelude / 闻弦 · 词库格式说明

**桌面版**　在「短语与记录 → 个人词库」导入 [v1.tsv](../prediction/examples/v1.tsv)，先核对预览再应用。可在全键拼音的预测设置中停用个人词库。升级和导出见[桌面版指南](desktop.md#语言包词库和短语)。简码和选词历史使用独立 TSV 格式。

**Android**　要给自己的键盘添加术语，生成 **PreludeWords1** 文件，在 **预测引擎 → 简体中文 → 我的词库** 导入即可。只有维护官方更新服务时才需要下面的签名清单和增量格式。

| 用途 | 文件 | 谁来读取 |
| --- | --- | --- |
| 编辑词源 | [v1.txt](../prediction/examples/v1.txt) 等 UTF-8 文本 | [生成工具](../training/build_prediction.py) |
| 自用、分发或文件夹同步 | `PreludeWords1`，示例 [Prelude.tsv](../prediction/examples/Prelude.tsv) | “我的词库”文件选择器、跟踪任务 |
| 官方新词 | `PreludeWords2` 完整快照和增量，外加签名清单 | “词库更新 → 官方新词” |
| 兴趣词库 | `PreludeInterests1` 签名目录及 `PreludeInterest1`、`PreludeInterest2` 单包文件 | Android 0.2.7 起的「兴趣词库」 |
| 常用拼写 | [spellings.tsv](../prediction/spellings.tsv) 或 v2 签名清单里的 `spellings` | Android 0.1.43 及以上版本的全键与九键 |
| 构建时数据 | `lexicon.tsv`、`bigram.tsv`、`context.tsv` 等，格式见[内置数据文件格式](builtin-data-formats.md) | 随应用打包的基础引擎，不能直接从“我的词库”导入 |

Android 的[兴趣词库](interest-dictionaries.md)按领域下载和校验，组合只记录成员 ID。个人文件的大小和条数限制保持不变。

## 生成一份可导入的文件

在仓库根目录使用 Python 3。下面的示例都已标好读音，生成时只需标准库。

```bash
work=$(mktemp -d)
python3 -B training/build_prediction.py pack prediction/examples/v1.txt "$work/Prelude.tsv" --version 1
cmp prediction/examples/v1.tsv "$work/Prelude.tsv"

# 把词源更新为包含原有 3 词及新增 6 词的完整列表
python3 -B training/build_prediction.py refresh prediction/examples/v2.txt "$work/Prelude.tsv"
cmp prediction/examples/v2.tsv "$work/Prelude.tsv"

# 再执行一次，内容未变，应显示 unchanged 2
python3 -B training/build_prediction.py refresh prediction/examples/v2.txt "$work/Prelude.tsv"
```

`v1.tsv` 和 `v2.tsv` 分别是**内容版本** 1 和 2，二者的**文件格式**都是 `PreludeWords1`。首发可指定正整数版本。后续请保留上次的输出文件，用 `refresh` 校验旧文件头、条数和摘要，再按正文是否变化决定是否递增版本。输出不存在时从版本 1 开始。源文件和输出文件必须分开。

### 如何写词源

推荐一行一个词，用真实的制表符（TAB，`0x09`）分列。下例显式指定读音和权重。

```text
星河工坊	xing he gong fang	95
语音画布	yu yin hua bu	85
端云协同	duan yun xie tong	80
```

- 三列依次为词、拼音、权重。只有前两列时，权重默认为 30。
- 不写拼音时，可在同一行用空格分隔多个词。自动注音优先查询内置纠音表，其他词需要 `pypinyin`。人名、地名和多音字建议显式标注。
- 词源可带 UTF-8 BOM。生成器忽略空行和首个非空白字符为 `#` 的行，去掉行首行尾空白。输出包不接受注释、BOM 或空行。
- 每次提供完整词表。只给新增词会让旧词从该扩展包消失。可参考[从公开文本筛选新词](prediction-updates.md#维护者如何添加词)。

## 个人词库 PreludeWords1

文件采用 UTF-8 无 BOM 编码，使用 LF（`0x0a`）换行，最后一行也要换行。首行 4 列，其余每行 3 列。以下是可以逐字节复现的 [v1.tsv](../prediction/examples/v1.tsv)。

```text
PreludeWords1	1	3	6b82320b759474ad2a645398107680f6128b32260f0855c20b3cac6f5f998515
星河工坊	xing he gong fang	95
语音画布	yu yin hua bu	85
端云协同	duan yun xie tong	80
```

| 字段 | 约束 |
| --- | --- |
| 格式标识 | 首列固定为 `PreludeWords1`，大小写敏感 |
| 版本 | 1 至 2,147,483,647，与应用版本号独立 |
| 条数 | 1 至 5,000，等于实际正文行数 |
| 正文 SHA-256 | 首个 LF 之后的所有字节，含末尾 LF，计算为 64 位小写十六进制字符串 |
| 词 | 2 至 8 个基本汉字（U+4E00 至 U+9FFF），同一包中同一词只出现一次 |
| 拼音 | 每字一个小写无声调音节，用单个半角空格分隔，ü 写作 `v`，音节须在[音节表](../prediction/syllables.txt)内 |
| 权重 | 1 至 100 的整数，影响候选排序，无法保证首选 |

输入法把 `nue` 和 `lue` 视为全拼。制作词库时仍用 `nve` 和 `lve`，例如「虐待」填 `nve dai`，「攻略」填 `gong lve`。同一个词和读音只需收录一次。

整数使用十进制数字，不带符号和前导零。含文件头的总大小最多 512 KiB（524,288 字节），文件头最长 120 个字符，每条正文最长 80 个字符。读音与词义需要人工核对。更改行序、空格或换行方式都会改变摘要。

```bash
tail -n +2 prediction/examples/v1.tsv | sha256sum
# 6b82320b759474ad2a645398107680f6128b32260f0855c20b3cac6f5f998515
sha256sum prediction/examples/v1.tsv
# a36259dd62086a6e7c299ec9f46d56ecbfb2e569700e507dfad64ac432627a21
```

第一条校验正文，第二条校验含头部的整个文件。个人包的正文摘要用于发现误改或损坏，不能证明发布者身份。请只导入或跟踪可信来源。

### 导入、升级与排错

1. 选 **选择词库文件**（已导入后为 **更换词库文件**），确认版本、词数、摘要及示例。单次导入可以使用任意文件名。
2. 需要同步时选 **导入并跟踪**。如果同步工具会把旧文件删除再新建，选 **选择更新文件夹**，在专用文件夹顶层只放一份名为 `Prelude.tsv` 的文件，注意大小写。系统授予整个目录的读取权限，应用只按名称定位目标，不递归读取子目录。
3. 点 **立即检查更新** 验证。更高版本且格式和校验通过时整包替换，内置词库和个人训练记录保留。与官方新词重名时优先采用个人词库的读音和权重。
4. 版本相同且摘要相同表示无需更新。低版本、同版本不同摘要、格式错误、读取失败均保留可用副本。确需从更低版本重新开始，可先 **移除我的词库**。仅 **停止跟踪** 会释放读取授权并保留本机副本。

遇到“词库校验失败”时，先检查编辑器是否自动转换为 CRLF、追加空行或把 TAB 换成空格。建议重新从词源生成。遇到“词条重复或拼音格式错误”时，检查同词重复、音节个数、声调和连续空格。

## 兴趣词库 PreludeInterests1

客户端从 `/prelude/interests/v1/<channel>/manifest.json` 获取签名信封。信封含 `keyId`、Base64 编码的 `payload` 和 `signature`。对解码后的原始负载做 ECDSA P-256 / SHA-256 验签。负载包含 `format=PreludeInterests1`、`channel`、`serial`、`minApp`、`issued`、`expires`、`revoked`、`size` 和 `sha256`。时间用 Unix 秒。相同序号只接受同一份信封。

1. 按清单中的字节数和 SHA-256 校验 `<sha256>.catalog`，上限 256 KiB。目录采用 UTF-8、LF，以制表符分隔。第一张表是词库 ID、分类、标题、简介、标签、版本、条数、文件大小、文件摘要和最多三个示例。第二张表是组合 ID、标题和成员 ID 列表。应用自带的初始目录使用相同格式。
2. 仅在用户确认后获取所选的 `<文件摘要>.pdi`。首行是 `PreludeInterest1<TAB>词库ID<TAB>正文长度<LF>`。正文长度按字节计算，紧接着放一份完整的 PreludeWords1 文件，再按行附上可选的 `词条<TAB>释义<LF>`。每条释义必须引用正文中的词条，同一词条至多一条释义。
3. 整个文件上限 512 KiB、5,000 词。基础目录最多 512 个独立词库。两个目录合计上限为 1,024 个词库、8 MiB、100,000 条。更新正文或释义需增加该词库版本。检查版本只获取签名清单及有变化的目录。安装前校验文件摘要、ID、版本、词数、示例与正文。撤回按完整文件的摘要生效。

多语言扩展沿用同一份签名清单。可选字段 `localesSize`、`localesSha256` 必须同时提供。对应的 `<localesSha256>.catalog` 最多 512 KiB、768 个词库，第一张表在已有十列后追加 `locale` 和 `zhTitle`。地区标签可写作 `en-GB`、`es-419`、`zh-Hans-CN`。语言取地区标签的第一段，必须与词库 ID 的语言前缀相同。每个组合的成员必须属于同一种语言。客户端分别校验两份目录，再检查合并后的重复 ID、总大小和总词数。旧客户端仍然使用基础目录。

多语言目录中的简体中文正文仍然采用 `PreludeInterest1`。其他语言使用 UTF-8、LF、制表符分列的 `PreludeInterest2`。

| 记录 | 列顺序 |
| --- | --- |
| 第 1 行 | `PreludeInterest2`、词库 ID、地区标签、版本、词数、搭配数 |
| 接下来的各个词条 | 原词、输入读音、权重档位（1 至 3）、中文注释（空注释写作 `-`） |
| 随后的各个搭配 | 前词、后词、权重档位（1 至 3） |

日语用假名标示读音。其他语言保留字母重音、大小写或本地文字。中文拼音权重与外语档位分别解释。安装后不能用相同 ID 更改语言或地区。组合只包含 ID。原始例句和来源材料留在训练目录。

仅多语言扩展目录下的单包文件可以在正文、释义和搭配之后追加一段 `PreludeShortcuts1`。独立的词数、搭配数、中文 PreludeWords1 正文长度都不包含此段。整个 `.pdi` 的文件大小和 SHA-256 覆盖此段。

| 行 | 内容 |
| --- | --- |
| 段首 | `PreludeShortcuts1<TAB>记录数<LF>`，有此段时记录数取 1 至 256 |
| 每条记录 | `类型<TAB>原文<TAB>说明<LF>`。类型 `phrase` 表示含半角空格的短语，`form` 表示特殊写法。缺少说明时用 `-` |

原文非空、两端无空格、同包不重复，最长 80 个 UTF-16 代码单元，说明最长 512 个。禁止控制字符、格式控制符和半角空格以外的空白字符。客户端只在用户确认后把原文保存为「快速输入」。此段不参与拼音解析、按键预测或拼写纠错。

制作可手动导入的文件时，使用[领域词库生成工具](../training/words/domains/README.md)生成的 `packs/*.tsv` 或 `bundles/*.tsv`。`.pdi` 由应用的兴趣词库管理器读取。

## 官方新词 PreludeWords2

以下为发布服务与客户端的约定。用户导入入口只接受上面的个人格式。

### 应用内置版本

0.1.50 把第 3 版的[完整快照](../prediction/official.tsv)和[拼写规则](../prediction/spellings.tsv)放入 APK，分别含 206 条词与读音组合、50 条规则。两份文件与已验签的快照和配套规则按字节一致。更新内置版本时应一起核对文件和 [OfficialWords.java](../android/src/com/shurufa/ime/OfficialWords.java) 中的 `BASE_SHA` 和 `BASE_RULES`。两种构建都会检查待打包文件，摘要不符时停止。启动时也会校验 APK 中的内容。

- 应用升级后，保留高于内置版本的已安装 v2 快照。旧版 v1 和不高于内置版本的副本由内置版本接替。保留用户的订阅、频道和撤回记录。切换内置版本会清除旧的清单缓存标识。
- 开启联网检查后，低于内置版本的快照不会覆盖当前内容。同版须核对摘要、字节数、条数和配套规则摘要，校验通过后无需重新下载。更高版本可从 APK 内的快照合并增量，失败时再请求完整快照。
- 回退时优先选可用的上一个下载版本，再尝试内置版本。签名清单已撤回的快照不能继续充当回退目标。内置版本变化不授予联网权限，也不改动用户词库。

### 完整快照

首行是 `PreludeWords2<TAB>版本<TAB>条数`。正文每行 4 列，沿用个人包的词、拼音和权重约束，末列 `since` 为该词与读音组合第一次出现的内容版本。示例为内容版本 2。

```text
PreludeWords2	2	3
班味	ban wei	60	1
搭子	da zi	50	1
新质	xin zhi	45	2
```

- 完整快照为 UTF-8、无 BOM、LF 结尾，含头部最多 512 KiB。文件头和正文行各不超过 80 个字符。允许空快照，词数为 0 至 5,000。
- 按 `(拼音, 词)` 的 Unicode 码点严格升序排列，组合键不能重复。`since` 在 1 至当前版本之间。改权重或删除后重新加入同一组合时沿用历史首次版本。
- 稳定频道和测试频道共用内容版本序列，签名清单的 `serial` 分频道递增。重新发布旧内容时使用更高版本。文件头不存正文摘要，签名清单校验**整个文件**。

### 增量与回退

增量文件没有头部，非空时以 LF 结尾，正负号紧贴词。下面的例子从上一份快照删除“搭子”、调整“班味”的权重并在版本 3 新增“智驾”。

```text
-搭子	da zi
+班味	ban wei	70	1
+智驾	zhi jia	55	3
```

先删除再新增或改权。删除要求原键存在。每条增量记录至多 80 个字符，单个增量文件至多 512 KiB。客户端只对已验证的 v2 快照尝试增量。链最多 10 段，`base` 与上一段结果版本衔接，目标版本必须递增。

每段都核对长度和 SHA-256。最终重新排序、写入目标版本及实际条数，完整结果的摘要须与 `resultSha256` 一致。链中断、文件缺失或合并校验失败时改取完整快照。遇到 HTTP 429 或 503 则延后重试。旧版官方 `PreludeWords1` 仅作兼容，已有 v2 快照时不会因缺少新版清单自动退回 v1。

### 签名清单与模型兼容

`manifest.json` 的外层最多 32 KiB，只有 `keyId`、`payload`、`signature` 三个字符串。后两项使用 Base64。客户端按 `keyId` 查找内置公钥，对解码后的原始载荷字节验证 `SHA256withECDSA` 签名，随后解析 JSON。重新排版或重新序列化载荷会改变验签输入。

| 载荷字段 | 含义 |
| --- | --- |
| `format`、`channel`、`serial` | `PreludeWords2`、`stable` 或 `beta`、该频道的正整数清单序号 |
| `issued`、`expires`、`minApp` | 签发和过期时间用 Unix 秒，最低应用版本按 Android `versionCode` 判断 |
| `version`、`full` | 内容版本与完整文件描述。`full` 含 `version`、`count`、字节数 `size` 和 `sha256` |
| `deltas`、`resultSha256` | 按顺序列出各段 `base`、`version`、`size`、`sha256`。最终摘要与 `full.sha256` 一致 |
| `spellings` | 可选字符串，值为完整的 `PreludeSpellings1` 文本，跟随清单一起验签 |
| `suppress`、`revoked`、`notes` | 受限词条列表（`词<TAB>拼音`）、撤回的文件摘要列表和更新说明 |

通用重排模型清单中的 `wordsBaseline.version` 表示它依赖的官方 v2 词包版本。基线为 0 时无需官方词包。已安装版本不足时，模型会等待词包更新，保留现有模型。词包回退或移除后，客户端会检查模型兼容性，必要时切回兼容副本或内置模型。`since` 不高于模型基线的词会减少额外的新词加权，避免重复提升。

实现与测试见 [词库解析和合并](../android/src/com/shurufa/ime/WordPack.java)、[官方更新](../android/src/com/shurufa/ime/OfficialWords.java)、[模型兼容检查](../android/src/com/shurufa/ime/ModelUpdates.java) 和 [增量测试](../android/jvmtest/official/run2.sh)。

## 常用拼写 PreludeSpellings1

规则以 UTF-8 编码，用 TAB 分列，行尾为 LF，末行同样需要 LF。首行是 `PreludeSpellings1<TAB>条数`。包括文件头在内最多 12 KiB，最多 256 条。上限与签名信封的 32 KiB 上限同时生效。示例可直接保存为 TSV。

```text
PreludeSpellings1	2
什么	shen me	shen mo	word	-16
嗯	n	en	whole	16
```

| 列 | 取值和用途 |
| --- | --- |
| 目标词 | 1 至 8 个基本汉字，范围 U+4E00 至 U+9FFF |
| 规范读音 | 每字一个[合法音节](../prediction/syllables.txt)，用一个空格分隔。词和读音必须成对出现在基础词典中，缺失时这条规则不参与解码 |
| 输入拼写 | 每字一段小写英文字母，每段 1 至 6 个字母，段间一个空格。连写至少两个字母，不能与规范读音连写相同。同一个词与连写拼写的组合不可重复 |
| 范围 | `word` 允许出现在整句中。`whole` 要求左右为输入边界或用户显式输入的分隔符，适合避免短词误匹配 |
| 调分 | 十进制整数，范围 −80 至 20，除以 10 后加到该词的路径分数。负数压低该拼写的优先级，正数提高。原词和其他同音词仍参与排序 |

全键与九键都按完整拼写匹配，支持显式分词。从 0.1.50 起，解码器还对“嗯”“嗯嗯”识别一小组后续答复边界，例如 `enhaode`。九键的纯数字串存在 `en` 与 `fo` 等歧义，可先选音节或显式分词。这项处理依赖已启用的拼写规则，未增加词包字段。没有正则表达式、脚本或全局音节替换。规则只为已有词增加输入路径，保留用户实际按键数和目标词的规范读音。个人导入的 `PreludeWords1` 不携带规则。

### 校验和发布

1. 修改 [prediction/spellings.tsv](../prediction/spellings.tsv)。运行 `python3 -B training/spellings.py --lexicon data/lexicon.tsv` 检查格式、重复项及目标读音。没有基础词典时可省略 `--lexicon`，只查结构。用 [Android 回归测试](../android/README.md#构建与测试) 检查实际排序和词包切换。
2. 在维护者的发布环境中，从项目根目录执行 `python3 server/words/publish.py build-words2 --spellings prediction/spellings.tsv`，沿用上版词条。也可以同时指定新的词库文件。仅更换词条时，省略 `--spellings` 沿用前一份规则。发布工具和签名密钥由维护者单独保管。
3. 使用新内容版本和更高的频道序号签发 v2 清单。把整份 TSV 作为 JSON 字符串放入载荷的 `spellings` 字段，TAB 和换行由 JSON 序列化器转义。只改规则也必须递增内容版本，重写完整快照首行并重算文件摘要。词条增量此时为零字节，仍需验证目标快照的 SHA-256。只提升清单序号不能替换同版规则。
4. 在词库测试频道检查待应用、应用、离线重启和回退。清单没有该字段时使用内置表。显式发送 `PreludeSpellings1<TAB>0<LF>` 表示停用本次快照的所有拼写适配。每次安装整表替换。规则、词条和上一版副本一起管理，拒绝格式错误、验签失败或与快照不符的数据。已安装副本在离线加载时重新核对签名和对应的词包摘要，清单过期只限制新安装。
