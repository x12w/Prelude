# shurufa · 跨平台智能输入法（第一阶段原型）

Prelude 的 Android 键盘使用 Java 引擎，Rust 提供跨平台原型、命令行演示和 C 接口。两端共享通用预测词表和上下文统计，各自实现解码和排序。

## 0.1.21 候选预测预览

- 输入拼音可以点选带“补”的完整词。没有拼音时，空白框显示常用开头，已有文字时根据光标前内容联想下一词。
- Android **设置 → 候选与词库** 可选择、撤销用于学习的记录，或导入、跟踪扩展词库。中文历史默认留在本机，未经确认的记录默认不参与个人预测。即时调频另设开关，默认关闭。
- [使用与隐私](docs/prediction-updates.md) · [实测与回退项](docs/prediction-evaluation.md) · [构建与复现](docs/prediction-reproduce.md) · [可选的 140 词扩展包](prediction/examples/Prelude.tsv)

两端都可以离线预测。下文是 Rust 原型的启动方法和历史实验。当前 Android 版本请使用上方的实测报告。早期设计见 [架构草案](docs/architecture.md)。

## 快速开始

```bash
# 1. 准备数据（jieba 词典 + 评论语料，仅用于原型，不随仓库分发）
pip install pypinyin torch onnx
pip download jieba --no-deps --no-binary :all: -d /tmp/jieba && tar xzf /tmp/jieba/jieba-*.tar.gz -C /tmp/jieba
curl -LO https://raw.githubusercontent.com/SophonPlus/ChineseNlpCorpus/master/datasets/waimai_10k/waimai_10k.csv
curl -LO https://raw.githubusercontent.com/SophonPlus/ChineseNlpCorpus/master/datasets/ChnSentiCorp_htl_all/ChnSentiCorp_htl_all.csv
python3 training/build_data.py --jieba-dict /tmp/jieba/jieba-0.42.1/jieba/dict.txt \
    --corpus waimai_10k.csv ChnSentiCorp_htl_all.csv --out data

# 2. 训练小型 Transformer（CPU 约 15–30 分钟，可选；没有模型时引擎自动退回纯 n-gram）
python3 training/tiny_lm.py train --corpus data/corpus.txt --out data/lm --steps 4000

# 3. 交互演示 / 评测
cd engine
cargo run --release --bin demo -- ../data
cargo run --release --bin eval -- ../data 600
cargo test --release
```

演示中输入拼音回车出候选，用数字选择，空行查看联想。`:ctx 文本` 设置上文，`:scene 名称` 切场景，`:privacy on` 启用隐私模式，`:alpha 0.3` 调整神经权重。通过 `:history` 查看可学习记录，再用 `:approve 序号` 或 `:revoke 序号` 授权或撤销。

## 历史评测（2026-12-12，容器内 CPU 单线程）

本节保留初版训练和即时学习实验。其测试样本存在文本重复，条件与当前默认的确认后学习不同，不能与 0.1.21 的对照直接比较。

初版按整条评论划分两份评论语料，取 4–12 字短句，输入为无分隔全拼。不同评论可能出现相同短句。
指标：整句首选命中率 top1、前三命中率 top3。

| 配置 | top1 | top3 | 平均延迟 | P95 |
|---|---|---|---|---|
| A 纯 n-gram | 71.5% | 81.0% | 10.0ms | 20.9ms |
| B + 小型 Transformer（α=0.3） | **75.3%** | **85.2%** | 32.1ms | 50.7ms |
| B + 小型 Transformer（α=0.5） | 75.3% | 84.7% | 36.1ms | 58.6ms |
| B + 小型 Transformer（α=0.7） | 73.8% | 84.0% | 36.4ms | 58.0ms |

用户自适应（系统 n-gram 只用外卖评论训练，用户在酒店领域打字；前一半句子模拟逐段选词输入，后一半评测；关闭神经模型以单独观察用户模型）：

| 配置 | top1 | top3 |
|---|---|---|
| 学习前 | 49.8% | 64.2% |
| 学习 1976 句后 | **64.5%** | **75.7%** |
| 同上 + 隐私模式（不用用户数据） | 49.8% | 64.2% |

本地微调（`tiny_lm.py finetune`，只训最后两层，1:1 回放通用语料，150 步约 7 秒）：在 1000 句用户历史上困惑度 33.7 → 31.4（在训练数据上测得，未做留出验证）。

已知局限：
- 语料只有约 105 万字的评论文本，词典来自 jieba，离产品级还差很多；数字是原型间相对比较，不代表最终效果。
- 神经重排延迟偏高（16 个候选一批、FP32、无 KV 缓存）。下一步：INT8 量化、上文 KV 缓存复用、重排候选数自适应。
- 训练时模型没见过"上一句 + 本句"拼接的格式，上文利用还不充分；正式训练应保留篇章连续性。

## 目录

```
engine/      Rust 预测引擎（lib + C ABI + demo/eval）
android/     Android 键盘、设置、后台更新与回归工具
prediction/  两端的内置预测表、可编辑词源与可选词库
training/    数据构建、小型 Transformer 训练/微调/导出
docs/        架构文档
data/        生成的数据与模型（不入库）
```
