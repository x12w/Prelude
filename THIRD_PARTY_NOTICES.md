# 第三方组件与数据

Prelude 自研代码（`engine/`、`platforms/`、`android/`、`training/`）以 Apache-2.0 发布，全文见 [LICENSE](LICENSE)。

## 桌面与 iOS 预览版

- Linux 可构建独立应用、Fcitx 5 插件和 IBus 引擎。Windows 使用系统 TSF 和 COM。Apple 工程使用 InputMethodKit、AppKit 与 UIKit。图标复用项目的 Android 启动图和矢量图形。
- Linux 虚拟终端可按需读取 [GNU Unifont 18.0.02](https://unifoundry.com/pub/unifont/unifont-18.0.02/font-builds/) 的标准 BMP 点阵字体显示候选。原文件按 [SIL OFL 1.1](licenses/unifont-OFL-1.1.txt) 分发。
- Linux 默认会话由 `prelude-local` 和 `prelude-global` 提供输入。Qt 5/6、GTK 3/4 适配器使用各自的输入接口，候选窗由 Cairo 和 Pango 绘制。X11 使用 XCB、xkbcommon 和 [xcb-imdkit](https://github.com/fcitx/xcb-imdkit) 的 XIM 协议库。Wayland 客户端由 wayland-scanner 生成。input-method-v1、xdg-shell、fractional-scale 和 viewporter 的原始许可随 XML 安装至 `share/prelude/licenses/wayland-protocols/`。input-method-v2、virtual-keyboard-v1 与 wlr-layer-shell 的 [XML 和版权声明](platforms/linux/direct/protocol/) 同时安装至 `share/prelude/licenses/wlroots/`。TUI 使用的 vt100、vte 和 arrayvec 的 MIT 许可与署名见[原生组件许可](licenses/native-verifier.txt)。
- Linux 兼容版动态链接 [Fcitx 5](https://github.com/fcitx/fcitx5) 的核心库。随应用构建的动态库 `libprelude-keyboard.so` 使用同版本的键盘模块和 Wayland 窗口封装，保留上游 LGPL-2.1-or-later 许可。安装目录 `share/prelude/licenses/fcitx5/` 包含许可、版本与对应源码地址。可用同版本上游源码重新构建此库。设置界面使用 Qt 6，候选窗使用 Wayland、Cairo 和 Pango。用 wayland-scanner 生成的 input-method-v1 客户端源自 wayland-protocols，原始协议和 Intel Corporation 的许可声明随附在 `share/prelude/licenses/wayland-protocols/`。如构建时启用 ext-background-effect-v1、fractional-scale-v1 或 viewporter，也会将对应 XML 和版权声明安装到该目录。旧版 KWin 的可选模糊接口来自 Plasma Wayland Protocols，协议及 LGPL-2.1-or-later 声明安装在 `share/prelude/licenses/plasma-wayland-protocols/`。
- Linux 外观预览的日景和夜景取自本项目的《闻弦输入法 · 跨平台外观设计》交互稿。预览用的缩小图和配色数据随源码提供。
- `pinyin.bin` 合并下文列出的基础拼音词典、项目词表、官方新词和读音规则。`links.tsv` 合并上下文与二元搭配。五笔 86 单独存放于 `wubi.tsv`，沿用下文 rime-wubi 的署名与 LGPL-3.0 许可。[转换程序](platforms/prepare.py) 把列重排为编码、词、权重，并按编码排序，允许独立替换。
- 原生资源中的 `rare.tsv` 来自下文生僻词补充表。按拼音、单字九键编码重排并附音节边界，保留原有许可和署名。轻量版仅使用单字部分。
- 轻量版复用 Android 的 WX01 整句索引。桌面 WX05 索引、iOS 使用的精简 WX05 索引 `phone.bin` 和 PSP1 按键模型来自项目中文训练分区。PWW1 词预测模型由内置 `daily-zh.bin` 的已量化权重和词典读音重新打包。[日常用语与长句预测](#日常用语与长句预测) 中的中文数据来源和限制同样适用。仅供本地预览与效果评估，LCCC 原始对话的商业使用权限未明确。
- 桌面版的 PIN1 与 Android 的 PIS1 同源，使用 PSP1 的标签顺序。英文 PLE1 复用下文的英文词频、二元组和 Android 的两套英文权重。转换时只保留推理所需的表格、参数和署名。
- 原生资源校验器、设置工具和本地输入服务使用 [Cargo.lock](platforms/Cargo.lock) 固定依赖。各版本的 MIT 和 BSD-3-Clause 条款、署名见[原生组件许可](licenses/native-verifier.txt)。
- 随包提供模型、词表、许可和署名。训练对话原文、测试样本、个人历史及上游训练用模型均不包含在输入法中。

下表列出安卓测试包和数据包用到的第三方内容。从 0.1.51 起，APK 内的 `assets/THIRD_PARTY_NOTICES.md`、`assets/LICENSE` 和 `assets/licenses/` 提供署名、来源与许可文本。转换脚本可在 [Prelude 源码库](https://github.com/x12w/Prelude) 中找到。

## 随安卓 APK 分发

| 组件 | 版本 / 来源 | 许可 | 在本项目中的用途和修改 | 状态 |
| --- | --- | --- | --- | --- |
| 生僻词补充表 `prediction/rare.tsv` | [mozillazg/phrase-pinyin-data](https://github.com/mozillazg/phrase-pinyin-data) large_pinyin.txt v0.20.1（SHA-256 `6d88cd05…be3d2b`）+ [pypinyin](https://pypi.org/project/pypinyin/) 0.53.0 pinyin_dict + 万象词库主表之外的长尾词（见下行） | MIT（licenses/phrase-pinyin-data-MIT.txt、licenses/pypinyin-MIT.txt）；长尾部分 CC BY 4.0（licenses/CC-BY-4.0.txt） | training/build_rare.py 去声调、只留基础词典没有的 (词, 拼音)，词限 2–6 字且字都在基础词典字集里；单字取基本区全部读音。长尾取万象第 21.5–45 万名（training/build_lexicon.py --tail-out）。只在完整拼音精确匹配时列在候选最后和展开选词表里 | 已附许可原文 |
| Android Rust 解码器的 JNI 适配层 | [jni-rs 0.21.1](https://crates.io/crates/jni/0.21.1) 和 [Cargo.lock](android/decoder/Cargo.lock) 中的依赖 | MIT、Apache-2.0 等，见[版本与许可文本](licenses/android-decoder.txt) | 编译为 `libprelude_decoder.so`，只在启用 Rust 的构建中使用 | 可选 |
| 系统行内填充样式 | [AndroidX Autofill 1.3.0](https://developer.android.com/jetpack/androidx/releases/autofill#1.3.0) [Google Maven 原包](https://dl.google.com/dl/android/maven2/androidx/autofill/autofill/1.3.0/autofill-1.3.0.aar) | Apache 2.0 | 仓库保留原始 AAR。构建时核对 SHA-256 并使用其中的 classes.jar 生成样式，系统负责渲染 | 原包内的[许可证](licenses/androidx-autofill-Apache-2.0.txt)也随应用分发 |
| ONNX Runtime（Android） | com.microsoft.onnxruntime:onnxruntime-android 1.22.0（Maven Central），AAR SHA-256 `04a4617a…7dbfe2` | MIT | 原生库原样打包；Java 层用同版本 sources.jar 以 Java 8 字节码重新编译，代码未改动 | 随包附 [MIT 许可](licenses/onnxruntime-MIT.txt)和[第三方声明](licenses/onnxruntime-ThirdPartyNotices.txt)，来自 [v1.22.0](https://github.com/microsoft/onnxruntime/tree/v1.22.0) |
| 万象词库 `data/lexicon.tsv` 主表 | [amzxyz/rime-wanxiang-data](https://github.com/amzxyz/rime-wanxiang-data) 提交 `aea2b289f60833f1a34c75a4cf16ecb42062802e`：dicts/zi、jichu、duoyin（主表），diming、mingren（实体层）；各文件 SHA-256 见 [构建器](training/build_lexicon.py) | 数据 CC BY 4.0（licenses/CC-BY-4.0.txt），署名：amzxyz 及万象词库贡献者。只用数据文件，未使用该仓库的程序代码 | training/build_lexicon.py：去声调、只留 2–6 字、按词频截取（多字词 21.5 万 + 实体 1 万）、换算到引擎词频刻度、按 jieba 修补偏低词、按 training/lexicon_adjust.tsv 互换 12 对疑似错位的同音词权重并压低语料偏置词 | 已附许可原文，设置页“开源组件与数据”列出了署名 |
| THUOCL 清华开放中文词库 | [thunlp/THUOCL](https://github.com/thunlp/THUOCL) 提交 `a30ce79d895d01ab5132a5c74c29703ff7efb4cc`（IT、财经、汽车、成语、饮食、法律、医学、动物、历史名人、地名） | MIT（licenses/THUOCL-MIT.txt） | 万象没有的领域词按文档频率换算后取前 1 万，降一档且不高于同音主表词 | 已附许可原文 |
| jieba 词典 dict.txt | [fxsjy/jieba](https://github.com/fxsjy/jieba) 提交 `67fa2e36e72f69d9134b8a1037b83fbb070b9775` | MIT（licenses/jieba-MIT.txt） | 单字的独立成词频率排序；修补万象偏低的词（几何平均）；万象没有的词取前 3000 作回退。旧版 `training/build_data.py` 的"评论语料 ×50"不再用于词频 | 已附许可原文 |
| pypinyin | PyPI，手写注音使用 0.55.0 的 `pinyin_dict.json` | [MIT](licenses/pypinyin-MIT.txt) | 构建期给词语注音，提取部分带声调读音生成 `prediction/hand-readings.tsv`，不随包分发代码 | — |
| 同音词检查表 `prediction/homophones.txt` | [jieba](https://github.com/fxsjy/jieba) 的 dict.txt 和 pypinyin 0.55.0 | [jieba MIT](licenses/jieba-MIT.txt)、[pypinyin MIT](licenses/pypinyin-MIT.txt) | 仅在原生端重排全拼时保护已有的合理首选，不作为候选来源 |
| 中文整词索引 `prediction/exact-zh.bin` 的专业词与搭配 | [amzxyz 及万象词库贡献者](https://github.com/amzxyz/rime-wanxiang-data/tree/aea2b289f60833f1a34c75a4cf16ecb42062802e/dicts)的 huaxue、yaopin、yixue、wuzhong，[Wikidata 贡献者及 permutans 的中文标签快照](https://huggingface.co/datasets/permutans/wikidata-labels/tree/51005b1a1495beae6371838584ad73eaf170ebc9)，國家教育研究院的[学术名词](https://data.gov.tw/dataset/15160)与國家圖書館的[学位论文书目](https://data.gov.tw/dataset/14024) | 万象词库数据 [CC BY 4.0](licenses/CC-BY-4.0.txt)，Wikidata 标签 [CC0](https://www.wikidata.org/wiki/Wikidata:Licensing)，后两项按[政府資料開放授權條款第 1 版](https://data.gov.tw/license)使用 | 转简、筛选、注音。用译名和不同题名中的词语共现情况校准权重与搭配向量，使用下述中文对话训练分区统计简拼常用度 | 随包附[提供机关、年份、资料集名称、版本与显名声明](licenses/academic-zh.txt)。[数据摘要与生成方法](training/words/common/README.md) |
| 中文整词索引 `prediction/exact-zh.bin` | 万象词库贡献者的 jichu、duoyin、diming，THUOCL 的 IT、财经、汽车、成语、饮食、法律、医学、动物和地名，jieba dict.txt、pypinyin 0.55.0，以及本项目基础词典、读音与词频表。版本同上，各文件摘要见[数据源清单](training/build_lexicon.py) | 万象数据 [CC BY 4.0](licenses/CC-BY-4.0.txt)，[清华 THUOCL](licenses/THUOCL-MIT.txt)、[jieba](licenses/jieba-MIT.txt)、[pypinyin](licenses/pypinyin-MIT.txt) 为 MIT，其余沿用各表说明 | [生成器](training/words/common/exact.py)筛去不合格词条、记录短地名、归一化拼音、合并多源词频，生成拼音和九键共用的检索表 | 随包附原有许可及署名 |
| 次常用词补充 `prediction/common.tsv` | LCCC-base 训练分区的分词计数（见下行）、jieba dict.txt（见上）的词频，读音来自人工复核、`prediction/rare.tsv` 或 pypinyin | 同各来源 | [training/words/common/build.py](training/words/common/build.py) 只使用聚合计数，不含原句。验证和测试分区不参与生成 | 沿用上述许可原文 |
| 聊天候选权重 `prediction/chat.tsv` | [清华 CoAI LCCC-base](https://coai.cs.tsinghua.edu.cn/index.php/tools/6)，[Wang 等，NLPCC 2020](https://arxiv.org/abs/2008.03946)。[数据镜像](https://huggingface.co/datasets/silver/lccc/tree/5bd582fa28cd7143f2f9c852e08e23089d677c44)的训练分区 | 镜像标注 MIT，原始对话的授权说明有限。[项目说明](https://github.com/thu-coai/CDial-GPT#disclaimer)和 [MIT 文本](licenses/CDial-GPT-MIT.txt) | [构建与评测方法](docs/conversation-prediction.md)。仅保留内置词索引、词校验值、频次档位与手写短语模板的统计。验证集和测试集只在本地评估 | 原始对话、注音和测试任务不随包分发。上游代码许可不代表原始社交文本的再分发授权 |
| Android 双模型与对话接续统计 `prediction/candidates.onnx`、`android/models/keys.onnx`、`prediction/chat-links.tsv`、`prediction/sentence.bin` | 上行 LCCC-base 训练分区、下行 CC0 语料、英文二元组（Gutenberg） | 各来源按对应说明处理。没有将原始对话重新授权 | [训练和验证记录](docs/dual-prediction.md)。在 CC0 底模上微调候选模型，另训按键模型。接续表只保存词典索引、校验值和频次档位。长句索引只保存汉字编号与常见二、三字搭配的量化概率 | 仅分发闻弦自行训练的权重和统计表。未打包原始对话、上游预训练模型或解码脚本。镜像标注不代表原始文本的再分发授权 |
| 成语与古诗文 `prediction/classics.bin` | [码谱 chinese-dictionary](https://github.com/mapull/chinese-dictionary/tree/e804ada333b68afddfdccbe8dcc938a72da157a7)、[JackeyGao 等 chinese-poetry](https://github.com/chinese-poetry/chinese-poetry/tree/b8594f81a89752241442f2ce267d6f66f96704ee) | MIT | 转简、分句、注音，增补常用成语和诗文例句，编译为离线索引 | 已附[成语许可](licenses/dictionary-MIT.txt)和[诗文许可](licenses/poetry-MIT.txt) |
| 拼音拆字与笔画查字 `prediction/shapes.tsv`、笔画键盘 `prediction/strokes.tsv` | [© 2015 開放詞典《漢語拆字字典》](https://github.com/kfcd/chaizi/tree/e177ab54ce4edf255315a60593ffecbd8167e96b)、[takushun-wu 笔画排序数据库](https://github.com/takushun-wu/han-ideographs-stroke-order/tree/9fda75e04642ea9aec17afa0434c91b2fd6a90df) | 拆字 [CC BY 3.0](licenses/chaizi-CC-BY-3.0.txt)，笔顺 [CC0](licenses/han-ideographs-CC0.txt) | 部件转拼音、补充别称、转换笔画代码并按词频归并 | [署名与改编说明](licenses/shapes-NOTICE.txt)和许可文件随包提供 |
| 中文二元组、基础重排与简拼排序模型训练语料 | 12 份 CC0 文本（Common Voice zh-CN/zh-TW 句子、irvin/cc0-sentences zh-TW），逐文件 SHA-256 固定在 training/build_prediction.py | CC0 | training/build_open_corpus.py 转简、按标点切句、去重、过滤含隐私字样的句子（每 20 句留 1 句做测试），用 data/lexicon.tsv 最大概率切分统计 `bigram.tsv`（次数≥2），并用 training/tiny_lm.py 训练字级小 Transformer `model.onnx`（2.60M 参数，词表 4264 字）。训练集另用于 [非完整输入排序](docs/incomplete-input-ranking.md)，随包仅发布数值权重 | 2026-12-13 起替换原评论语料，原始文本不随包分发 |
| （已移除）评论语料 | SophonPlus/ChineseNlpCorpus（ChnSentiCorp_htl_all、waimai_10k） | 上游仓库无 LICENSE，数据爬自携程和外卖平台用户评论，没有再分发或商用授权 | 0.1.40 之前用于 `bigram.tsv` 和 `model.onnx`；现已不进 APK、不参与任何随包数据的训练 | 只在开发机上保留旧评测集 `data/test.tsv` 作内部对照，不分发 |
| 五笔 86 码表 | [rime/rime-wubi 的 wubi86.dict.yaml](https://github.com/rime/rime-wubi/blob/152a0d3f3efe40cae216d1e3b338242446848d07/wubi86.dict.yaml)，Gong Chen、Yu Yuwei、Chen Xing 等贡献者 | LGPL-3.0（全文见 [licenses/LGPL-3.0.txt](licenses/LGPL-3.0.txt)） | `android/tools/build_wubi.py` 转为 `wubi.tsv`，单独的资源文件，可替换 | 按链接中的固定提交重建，87,461 条记录与打包数据一致。随附许可文本 |
| Zinnia 手写识别算法 | [Taku Kudo / Zinnia](https://github.com/taku910/zinnia/tree/master/zinnia) | BSD-3-Clause | 识别算法的 Java 移植（`Handwriting.java`） | 随包附 [BSD 许可](licenses/zinnia-BSD.txt) |
| Tegaki 手写模型 handwriting-zh_CN | [Tegaki 简体中文模型 0.3 源码包](https://deb.debian.org/debian/pool/main/t/tegaki-zinnia-simplified-chinese/tegaki-zinnia-simplified-chinese_0.3.orig.tar.gz) | LGPL-2.1+（全文见 [licenses/LGPL-2.1.txt](licenses/LGPL-2.1.txt)） | `android/tools/convert_zinnia.py` 转为 `hw.bin`，单独的资源文件，可替换 | 已从链接所示的 0.3 包重建，结果与打包数据一致。随附许可文本 |
| wordfreq 英文词频 | [rspeer/wordfreq 3.1.1](https://pypi.org/project/wordfreq/3.1.1/) | 数据 [CC BY-SA 4.0](licenses/CC-BY-SA-4.0.txt)（Robyn Speer 等） | `android/tools/build_english.py` 取前 5 万词生成 `en_words.tsv` | 衍生数据按 CC BY-SA 4.0 署名并以相同许可提供 |
| 英文二元组 | Project Gutenberg 文本（经 NLTK gutenberg 语料） | 公有领域 | 统计二元组生成 `en_bigram.tsv` | — |
| 中文后缀统计 | [irvin/cc0-sentences](https://github.com/irvin/cc0-sentences) 提交 `b473f2a3ee52920dce26d86cc02117479e257c18` 和 [Common Voice 句子来源说明](https://github.com/common-voice/common-voice#licensing-and-content-source) 提交 `d0e798bd58863940558aba849b68c48a29265cc9` | 所选句子按上游 CC0 声明使用 | 12 份文本去重、转简、统计重复后缀关系，与自编搭配合成 `prediction/context.tsv`。Rust 也内置此表 | 文件清单与逐文件 SHA-256 见 [构建器](training/build_prediction.py)，原始快照不随包分发 |

## 日常用语与长句预测

Android 的[中文跨词预测](docs/prediction-updates.md#中文语境预测)模型 `semantic-zh.bin` 使用下表 LCCC-base、CC0 中文句子、MASSIVE 和 CrossWOZ 的中文训练分区。文件包含字表和量化的双编码器参数，沿用相应来源的署名和使用限制。配套的 `topics-zh.bin` 用上述训练分区拟合常规候选的排序权重。共享词、读音、局部释义和主题线索来自项目中文兴趣词库与[跨包词义登记表](training/words/locale_domains/social/reuse.tsv)。词义关联与上下文投影使用下表 BGE 模型离线计算。分级线索还使用 Qwen3-0.6B-Base 对词库构造的提示离线打分。键盘只在启用了相符版本的兴趣词库时使用对应索引。

[中文对话候选](docs/dialogue-prediction.md)的 `dialogue-zh.bin`、`dialogue-next.bin`、`dialogue-split.onnx` 和 `aligned-zh.bin` 复用下表中 LCCC-base、CC0 中文句子、MASSIVE 和 CrossWOZ 的训练分区。桌面及 iOS 资源中的 `dialogue-keys.bin` 和 `initials.bin` 由对应模型转换。沿用这些来源的使用限制，LCCC 原始对话的商业使用权限仍未明确。应用只带预测所需的词条、量化统计及模型参数。CS-Dialogue、ASCEND 和 [CPED 测试分区](https://github.com/scutcyr/CPED/tree/1e4b81c28a123f22387e06664f37e5dc9322380f)在本轮仅作离线对照。

[中文场景与续写](docs/fields-prediction.md)的 `fields-zh.bin` 复用本节的四路训练分区、已校读的对话短语和基础词典，增加项目整理的行业与日常写法、自编场景训练样例及训练分区内的相邻搭配。模型保留词形、读音映射和量化统计，沿用对应来源的署名与使用限制。资料中的外部专业术语表、公开引文和广告表没有作为新增词表导入。详见[训练范围和复核方法](training/fields/README.md)。

短语表另参考 amzxyz 及万象词库贡献者的[万象词库](https://github.com/amzxyz/rime-wanxiang-data/tree/aea2b289f60833f1a34c75a4cf16ecb42062802e/dicts)同一快照中的 `abbrev.dict.yaml` 和 `t9_abbrev.dict.yaml`，依 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) 使用，许可原文见 `licenses/CC-BY-4.0.txt`。提取词形后去重，以训练集频次筛选，用本地基准词典重新校读和评分，不采用上游快捷码和原次序。另用项目内编选的中文对话词表、语法模板和自编短语。[文件校验、流行词核对来源和生成方式](training/dialogue/README.md)。

[常用字词调频和手写注音](docs/common-frequency.md)使用下述 LCCC-base 与 CC0 中文句子的训练分区，统计字词出现的分句数。Android 的 `frequency-zh.bin` 和桌面、iOS 的 `pinyin.bin` 使用这些聚合统计调整内置词条分数。手写提示还根据字频筛选需要标注的字。沿用下文的数据使用范围和限制。

轻量原生引擎的 `nine-spans.bin` 仅使用下文 MASSIVE 1.1 中文和 CrossWOZ 的训练分区，按消息去重计数并导出四字搭配的指纹和量化权重。沿用对应的署名和使用条件，处理步骤见[生成器](training/spoken/nine_spans.py)。

本次更新的 `nine-initials.bin`、`nine-order.bin`、`nine-short.bin` 和 `nine-phrases.bin` 沿用下述九键模型和训练分区，以及已整理的中文对话选词表。新训练只读训练分区，生成的补充数据包含高频数字组合的离线模型输出、词表编号和分档频次。原始对话、题名、输入记录、评测样本和其他引擎的输出均不随包分发。LCCC 的原始数据使用限制见下文。

Android 0.2.20 Beta 的[九键简拼排序表](docs/initials-ranking-2026-12-26.md)在原表基础上使用下述 LCCC-base 和 CC0 中文句子的训练分区。P9R3 增加了分句开头的量化频次和可由现有词表还原的高频短语组合，沿用数据来源的使用限制。CS-Dialogue、ASCEND、[KdConv](https://github.com/thu-coai/KdConv) 和 LCCC 留出分区仅用于本轮离线评测。

Android 0.2.12 Beta 的[九键整句预测](docs/nine-key-initials.md)包括 `nine-initials.bin` 和 `nine-order.bin`。数字简拼模型在下述 LCCC-base、CC0 中文句子、MASSIVE 和 CrossWOZ 的训练分区上学习。另根据本地中文对话选词表的独立用法、首选读音和清洗后训练分句的频次下界调整采样。排序表从训练统计和已有中文模型生成。应用不附原始对话、选词表、公开网页摘录或评测样本。沿用下述来源及使用限制，LCCC 原始对话的商用权限仍未明确。另用 [CPED 测试分区](https://github.com/scutcyr/CPED/tree/1e4b81c28a123f22387e06664f37e5dc9322380f)中的影视对白做离线对照，仅报告汇总指标。

Android 0.2.11 Beta 的[口语预测](training/spoken/README.md)延续下表及上文的来源与使用限制。`aligned-zh.bin` 中的短句读音参数使用 LCCC-base、上述 CC0 中文句子、MASSIVE 和 CrossWOZ 的训练分区。`spoken.bin` 在 LCCC-base 训练分区统计预先限定的短句结构，另用自编中文口语及流行语。`spoken-en.tsv` 由 SODA、Tatoeba 英文及 MASSIVE 英文训练分区的聚合词频和自编短语表制成。原始对话、验证集、测试集均不装入 APK。LCCC 原始对话的商业使用权限仍未明确。对照回放另使用 ASCEND、CS-Dialogue 和 DiaBLa 的测试数据。

多语言兴趣词库由[原有中文专题](training/words/domains/README.md)与[多语言专题](training/words/locale_domains/README.md)编选，原词和读音按语言及地区保留。来源和用例索引见各自目录的 `sources.tsv`、`evidence.tsv`。示例、原词和简短说明随相应目录或选定的词库提供。来源链接仅用于核对词语用法。

0.2.5 开发版增加了长简拼模型 `aligned-zh.bin` 和词典统计表 `chat-spellings.bin`。前者在原中文训练分区上以拼音首字母为输入训练，后者只记录已有词典读音的索引和量化频次。开发版延续下文所列中文来源与限制。[无上文评测](docs/cold-initials.md) 中新增的 CS-Dialogue 与 ASCEND 样本只用于离线对比。

0.2.4 Beta 重训了 `keys.onnx`、`sentence.bin`，加入 `daily-zh.bin`、`daily-en.bin`、`daily-zh-links.bin` 和 `daily-initials.bin`。下表补充这些文件及 V3 语言包的来源。输入法只加载离线参数、字词表和聚合统计。数据版本与哈希见 [语料清单](training/daily/sources.tsv) 和 [离线模型清单](training/daily/teachers.tsv)。

| 资料与署名 | 用途与处理 |
| --- | --- |
| Jack G. M. FitzGerald 等，[MASSIVE 1.1](https://www.amazon.science/code-and-datasets/massive)，© Amazon.com Inc. or its affiliates。原始英语来自 Bastianelli 等的 [SLURP](https://aclanthology.org/2020.emnlp-main.588/)，包括原句和本地化版本。两者均按 [CC BY 4.0](licenses/CC-BY-4.0.txt) 提供 | 筛选九个语言区域的请求文本，规范化、去重、分词、模拟按键并训练。V3 各语言包另附署名 |
| Wang 等，[LCCC-base](https://github.com/thu-coai/CDial-GPT#disclaimer)，[固定镜像](https://huggingface.co/datasets/silver/lccc/tree/5bd582fa28cd7143f2f9c852e08e23089d677c44) | 删除与验证、测试重叠的句子后，用于中文候选、拼音和九键。延续上表的授权限制，原始对话的商业使用权限未明确。本次 Beta 用于预测效果测试，原始对话不随包发布 |
| Zhu 等，[CrossWOZ](https://github.com/thu-coai/CrossWOZ/tree/df82c9fdff91b9b130f2d6b89110d3870ba6260e)，[Apache 2.0](LICENSE) | 仅取众包用户请求，过滤、分词并编码为训练样本 |
| Hyunwoo Kim 等，[SODA](https://huggingface.co/datasets/allenai/soda)，[CC BY 4.0](licenses/CC-BY-4.0.txt) | 英语合成日常对话。按发言切句、过滤、去重并转换成词和按键序列 |
| [Tatoeba 英语贡献者](licenses/daily-en.txt)，[原始导出](https://downloads.tatoeba.org/exports/per_language/eng/)，[CC BY 2.0 FR](https://creativecommons.org/licenses/by/2.0/fr/) | 仅使用有作者的句子，经清洗和分词后训练英文模型。作者名单另随包提供 |
| 北京智源人工智能研究院，[BGE-small-zh-v1.5](https://huggingface.co/BAAI/bge-small-zh-v1.5)，[MIT](licenses/FlagEmbedding-MIT.txt) | 离线编码固定词表和项目整理的释义，用相似度调整共现词对、提取话题词义线索，并以训练前文拟合小型量化投影。安装包不含教师编码器及原始向量矩阵 |
| 阿里云通义千问团队，[Qwen3-0.6B-Base](https://huggingface.co/Qwen/Qwen3-0.6B-Base/tree/da87bfb608c14b7cf20ba1ce41287e8de496c0cd)、[Qwen3-1.7B-Base](https://huggingface.co/Qwen/Qwen3-1.7B-Base/tree/ea980cb0a6c2ae4b936e82123acc929f1cec04c1)，[Apache 2.0](LICENSE) | 本地蒸馏实验。用公开训练语料的左侧文字得到候选分布，参与小模型训练。0.6B 版还用于离线计算中文词条、释义与候选线索的关联强度。教师模型、分词器和逐句输出不随输入法分发 |

下列来源只用于离线评测。报告保留汇总统计。数据清洗、文字占位符和分词只在训练工作目录内进行，原话、说话人资料和音频不打包。

| 测试场景 | 来源 |
| --- | --- |
| 独立交流、提问和翻译文本 | [OpenAssistant OASST2](https://huggingface.co/datasets/OpenAssistant/oasst2)、Bawden 等的 [DiaBLa](https://huggingface.co/datasets/rbawden/DiaBLa)、[OmniL2L](https://huggingface.co/datasets/kalixlouiis/OmniL2L)、智源的 [COIG](https://huggingface.co/datasets/BAAI/COIG) |
| 中文逐词猜测 | Pan、Yan、Richter、Shu、Kliegl，[北京句子语料库](https://doi.org/10.3758/s13428-021-01730-2)的 [BSC.Word.Info.v2 词表](https://osf.io/vr3k8/)。使用文本、词序与汇总猜中率。未获取眼动记录，未见明确的开放再分发许可 |
| 英语句末填空 | Peelle 等，[Completion norms for 3085 English sentence contexts](https://doi.org/10.3758/s13428-020-01351-1)，[汇总表](https://osf.io/jnhqb/)，[CC BY 4.0](licenses/CC-BY-4.0.txt)。转为小写并取表中排第一的回答 |
| 日语逐段猜测 | Hao、Sakai、Li、Yan，[The Japanese Sentence Corpus](https://doi.org/10.3758/s13428-026-03229-0)，[JSC 词表](https://osf.io/4ny5w/)。仅取文字、顺序与汇总估计 |
| 韩语句末补全 | Song 等，[The Korean Speech Recognition Sentences](https://doi.org/10.1044/2023_JSLHR-23-00137)，补充材料 S1。[CC BY 4.0](licenses/CC-BY-4.0.txt)。使用可预测和中性条件的文字与母语者填空比例 |
| 俄语逐词猜测 | Laurinavichyute 等，[Russian Sentence Corpus](https://osf.io/x5q2r/)，[CC BY 4.0](licenses/CC-BY-4.0.txt)。仅取词表中的句子、词位和汇总猜中比例 |
| 法语、德语句末填空 | Brunel 等的[法语句末填空研究](https://doi.org/10.3758/s13428-025-02604-7)及[统计表](https://osf.io/7pc46/)，[CC BY 4.0](licenses/CC-BY-4.0.txt)。Sterner 等的 [Munich Sentence Database](https://doi.org/10.3758/s13428-026-02993-3) 及[统计表](https://osf.io/ktnze/)。仅取文字和最高频回答，未下载音频 |
| 西班牙语、葡萄牙语句末填空 | Angulo-Chavira 等的[墨西哥西班牙语研究](https://doi.org/10.3758/s13428-023-02160-y)及[汇总表](https://osf.io/js359/)。Frade 等的[欧洲葡萄牙语研究](https://doi.org/10.3758/s13428-023-02196-0)及[汇总表](https://osf.io/85xy3/)。取最高频回答及其比例 |
| 中文合成日常对话 | OpenCSG [Chinese SmolTalk](https://huggingface.co/datasets/opencsg/smoltalk-chinese/tree/5edf5d0d7b06794755cf78b274a150a4efe1c9d4)，仅取 `everyday` 的模拟用户发言，Apache 2.0 |
| 中文任务和主题对话 | Quan 等的 [RiSAWOZ](https://huggingface.co/datasets/GEM/RiSAWOZ)，CC BY 4.0。Zhou 等的 [KdConv](https://github.com/thu-coai/KdConv/tree/653db76432de09a004ba708a68f8bbd5500e6bec)，Apache 2.0 |
| 访谈和中英混说 | Cook 等的 [Corpus of Spoken Mandarin](https://data.mendeley.com/datasets/4nz3mv2bj7/1)，CC BY 4.0。Lovenia 等的 [ASCEND](https://huggingface.co/datasets/CAiRE/ASCEND)，仅使用转写文本，CC BY-SA 4.0 |
| 普通话自发对话 | 北京智源人工智能研究院 [CS-Dialogue](https://huggingface.co/datasets/BAAI/CS-Dialogue/tree/43a8787bd5629fbeea2ea7341adc87125f0d5a1e)，[CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/)。限本地非商业评测。仅切分转写文本并汇总结果，不使用录音、人口统计信息或原始对话训练模型 |
| 日文编辑框恢复 | [Universal Dependencies Japanese GSD](https://universaldependencies.org/treebanks/ja_gsd/index.html) 2.17，CC BY-SA 4.0 |

## 按需下载的语言包

从 0.1.52 起，日语、韩语、西班牙语、法语、德语、葡萄牙语和俄语的版型、词表、表情关键词与模型权重按语言下载。安装后从「输入法 → 键盘语言」点选相应语言，打开「数据来源与许可」即可离线查看包内的 `NOTICE.txt`。原始语料和训练工具不随语言包分发。详见[训练与评测](docs/language-packs.md)、[来源摘要](training/languages/sources.sha256)和[生成脚本](training/languages/prepare.py)。

| 来源 | 许可和用途 |
| --- | --- |
| [Tatoeba 句子](https://tatoeba.org/en/downloads)，2026-12-12 快照 | [CC BY 2.0 FR](https://creativecommons.org/licenses/by/2.0/fr/)。按署名筛选、去重和分词，生成词表、搭配与模型。每包列出对应贡献者、来源、变更与许可 |
| [Unicode CLDR 49.0.0](https://github.com/unicode-org/cldr-json/tree/49.0.0) | [Unicode License v3](licenses/Unicode-License-V3.txt)。抽取各语言的表情名称和关键词，转换为查询索引，许可随包附带 |
| [UniDic 2.1.2](https://github.com/polm/unidic-lite) | 仅日语分词与读音分析。随日语包附 BSD 许可和声明 |
| Youngsook Song (2018), [Chatbot_data_for_Korean v1.0](https://github.com/songys/Chatbot_data/tree/4cf20d13fc46f5037fd1c531cd566e2dd9f72974) | [MIT](https://github.com/songys/Chatbot_data/blob/4cf20d13fc46f5037fd1c531cd566e2dd9f72974/LICENSE)。韩语问答经过滤与分词后参与词频统计、训练与分区评测，许可随包附带 |
| coastral, [korean-writing-style-instruct](https://huggingface.co/datasets/coastral/korean-writing-style-instruct/tree/9f31462314f07847534fd13f7406c330ab15d156) | [Apache 2.0](LICENSE)。韩语 V2 取合成日常对话，去掉角色、问题模板和重复句，用于训练和独立回放。包内附来源、变更说明及许可原文，不附原始对话 |
| mkd-chanwoo, [keural-conversation-ko](https://huggingface.co/datasets/mkd-chanwoo/keural-conversation-ko) | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)。合成韩语日常对话经过滤、去重与分词，仅补充训练集 |

## 仅在开发 / 测试中使用（不随包分发）

（另：维基百科标题，fcitx5-pinyin-zhwiki 0.3.0.20260416 打包的 zhwiki-20260401 all-titles，CC BY-SA 4.0。training/build_lexicon.py --wiki-out 可生成，默认不进包。）

| 组件 | 许可 | 用途 |
| --- | --- | --- |
| tract-onnx（Rust） | MIT / Apache-2.0 | Rust 引擎的端侧推理 |
| PyTorch | BSD-3-Clause | 训练小 Transformer |
| [opencc-python-reimplemented](https://github.com/yichen0831/opencc-python) | Apache-2.0 | 制作古诗文简体索引，应用不包含该工具 |
| Make Me a Hanzi | LGPL-3.0（数据为 Arphic Public License 衍生） | 只用于手写识别的离线评测 |
| ONNX Runtime 桌面版 1.20.0 | MIT | JVM 上跑评测 |
| [UD Chinese GSDSimp](https://universaldependencies.org/treebanks/zh_gsdsimp/index.html) r2.17 | CC BY-SA 4.0 | 只用于通用测试，使用分词标注与读音，保留汇总结果 |
| [Tatoeba 普通话句子](https://tatoeba.org/en/downloads) | 普通导出 CC BY 2.0 FR，贡献者为各句的 Tatoeba 作者 | 仅限离线对照和模拟授权实验，通用词库不从该样本训练。未附原句或个人模型 |
| jieba、pypinyin、opencc-python-reimplemented | 生成器与评测脚本依赖 | 版本和本地使用方法见 [复现说明](docs/prediction-reproduce.md)，代码不打入 APK |

## 数据包

原有数据包（`shurufa-data.tar.gz`）不含用户状态文件（如 `user.tsv`、`en_user.tsv`、`clips.txt`）。演示程序 `engine/src/bin/demo.rs` 默认把学习状态写到用户状态目录下的 `prelude/demo.tsv`，也可通过第二个参数指定路径。新增预测表和示例词源在 `prediction/` 中单独维护。测试文本及发布前核查见 [预测报告](docs/prediction-evaluation.md)。

## 构建时的来源核对

1. 评论语料：已核实无许可（上游无 LICENSE，内容爬自商业平台），2026-12-13 已用 CC0 语料重建二元组和重排模型替换。
2. 继续补全旧资源的上游提交号、版本和散列。ONNX Runtime 与新增预测语料已有固定散列。
3. 五笔原始词表 SHA-256 为 `f833d86b72341fe82e069a425b6625f29ef85f1bc0f34f6fb7975fe514888b5a`。Tegaki 0.3 源码包 SHA-256 为 `63f29e7d7c7a71e94ab003353924304ab2a870a8e220a77800cf984c0620d41f`。使用包中的 `handwriting-zh_CN.model` 转换，原始 XML 和重建说明在同一归档中。

## Unicode Emoji 18.0 与 CLDR 49 中英文注释

- [Emoji 18.0 测试序列](https://www.unicode.org/Public/18.0.0/emoji/emoji-test.txt)提供完整表情、分组和顺序。[CLDR JSON 49.0.0](https://github.com/unicode-org/cldr-json/tree/49.0.0) 的中文注释与派生注释提供名称、关键词和肤色说明。
- [生成器](android/tools/build_emoji.py)校验源文件摘要，生成 `android/emoji/` 下的目录、中文关键词和读音表。读音由 pypinyin 在构建时生成。输入法在本机按名称、同音词、使用情况和字体支持筛选候选。
- [英文索引生成器](android/tools/build_english_emoji.py)读取同版本的[英文注释](https://github.com/unicode-org/cldr-json/tree/49.0.0/cldr-json/cldr-annotations-full/annotations/en)和[派生注释](https://github.com/unicode-org/cldr-json/tree/49.0.0/cldr-json/cldr-annotations-derived-full/annotationsDerived/en)，按已有目录的基础序列筛选，并补充日常聊天的别名和排序。
- Unicode 数据按 [Unicode License V3](licenses/Unicode-License-V3.txt) 随包提供。实际图形由设备字体绘制。

## 手写识别 CNN 模型（android/models/hwcnn.onnx）
- 自研训练产物，作为可替换的独立数据文件随 App 分发；推理代码 HwCnn.java 按 Apache-2.0。
- 训练数据：Make Me a Hanzi `graphics.txt`（Arphic Public License，源自文鼎 PL 楷体）；字体 LXGW WenKai、ZCOOL XiaoWei、ZCOOL KuaiLe、Ma Shan Zheng（SIL OFL 1.1）。未使用 CASIA/SCUT 等非商用数据集。
- 模型权重是否受上述许可约束为假设判断（按训练产物理解），待核实。

## 外观预设的配色

「开发者配色」分组使用下列项目公布的颜色值，键面和底纹由闻弦绘制，未包含这些项目的代码或图片。Nord、Tokyo Night 和 Everforest 的浅色版调整了部分颜色的明度。

| 配色 | 来源 | 许可 |
| --- | --- | --- |
| Catppuccin | [catppuccin/catppuccin](https://github.com/catppuccin/catppuccin)，© 2021 Catppuccin | MIT |
| Nord | [nordtheme/nord](https://github.com/nordtheme/nord)，© 2016-present Sven Greb | MIT |
| Gruvbox | [morhetz/gruvbox](https://github.com/morhetz/gruvbox) | MIT/X11 |
| Rosé Pine | [rose-pine/rose-pine-theme](https://github.com/rose-pine/rose-pine-theme)，© 2023 Rosé Pine | MIT |
| Tokyo Night | [folke/tokyonight.nvim](https://github.com/folke/tokyonight.nvim) | Apache-2.0 |
| Everforest | [sainnhe/everforest](https://github.com/sainnhe/everforest)，© 2019 sainnhe | MIT |
