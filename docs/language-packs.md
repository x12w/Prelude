# 闻弦的键盘语言与离线预测

适用于 Android 0.2.0 正式版和 0.2.5 Beta。**界面语言、输入语言和按键布局可以独立选择。** 中英文资源随应用提供，首次需要主动选择。正式目录含[韩语第 2 版](korean-prediction.md)和其他六种语言的第 1 版，共约 9.68 MB。下表列出两个频道的资源大小，后文保留首版训练评测作为基线。

## 选语言和试打

1. 首次设置在欢迎页选择「界面语言」。以后可从「设置」页更改。「系统」跟随设备的首选语言，暂未支持的语言回退到英文。九种界面文字都在 APK 内，切换时无需下载键盘。
2. 在[首次设置](input-setup.md)的「选择输入语言」或应用「输入法」页点选语言。点未安装的语言可查看大小，确认后才下载。下载后仍须选择要启用的键盘和资源并保存。从 0.2.1 Beta 起，可在语言详情里暂停或恢复整种语言、开关单个版型。点按切换键依照[切换列表](input-setup.md#切换列表)轮换，长按可直接选择已启用的键盘或进入管理页。
3. 在「输入法 → 语言」里点选版型，点「使用此键盘」切换。在同一页打开「键盘自定义」，调整宽度、行高、留白、键位、模块和符号。点「试打」后可继续编辑，点「保存」生效。在窄屏大字号下用键盘和铅笔图标切换试打与编辑。
4. 在「输入法」或「预测引擎」选择语言后，可从该语言的资源卡查看版本、检查更新和管理资源。移除下载的语言包会删除资源和该语言的选词偏好，保留自定义键位。移除当前语言时会退回可用键盘。

## 语言资源更新

两个列表里的「检查更新」共用检查进度。可从下面的位置查看每种资源的来源。列表中的「当前」表示活动键盘，打开其他语言的详情不会改变选择。

| 语言 | 随应用更新 | 另外管理的资源 |
| --- | --- | --- |
| 简体中文 | 键盘、按键模型、内置词库和模型基线 | 点「词库与模型」可管理个人词库、官方新词和通用重排模型。两项官方订阅分别保留频道、周期、计费网络和应用方式。训练与数据审阅仍在「预测引擎 → 简体中文」 |
| English | 键盘、默认英文词典与预测组件 | 0.2.4 及以前随应用更新。0.2.5 Beta 增加[英文独立更新与恢复](english-resources.md)，沿用语言资源目录 |
| 其他已添加的语言 | 应用负责解析资源并运行预测 | 每种语言的按键布局、词表、候选模型和按键模型使用同一个签名版本。显示新旧版本、下载大小、最近一次成功检查时间或修复提示。点「数据来源与许可」查看该版本的授权 |

- 手动统一检查只查询应用和语言包的版本。如果开启了中文订阅，先列出涉及的项目，确认后才按原设置检查、下载和应用。个人词库文件和历史记录不参与这次检查。
- 语言列表底部的「自动检查语言包」默认关闭。开启后，浏览列表时每天最多通过非计费网络自动检查一次目录。不会自动下载新版，也不会开启其他订阅。收到签名撤回时继续按原策略停用被撤回的资源。
- 0.2.4 Beta 使用测试语言目录。先更新应用，再打开「输入法 → 键盘语言 → 检查更新」，按需更新。每种语言可以单独更新。原来停用的键盘保持停用。下载中断或校验失败时保留可用的原包。检查发现本地文件损坏时，直接重新下载即可保留学习计数和键位。不要先移除语言包。

2026 年 12 月 17 日的 [Beta 目录第 6 版](https://apps.x12w.com/prelude/languages/v1/beta/manifest.json)新增英文 v2，供 Android 0.2.5 Beta 及以上版本按需下载（约 3.94 MB）。已安装的其他七个语言包保持原版，更新英文时无需重新下载。

第 5 版包含日、韩、葡语 V4 和西、法、德、俄语 V5。相对 V3，七种语言共补入 869 个词条和 180 组搭配，调整 11 个显示写法。五种词库已达 60,000 词上限，合计替换 584 个没有搭配引用的低频词形。V5 调整了四种语言的替换名单，恢复 94 个可以省略变音符号或大写来查找的词形，以及两个俄语技术词形。已经更新到 V4 的日、韩、葡语无需重新下载。

这七种语言的布局、表情和两种模型沿用 V3。详见[选词、测试结果及复现方法](../training/languages/lexicon/README.md)。

| 键盘 | 可选版型 | 试打 | 稳定版 MB | Beta MB |
| --- | --- | --- | ---: | ---: |
| 日本語 | 罗马字 QWERTY、十二键假名 | 输入 `konnichiha` 选「こんにちは」，或滑动假名，输入 `toukyou` 试转「東京」 | 1.21 | 1.60 |
| 한국어 | 两套式、带扩展行的两套式 | 依次输入 ㅇ ㅏ ㄴ ㄴ ㅕ ㅇ 组成「안녕」，退格检查拆分 | 1.84 | 2.01 |
| Español | 带 Ñ 的 QWERTY、国际 QWERTY | 输入 `espanol` 找 español，或直接打 ñ | 1.23 | 1.72 |
| Français | AZERTY、QWERTY | 输入 `bonj` 找 bonjour，长按 e 选 é | 1.34 | 1.80 |
| Deutsch | 带变音字母或紧凑的 QWERTZ、QWERTY | 试试 `grü` 及长按 s 选 ß | 1.40 | 1.88 |
| Português | 带 Ç 的 QWERTY、国际 QWERTY | 输入 `ola` 选 olá，试用 ã 和 ç | 1.21 | 1.67 |
| Русский | ЙЦУКЕН、带 Ё 的 ЙЦУКЕН | 输入 `прив` 找 привет，输入 `ежик` 找 ёжик | 1.46 | 1.95 |

初始设置的[试打题](keyboard-guide-and-testing.md)覆盖每个已选语言的问候语，以及数字和符号。试打不学习。长按有变体的字母可滑选变音符号，单独改过的长按映射优先。十二键假名保留方向滑动。显示和触发区域跟随编辑后的键位，配色仍由「外观」独立管理。

版型设计参考 [Gboard 的语言与布局选择](https://support.google.com/gboard/answer/7068494?co=GENIE.Platform%3DAndroid&hl=en)、[SwiftKey 的键位选择](https://support.microsoft.com/en-us/swiftkey-keyboard/how-do-i-change-the-keyboard-layout-e-g-qwerty-to-azerty-in-microsoft-swiftkey-keyboard)、[日语十二键与 QWERTY 操作](https://www.sony.jp/xperia/myxperia/howtoxperia/basic/function39.html)和[韩文输入说明](https://support.apple.com/guide/korean-input-method/welcome/mac)。键位数据见 [layouts.tsv](../training/languages/layouts.tsv)，输入逻辑由闻弦实现。应用内统一切换，使用同一个 Android 输入法服务。

下图记录 Android 14 隔离模拟器里的 0.1.52 预览版。[新版首次选择和设置截图](input-setup.md)展示了 0.2.0 的变化。界面选中文，也可以直接切到韩语。日语示例使用十二键的方向滑动完成练习。

| 首次设置 | 键盘切换 | 韩语输入 | 假名练习 |
| --- | --- | --- | --- |
| ![首次设置选择键盘语言](images/languages-setup.png) | ![键盘内按语言切换](images/languages-menu.png) | ![在中文界面输入韩文问候语](images/languages-korean.png) | ![用十二键假名完成日语练习](images/languages-kana.png) |

## 候选、按键和个人偏好

每个下载语言有两套独立训练的模型。同一种语言的多个版型共享对应的权重和词表，以稳定的版型 ID 分别保存键盘设置。内置中英文和七种下载语言的新版评测见[长句候选与下一键预测](daily-prediction.md)。

- **候选模型**在 V3 至 V5 读取至多 16 个前词，V1、V2 最多 8 个。空白起句可用常用开头，有上文时结合下一词概率、词间搭配和固定短语。输入词首后加入前缀匹配、读音、重音、相邻错序和已授权的选词偏好。词表可召回模型直接输出范围以外的词，保留原输入选项。日语支持假名、片假名和部分多词转换，韩语支持音节合成、拆分和初声匹配。空格确认与点选补全分别处理，避免把还没打完的词强行补全。
- **按键模型**在 V3 至 V5 读取最近至多 24 个归一化键位，V1、V2 最多 16 个，包括前文与本次输入。词首匹配有余下字母时，把模型分布和候选续键分布按 76% 和 24% 混合，映射到当前键盘。仅在邻键交界辅助判断，不移动键帽。开关位于「预测引擎 → 语言 → 按键预测 → 智能按键识别」。
- **隐私**　「预测引擎 → 语言 → 个人学习 → 学习选词偏好」默认关闭。升级时继承旧开关的实际授权状态。之后各语言单独授权。每种语言只保留最近最多 96 个主动选中的词典词或表情及其计数，单项计数上限为 8。用[删除键](keyboard-layouts.md#删除键手势)删词后，编辑器确认的改动会回退对应语言的学习次数。仅删除自动空格时保留原词的次数。「清除选词偏好」只清理当前语言。隐私模式、受限制的编辑框及引导练习不积累偏好。下载请求只取目录和指定资源，键盘输入留在本机。
- **其他设置**　可以按语言调整单词补全、空白预测、后续联想和表情候选。拉丁字母和西里尔字母键盘还提供拼写纠错。关闭单词补全后保留完整输入匹配。表情按关键词和个人选择排序，横栏最多两个，展开后可查看更多。中文的拼音分词、五笔和手写仍有独立的输入逻辑。

### 符号与表情

在「预测引擎 → 语言」分别设置符号候选和表情候选。完整输入符号名后可点选对应字面符号，空格仍确认首选词。英文和下载键盘不会为选中的符号或表情补空格，也不会把它们写成普通词。相同字形只留一次，横栏里图标之间至少隔三个文字位置，剩余表情可以展开查看。设备无法显示的表情会被过滤。

| 语言 | 加号 | 等号 | 百分号 | 🐖 |
|---|---|---|---|---|
| 简体中文 | jia | dengyu | baifenbi | zhu |
| English | plus | equals | percent | pig |
| 日本語 | ぷらす | いこーる | ぱーせんと | ぶた |
| 한국어 | 더하기 | 등호 | 퍼센트 | 돼지 |
| Español | más | igual | porcentaje | cerdo |
| Français | plus | égal | pourcentage | cochon |
| Deutsch | plus | gleich | Prozent | Schwein |
| Português | mais | igual | porcentagem | porco |
| Русский | плюс | равно | процент | свинья |

日语可以使用罗马字或假名，重音符号按各键盘的查词规则折叠。五笔与手写按识别出的首选文字提供可点选的符号。英文键帽直接显示将要输入的大小写。输入 `PIG` 和 `pig` 都能查表情，候选中的原词保留输入大小写。

英文表情索引使用 CLDR 49 的名称、派生注释和常用别名，共 5,216 个精确触发词，覆盖目录中 1,923 个基础序列。运行 `python3 android/tools/build_english_emoji.py --cache /tmp/emoji --fetch --out android/emoji` 可核对和重建，资源哈希在 `android/models/prediction.sha256`。七个下载语言使用各自包里的表情索引。

## 训练与测试

以下参数和七语种对照表记录首版语言包。韩语后续训练、分组方法、无上文首词与随机进度测试见[韩语聊天预测评测](korean-prediction.md)。

[训练摘要和包摘要](languages/training.tsv)逐语种列出分区行数、合成训练行数、署名人数、词数、常规搭配数、最终步数、字节数及 SHA-256。V1 使用 [Tatoeba](https://tatoeba.org/en/downloads) 的 2026-12-12 分语言快照，过滤无署名、网址、数字等内容，保留 2～28 词的句子。NFC 归一化后按词序列小写去重，用 64 位 BLAKE2s 对整句分桶，余数 0 为测试，1 为验证，其余训练。韩语用 25 桶，其他用 100 桶。相似句、常用短语和翻译体仍会影响结果。

- 日语用 [UniDic Lite](https://github.com/polm/unidic-lite) 取得表记和读音，加入训练中常见的短语。韩语以空格词为主，另加入 [Chatbot_data](https://github.com/songys/Chatbot_data) 对话和 [keural-conversation-ko](https://huggingface.co/datasets/mkd-chanwoo/keural-conversation-ko) 合成对话。先锁定原语料分区，再加入去重后的 608,660 条合成训练行。韩语的 28,129 条原始训练行按 92 倍加权，验证和测试不含合成补充数据。详见[数据来源及许可](../THIRD_PARTY_NOTICES.md)。
- [常用词](../training/languages/conversation.tsv)、[接续词](../training/languages/continuations.tsv)和[表情别名](../training/languages/emoji.tsv)都是显式规则，和词频、[Unicode CLDR 49](https://github.com/unicode-org/cldr-json/tree/49.0.0) 注释一起参与最终候选。每语种保留 45,000 个词条和不超过 105,000 个常规转移。手写规则也可能覆盖测试中的日常用词。
- 每个模型为单层四头 Transformer，预测最后一个位置的下一项。词模型输入表大小 3,072（含补齐与未知项），向量宽度 48，窗口 8。键模型按各语言字母表建模，宽度 32，窗口 16。训练种子 982311，AdamW，每批 192 个样本，按验证集选择检查点。导出为分张量 int16。14 个模型各取 16 组向量，与量化后的 PyTorch 推理对照，Java 输出概率最大绝对差约 1.07 × 10⁻⁶。

### 留出集表现

表中均为百分比。前一项指首位命中，后一项指前五命中。原始计数见[测试集](languages/test.tsv)和[验证集](languages/valid.tsv)。命中率由总计数计算，语种权重随任务样本数变化。

| 语言 | 有上文续词 | 半词，无上文 | 半词，有上文 | 下一个键 | 交换相邻键后 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 日语 | 27.4 / 55.8 | 26.9 / 52.0 | 52.0 / 72.6 | 45.3 / 82.7 | 未测 |
| 韩语 | 8.4 / 18.7 | 21.1 / 50.8 | 27.3 / 56.6 | 44.9 / 85.2 | 未测 |
| 西班牙语 | 15.9 / 34.0 | 34.8 / 72.5 | 57.7 / 82.7 | 43.0 / 81.4 | 92.8 / 95.1 |
| 法语 | 21.8 / 42.0 | 41.7 / 80.0 | 68.3 / 88.0 | 46.8 / 83.4 | 94.0 / 96.9 |
| 德语 | 17.6 / 34.6 | 47.6 / 84.1 | 68.0 / 89.7 | 48.0 / 83.7 | 89.6 / 94.9 |
| 葡萄牙语 | 16.7 / 36.5 | 44.2 / 77.8 | 67.5 / 87.7 | 44.5 / 82.8 | 94.4 / 97.8 |
| 俄语 | 13.2 / 27.7 | 34.2 / 67.8 | 56.4 / 77.7 | 41.0 / 77.9 | 91.5 / 93.9 |
| 合计 | 17.2 / 35.3 | 39.1 / 74.3 | 61.3 / 83.1 | 44.8 / 82.4 | 92.5 / 95.7 |

[评测程序](../android/jvmtest/languages/LanguageEval.java)对每语种的留出句子随机打乱，每句抽一个非首词，每任务每语种最多 4,000 个目标。使用默认版型、空学习表、纠错与表情开启。候选评测包含词典、规则与模型。上文使用同一句中的真实前词，实际输入时可能没有这些词。

- 续词共 21,927 次，首位命中 3,772 次。只取词表首位命中 501 次（2.3%）。半词测试对至少三个键的词取前一半，向上取整。日语用罗马字、韩语用键序，其他保留字母变体。相同 19,506 项，有上文时前五命中 16,219 次，无上文时 14,500 次。完整输入包含原文回退，19,483 次在前五保留原词，单独列在 `full` 栏。
- 每种语言抽 20,000 个可预测的键。单看键模型，首位 62,698 / 140,000，只猜最常用键为 19,943 / 140,000（14.2%）。该指标未测手指触点或实际误触下降幅度。换键测试只对五种字母键盘每种取 800 个至少四个键的词，从中部开始交换一对不相同的相邻键。它只反映这种合成错拼。
- 韩语空格词形变化多，长尾词的召回仍弱。日语的多读音、无分隔长句和专名还会误选。测试语料与真实聊天不同。Android 14 x86_64 模拟器使用签名包，本地加载耗时 71.1～135.1 ms，预热 20 次后每语言取 80 次候选和按键联合查询，各语言第 95 百分位为 0.33～1.09 ms。这里未计网络、触控、宿主和绘制开销。

## 扩展接口

[LanguagePacks](../android/src/com/shurufa/ime/LanguagePacks.java)从 0.2.0 起默认读取 `/prelude/languages/v1/stable/manifest.json`，编译时可通过 `PRELUDE_LANGUAGE_CHANNEL=beta` 选择 `/prelude/languages/v1/beta/manifest.json`。两个目录独立签名和计数。从 0.2.4 起，无论原安装来自稳定频道还是测试频道，均可用签名回执及匹配的摘要、版本离线恢复已安装的包。新下载和缓存的更新提示只接受当前构建所选频道。已安装的同版本、同摘要资源无须重新下载。签名目录上限 32 KiB，外层字段为 `keyId`、`payload` 和 `signature`。密钥 ID 是公钥 DER 的 SHA-256 前 16 个十六进制字符。后两个字段为 Base64，对解码后的原始载荷做 SHA-256 / ECDSA 验签。目录示意如下，尖括号内为替换项。

```json
{
  "format": "PreludeLanguages1",
  "channel": "stable",
  "serial": 1,
  "issued": 1797314080,
  "expires": 1812866080,
  "packs": [
    {"code":"ja","version":1,"minApp":55,"size":1213046,"sha256":"<64 位小写十六进制>"}
  ],
  "revoked": []
}
```

`serial` 随目录递增，`version` 按语言独立递增。时间用 Unix 秒。`revoked` 是累积撤回的文件摘要。客户端按摘要从目录同级取 `<sha256>.plp`。校验目录、文件长度、SHA-256、语言、版号、布局、词表和两组权重后才激活。下载失败可继续使用原版本。目录过期会阻止新安装，已验证并安装的资源可离线使用。客户端下次收到签名撤回信息后停用相应包。`packs` 最多包含 48 种语言，中文和英文 ID 留给内置键盘。英文资源在独立的可选字段 `english` 中声明，使用 [PLE1 格式](english-resources.md#资源边界)。旧版会忽略该字段。

[PLP1 容器](../android/src/com/shurufa/ime/LanguageArchive.java)为单个 gzip 流，压缩后上限 5 MiB。解压后的文件头依次为 ASCII `PLP1`、4 字节版本、1 字节语言代码长度和 2～3 字节 ASCII 小写语言代码。下表各段顺序固定，每段前有 4 字节正长度。整数采用大端序，文本采用 UTF-8，表格以制表符分列。段名仅用于构建，包内没有文件路径或可执行入口。

| 段 | 上限 | 内容 |
| --- | ---: | --- |
| `layout.tsv` | 4 KiB | 语言、版型 ID、输入类型、显示名、斜杠分隔的字母行、空格标签、变体组。每包 1～6 个版型 |
| `alphabet.txt` | 256 B | 按键模型的有序字母表，无重复、无末尾换行 |
| `words.tsv` | 3 MiB | 表记、读音、正频次，按频次降序。首行词 ID 为 2，0 表示句首补齐，1 表示未知 |
| `pairs.tsv` | 2 MiB | 前词 ID、后词 ID、频次，按 ID 对升序。带 `@` 前缀的前词 ID 表示接续提示，第三列使用千分权重，`@0` 用于开头 |
| `emoji.tsv` | 768 KiB | 关键词、表情序列，每个归一化词最多保留 48 个不同表情 |
| `words.bin` | 1 MiB | V1、V2 使用 PLT1。V3 至 V5 韩语使用 PLG1，其他六种使用 PLT2 |
| `keys.bin` | 64 KiB | V1、V2 使用 PLT1。V3 至 V5 使用 PLG1 |
| `NOTICE.txt` | 192 KiB | 本语言的署名、原始数据链接、加工说明和许可 |

[版型解析](../android/src/com/shurufa/ime/LanguageProfile.java)支持 `latin`、`cyrillic`、`romaji`、`kana`、`hangul`。版型 ID 与语言代码组成持久化键 `ext.<code>.<id>`，更新时应保持语义稳定。可以给符合现有输入类型的字母键盘添加数据。新的文字系统或组合输入规则需要同步更新客户端 [ScriptInput](../android/src/com/shurufa/ime/ScriptInput.java)、训练端读音转换和测试。增加界面语言还需更新[界面表](../android/i18n/ui.tsv)。包内 PLT1 只存维度、缩放值和定长权重，张量写入与读取顺序见[训练脚本](../training/languages/learn.py)和[推理实现](../android/src/com/shurufa/ime/LanguageNetwork.java)。

[PLT2](../android/src/com/shurufa/ime/DailyCompact.java) 为量化 Transformer，[PLG1](../android/src/com/shurufa/ime/RecurrentNetwork.java) 为量化 GRU。两者仍使用原有 PLP1 容器，在线目录的 `minApp` 至少为 59。旧版读取器支持 PLT1，无法解析这两种新权重。

## 复现步骤

在仓库根目录运行。数据准备使用 Python 3.12、fugashi 1.5.2、unidic-lite 1.0.8、pyarrow 21.0.0，训练使用 Python 3.14、PyTorch 2.13.0 CPU 和 NumPy 2.5.5。两个解释器可分开配置。Java 测试需要 Android SDK 35、JDK 17 或更新版本，以及与开发测试一致的 ONNX Runtime 1.20.0 桌面 JAR。APK 用的 Android 运行库另见[构建说明](../android/README.md)。

```bash
# DATA_PY 和 TRAIN_PY 分别指向上述环境，ORT 指向桌面 JAR。
work=$(mktemp -d)
src=training/languages
mkdir -p "$work/out"
export OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1
for code in ja ko es fr de pt ru
do
  "$DATA_PY" "$src/prepare.py" "$work/raw" "$work/out" "$code" || exit 1
  "$TRAIN_PY" "$src/learn.py" "$work/out/$code" || exit 1
done
"$DATA_PY" "$src/package.py" "$work/out" "$work/v1" --version 1 --serial 1 > "$work/pack.log"
"$DATA_PY" "$src/test_catalog.py" "$work/out"
python3 android/i18n/check.py
EVAL_SPLIT=valid bash android/jvmtest/languages/run.sh "$work" "$ORT"
EVAL_SPLIT=test bash android/jvmtest/languages/run.sh "$work" "$ORT"
LANGUAGE_WORK="$work" bash android/jvmtest/audit/run.sh "$DATA" "$ORT"
```

`DATA` 指向 Android 构建的内置数据目录。首次下载会严格比对 [sources.sha256](../training/languages/sources.sha256)。Tatoeba 导出地址会更新。复现 V1 需将当时的同摘要文件放到 `$work/raw`，上游内容变化时脚本会停止。要制作新版，先核对来源、许可、时间和署名，再更新锁定摘要并重新训练评测。不同 CPU 或压缩库可能影响权重或压缩文件的逐字节结果。

### 测试频道更新

`v1` 目录的 `UNSIGNED.json` 仅供本地测试，客户端只接受可信密钥签发的目录。以下命令使用外部保管的签名密钥和对应公钥，所有输出目录需为空。单独更新一种语言时保留其他语言包。更新应先传全部引用文件，再原子切换签名目录。

```bash
python3 "$src/package.py" "$work/out" "$work/signed-v1" --key "$KEY" --version 1 --serial 1
python3 "$src/catalog.py" "$work/signed-v1" --pub "$PUB"
# 仅更新已重新训练并完成验证的日语包
python3 "$src/package.py" "$work/out" "$work/signed-v2" --key "$KEY" \
  --previous "$work/signed-v1" --code ja --version 2 --serial 2
python3 "$src/catalog.py" "$work/signed-v2" --pub "$PUB" --previous "$work/signed-v1"
# 将已验证的测试目录整体发布到首个稳定目录，复用逐字节相同的语言包
python3 "$src/package.py" "$work/out" "$work/stable" --key "$KEY" --channel stable \
  --from-beta "$work/signed-v2" --min-app 55 --version 1 --serial 1
python3 "$src/catalog.py" "$work/stable" --pub "$PUB" --channel stable
```

续期使用 `--catalog-only --previous` 并提高目录序号。撤回时再加 `--revoke <摘要>`。这两种情况下仍需传入 `--version`，保留条目的版本不会变化。续期或更新稳定目录时传入 `--channel stable`，`--previous` 指向上一个稳定目录。单独发布测试语言包不会改变 APK、中文词库、独立模型或稳定频道。

V3 至 V5 均须指定 `--min-app 59`。以下为首次发布 V3 的历史示例。V4、V5 直接基于已验证的 V3 资源进行词库适配，见[增量构建](../training/languages/lexicon/README.md)。生产密钥保存在仓库之外。

```bash
python3 "$src/package.py" "$daily/out" "$work/signed-v3" --key "$KEY" --channel beta \
  --previous "$work/signed-v2" --version 3 --serial 3 --min-app 59
python3 "$src/catalog.py" "$work/signed-v3" --pub "$PUB" --previous "$work/signed-v2" --channel beta
```

### Android 设备检查

在一次性模拟器中使用独立签名预览包，预览配置设置为 `server=https://preview.invalid`。使用与预览包相同的测试签名构建 [instrumentation](../android/devicetest/languages/LanguageBenchmark.java)。测试 APK 内置已经签名的测试目录与七个包，生产 APK 不含它们。设备检查需要预览版信任该目录的公钥，预览版与测试目录应使用相同频道。以下示例使用默认的稳定频道。

```bash
bash android/devicetest/languages/build.sh "$ORT" "$work/stable" "$work/verify.apk"
adb -s "$DEVICE" install -r "$work/verify.apk"
runner=com.shurufa.preview.languages/com.shurufa.ime
adb -s "$DEVICE" shell am instrument -w "$runner.LanguageBenchmark"
adb -s "$DEVICE" shell am instrument -w "$runner.LanguageUiTest"
```

默认用离线响应运行，第二次执行可检查冷启动恢复。用新的签名目录重建并覆盖安装测试 APK，再执行 `adb -s "$DEVICE" shell am instrument -w -e incremental yes "$runner.LanguageBenchmark"`，可以检查增量更新。输出包含目录序号、实际下载数量、每个语言的前后版本。仅韩语升级时应下载一个包，再次执行应为零。`LanguageUiTest` 遍历九种界面的主页、引导、编辑器、语言、版型和预测详情。它检查返回后的滚动位置、浏览时的键盘选择和开关范围，报告被省略或截断的标签、可疑未翻译文字与缺失尺寸。全屏手写、首次试写和键盘编辑器的提示直接绘制在画布上，测试会另外检查九种界面语言下的提示内容、左右边距和宽度恢复后的字号。已在 Android 14 模拟器覆盖 360 × 780、320 × 640、728 × 360 dp，以及 135% 字号的 360 × 740、320 × 640 dp。只有显式使用联网预览和 `-e transport https` 时，安装测试才会连接编译时指定的语言包目录，并与测试 APK 内的预期签名目录逐字节核对。

### 从空配置到多键盘切换

下面的测试需要**独立、可清除的模拟器和新的预览应用数据**。所用预览包与测试 APK 的签名一致，频道与上一步一致。首次设置测试会修改该预览应用的配置。切换测试会启用这个模拟器上的预览输入法。

```bash
pkg=com.shurufa.ime.prediction
runner=com.shurufa.preview.languages/com.shurufa.ime
adb -s "$DEVICE" shell am instrument -w -e disposable yes -e locale zh "$runner.InputSetupTest"
adb -s "$DEVICE" shell am instrument -w -e disposable yes -e locale zh -e restart yes "$runner.InputSetupTest"
adb -s "$DEVICE" shell ime enable "$pkg/com.shurufa.ime.ShurufaIME"
adb -s "$DEVICE" shell ime set "$pkg/com.shurufa.ime.ShurufaIME"
adb -s "$DEVICE" shell am instrument -w -e disposable yes "$runner.SwitchUiTest"
adb -s "$DEVICE" shell am instrument -w -e disposable yes -e codes yes "$runner.SwitchUiTest"
adb -s "$DEVICE" shell am instrument -w -e disposable yes -e editing yes "$runner.SwitchUiTest"
adb -s "$DEVICE" shell am instrument -w -e disposable yes -e locale zh "$runner.EditingUiTest"
```

没有服务器配置、只带默认中英文的独立预览包可以给 `InputSetupTest` 的首次与重启两条命令都加上 `-e transport builtin`。此路径核对没有联网权限、0.2.20 Beta 九种内置键盘的选择和设置恢复，随后可运行 `EditingUiTest`。`-e tour yes` 覆盖公告、开关和七项教程。只在一次性模拟器中运行，预览应用与测试程序使用同一把独立测试密钥。

联网预览包使用 `-e transport https`。构建测试程序时传入与服务端目录对应的已签名版本。首次启动允许下载，退出后可以断网重启再验证回执。英文 v1 随包提供。另有使用临时签名、可实际替换权重的[英文更新测试](english-resources.md)。

要验证输入到一半的处理，在上述 `EditingUiTest` 命令中加入 `-e exits yes -e details yes`。测试分别触发输入法切换、收起按钮与系统返回，核对首选、原文和舍弃剩余三种结果。覆盖已经选过部分字词的全键、锁定音节后的九键、英文、五笔和 `v` 表达式。已安装七个下载包时加 `-e allLanguages yes`，缺少任意一个就会报错。测试机需要允许连接硬件键盘时仍显示软键盘。

另加 `-e edges yes` 可以检查半屏、全屏手写在自动确认前的行为，最后一个键按下后立即切换或收起，以及空输入框不会自动提交联想。手写测试会临时延长自动确认时间，结束时恢复原配置。

若测试重启进程时断开了系统的输入法绑定，在一次性模拟器上追加 `-e rebind yes`，等测试进度返回 `stage=bind` 时，立即用另一个终端先切换到系统键盘，再切回预览输入法。测试会等待重新绑定，确认输入框属于预览应用后再输入。

使用包含离线语言资产的独立预览 APK 时，在两条 `InputSetupTest` 命令里都加上 `-e transport bundled`。它会检查预览应用没有联网权限、每份语言资源需要手动安装和选用，以及七份回执与包内目录一致。普通模拟下载、失败重试和联网测试仍用各自的预览包。

- [InputSetupTest](../android/devicetest/languages/InputSetupTest.java)先检查空配置、资源依赖、取消与旋转、内置键盘离线启用和下载失败重试，再启用全部版型。第二次启动阻止网络访问，验证重启恢复、两个设置入口、语言暂停、单独启停版型、切换列表的编辑与恢复。两次都会逐个核对七份安装回执与测试 APK 中的签名目录。联网设备的单次下载等待上限为十分钟，只影响测试程序。可以在新的模拟器环境中替换 `-e locale zh` 分别测试其余八种语言。
- [EditingUiTest](../android/devicetest/languages/EditingUiTest.java)在预览应用中检查按键库、拖入与取消、整行插入、换位、尺寸警告、自动调整、撤销及保存。还会载入两键过窄的旧布局，核对首页入口、修复后提醒消失和「大写右侧」选项。可通过 `-e locale` 指定界面语言。运行时使用临时全键拼音布局，结束后恢复原配置。
- `SwitchUiTest` 加 `-e editing yes` 后单独检查成对符号、左右滑动、跨表情序列移动、中文全键与九键的组词编辑、日语拗音和韩语音节处的光标位置。测试会将全键拼音的报告尺寸与实际键面逐一比对，再点按分词键验证命中。
- 仅测试随包提供的中英文时，先用 `InputSetupTest -e transport builtin` 初始化，再给 `SwitchUiTest` 传入 `-e editing builtin`。两种编辑测试都会在真实的单行备注框中检查成对符号只写入一次、光标落点、只剩一个字符的容量以及字数已满且末尾已有同一对符号的情况。
- [SwitchUiTest](../android/devicetest/languages/SwitchUiTest.java)给真实预览键盘派发触控事件，在 0.2.20 Beta 检查 31 个版型的常用键位置和尺寸、自动和自选两种轮换、仅打开菜单、候选清理、长按菜单定位、跨页直达和 124 次快速切换。`physical` 统计抬手事件的处理时间。`resolve` 和 `repeat` 是初次遍历及反复切换时从事件处理结束到观察到候选就绪的时间，包含 8 毫秒轮询和调度开销，不能直接代表真机帧率。
- `SwitchUiTest` 加 `-e codes yes` 后，按屏幕上的实际按键坐标依次输入[新版型试打样例](keyboard-guide-and-testing.md)。检查七套双拼方案、注音和笔画的候选与上屏文字，以及外语键盘的原文组合。
- [服务层测试](../android/jvmtest/audit/LanguageServiceTest.java)另行覆盖 31 × 30 个不同版型的有序组合，每对分别测试正常切换和在旧请求未完成时切换。分别使用旧设置及迁移后的设置运行。还会用移除、还原当前版型模拟包更新，检查原文与键盘选择。

首次输入可能发生在词库加载期间。`SwitchUiTest` 会先按键，再等中文引擎就绪，`coldWaitMs` 只记录按键之后额外等待加载的时间。加载完成后仍按原时限检查候选、编辑框文字和光标。重复构建 `PREVIEW_INTERESTS=fixture` 会产生另一套临时签名，相同序号的新目录应触发防回滚检查。测试新版预览包时请用全新的一次性模拟器数据。

### 离线语音样包检查

语音模型使用单独的目录和清单。日常键盘使用的语言包没有附带语音模型。0.2.20 Beta 从应用私有目录 `no_backup/speech/<id>/` 读取已安装的包，安装端负责验证来源与文件摘要。互相覆盖时，优先打开语言范围最小的包，范围相同按包 ID 排序。打开失败时只尝试同样支持当前语言的其他包。尚无可用包时不会触发麦克风授权。

以下命令使用没有联网和麦克风权限的**独立测试预览版**，并沿用上文的测试签名及设备变量。样包目录需要有 `model.json`、模型、词表和带参考输出的 `samples/`。文件只进入测试 APK。测试程序在临时目录检查缺文件、安装、语言覆盖、模型损坏回退、取消与重开，并用预录 WAV 比对特征与推理输出。

已有样包可直接使用。若本地有经过审查的评测集，也可用[样本生成脚本](../training/speech_samples.py)重建测试副本。它按 `data/speech/eval/<语言>.jsonl` 顺序选择第一条带人工标注的 Common Voice 录音，跳过 `data/speech/extra/analysis/evalbad_*.json` 列出的路径。先选录音再跑推理，识别失败也保留。选用与导出时一致的 ONNX Runtime CPU 版本和默认线程设置。换用其他线程数可能改变少量 INT8 输出。新目录只供本地测试，请勿提交或发布音频、训练数据及测试包。

运行脚本的 Python 环境需要 NumPy、SoundFile、kaldi-native-fbank 和 ONNX Runtime。本次复测使用 ONNX Runtime 1.22.0。

```bash
export TEST_SPEECH_PACK="$PWD/data/speech/packs/speech-all"
# 可选，使用本机评测集生成新目录。已有样包可跳过下面两行。
python3 training/speech_samples.py "$TEST_SPEECH_PACK" "$work/speech-checked"
export TEST_SPEECH_PACK="$work/speech-checked"
bash android/devicetest/languages/build.sh "$ORT" --builtin "$work/speech-test.apk"
adb -s "$DEVICE" install -r "$work/speech-test.apk"
adb -s "$DEVICE" shell am instrument -w -e disposable yes "$runner.SpeechPackTest"
```

`coverage` 表示有人工转写且解码结果非空的样本数占比。它和识别准确率是两个指标。主机审计默认报告空结果警告。要把空结果列为失败，运行以下命令。

```bash
JAVA_TOOL_OPTIONS=-Dspeech.requireTranscript=true SPEECH_PACK="$TEST_SPEECH_PACK" \
  bash android/jvmtest/audit/run.sh "$PWD/data" "$ORT"
unset TEST_SPEECH_PACK
```
