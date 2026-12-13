# 评论语料替换（2026-12-13）

## 授权核查结论
- SophonPlus/ChineseNlpCorpus 仓库没有 LICENSE 文件（LICENSE/LICENSE.md/LICENSE.txt 均 404），README 未声明许可。
- 用到的两份数据：ChnSentiCorp_htl_all（来源携程网，原数据集由谭松波整理）、waimai_10k（"某外卖平台收集的用户评价"）。内容是商业平台的用户评论，上游没有给出再分发或商用授权。
- 结论：不能随 APK 分发由它训练的 bigram.tsv / model.onnx。已移除。

## 替换
- 语料：training/build_prediction.py 里固定 sha256 的 12 份 CC0 文本（Common Voice zh-CN/zh-TW 句子，irvin/cc0-sentences zh-TW），OpenCC 转简。
- 构建：`python3 training/build_open_corpus.py --cache <cache> --lexicon data/lexicon.tsv --out data`，得到 68,176 句 / 87 万字，bigram 41,324 行，留出 3,569 句（data/open_test.tsv）。
- 模型：`training/tiny_lm.py train`（3000 步，CPU 约 6 分钟），2.60M 参数，词表 4264。

| 文件 | sha256 |
| --- | --- |
| bigram.tsv | fa6c440435291c1d0810aa14e855be21da207c7395a9ab0ad2378878cbd01f4f |
| lm/model.onnx | 241db30956a41acfbd596e6a4a353e22bbadb5bbe027806285f061c944647a5b |
| lm/vocab.txt | e8bc2e04a66617224e91fc0e2a2880addbe5855b9dc4c877bc6dfef8ef83150a |

## 评测（training/prediction_eval.py --split test，Tatoeba 网络不可达未含；jvmtest/compare.sh）

top1（括号内 top5），旧 = 评论语料，新 = CC0：

| 任务 | UD 旧 | UD 新 | 评论 旧 | 评论 新 |
| --- | --- | --- | --- | --- |
| 整句 200 | 67 (101) | **74 (105)** | 144 (165) | 114 (147) |
| 单词全拼 600 | 436 (532) | **453 (539)** | 518 (575) | 475 (558) |
| 简拼 450 | 76 (158) | **85 (189)** | 174 (265) | 121 (215) |
| 下一词 1000 | 64 (130) | **85 (162)** | 159 (288) | 61 (157) |
| 九键 200 | 35 (59) | **43 (69)** | 115 (140) | 75 (107) |

- UD（与两份语料都无关的通用书面语）全部提升。
- 评论集下降是预期内的：旧模型就是用同一批评论训练的，测试句与训练语料同领域。
- 风险：新语料以维基句子为主，偏书面；口语、聊天场景可能比旧版弱，需真机观察。后续可补充许可清晰的口语语料（如 Tatoeba CC BY 2.0 FR，需署名）。
- 整句延迟 p50 20.6 → 21.5ms（词表变大）。
