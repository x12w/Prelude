# 第三方组件与数据

Prelude 自研代码（`engine/`、`android/`、`training/`）以 Apache-2.0 发布，全文见 [LICENSE](LICENSE)。
桌面前端若 fork 小狼毫 / 鼠须管，该前端按 GPL-3.0 单独发布（全文见 [licenses/GPL-3.0.txt](licenses/GPL-3.0.txt)）。

下表列出安卓测试包和数据包里用到的第三方内容。"状态"一列标出还没核实完的地方：对外分发前要逐项完成。

## 随安卓 APK 分发

| 组件 | 版本 / 来源 | 许可 | 在本项目中的用途和修改 | 状态 |
| --- | --- | --- | --- | --- |
| ONNX Runtime（Android） | com.microsoft.onnxruntime:onnxruntime-android 1.22.0（Maven Central），AAR SHA-256 `04a4617a…7dbfe2` | MIT | 原生库原样打包；Java 层用同版本 sources.jar 以 Java 8 字节码重新编译，代码未改动 | 需在 APK 内附 MIT 许可原文 |
| jieba 词典 dict.txt | github.com/fxsjy/jieba | MIT | 词表与词频，经 `training/build_data.py` 转为 `lexicon.tsv`（加注音、过滤） | 需记录所用提交号 |
| pypinyin | PyPI | MIT | 构建期给词语注音，不随包分发代码 | — |
| 评论语料 | SophonPlus/ChineseNlpCorpus（酒店、外卖评论） | 上游未给出明确许可 | 构建 `bigram.tsv` 和训练小 Transformer（`model.onnx`） | **待核实授权**；正式发布前应换成许可清晰的语料 |
| 五笔 86 码表 | rime/rime-wubi wubi86 | LGPL-3.0（全文见 [licenses/LGPL-3.0.txt](licenses/LGPL-3.0.txt)） | `android/tools/build_wubi.py` 转为 `wubi.tsv`，单独的资源文件，可替换 | 需记录提交号；分发时附许可并说明获取方式 |
| Zinnia 手写识别算法 | taku910/zinnia | BSD-3-Clause | 识别算法的 Java 移植（`Handwriting.java`） | 需在 APK 内附 BSD 许可原文 |
| Tegaki 手写模型 handwriting-zh_CN | Tegaki 项目 | LGPL-2.1+（全文见 [licenses/LGPL-2.1.txt](licenses/LGPL-2.1.txt)） | `android/tools/convert_zinnia.py` 转为 `hw.bin`，单独的资源文件，可替换 | 需记录版本；分发时附许可并说明获取方式 |
| wordfreq 英文词频 | rspeer/wordfreq | 数据 CC BY-SA 4.0（Robyn Speer 等） | `android/tools/build_english.py` 取前 5 万词生成 `en_words.tsv` | 衍生数据按 CC BY-SA 4.0 署名并以相同许可提供 |
| 英文二元组 | Project Gutenberg 文本（经 NLTK gutenberg 语料） | 公有领域 | 统计二元组生成 `en_bigram.tsv` | — |

## 仅在开发 / 测试中使用（不随包分发）

| 组件 | 许可 | 用途 |
| --- | --- | --- |
| tract-onnx（Rust） | MIT / Apache-2.0 | Rust 引擎的端侧推理 |
| PyTorch | BSD-3-Clause | 训练小 Transformer |
| Make Me a Hanzi | LGPL-3.0（数据为 Arphic Public License 衍生） | 只用于手写识别的离线评测 |
| ONNX Runtime 桌面版 1.20.0 | MIT | JVM 上跑评测 |

## 数据包

对外数据包（`shurufa-data.tar.gz`）按白名单生成，只含上面列出的数据文件和训练脚本输出，**不含任何用户状态文件**（如 `user.tsv`、`en_user.tsv`、`clips.txt`）。演示程序 `engine/src/bin/demo.rs` 的学习状态默认写到系统临时目录，不再写进数据目录。

## 还没完成的核查

1. 评论语料的授权：未确认，正式发布前要替换或取得许可。
2. 各上游的具体提交号 / 版本号与散列：目前只有 ONNX Runtime 固定了散列。
3. APK 内的许可原文：关于页列出了组件和许可名称，正式版要附上全文。

## Unicode CLDR（表情注释）
- 用途：`android/emoji/emoji.tsv` 表情触发词表，由 `android/tools/build_emoji.py` 从 cldr-json `cldr-annotations-full/annotations/zh/annotations.json` 生成。
- 许可：Unicode License V3，见 `licenses/Unicode-License-V3.txt`。

## 手写识别 CNN 模型（android/models/hwcnn.onnx）
- 自研训练产物，作为可替换的独立数据文件随 App 分发；推理代码 HwCnn.java 按 Apache-2.0。
- 训练数据：Make Me a Hanzi `graphics.txt`（Arphic Public License，源自文鼎 PL 楷体）；字体 LXGW WenKai、ZCOOL XiaoWei、ZCOOL KuaiLe、Ma Shan Zheng（SIL OFL 1.1）。未使用 CASIA/SCUT 等非商用数据集。
- 模型权重是否受上述许可约束为假设判断（按训练产物理解），待核实。
