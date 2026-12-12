# shurufa · 跨平台智能输入法（第一阶段原型）

核心是**候选词预测引擎**（Rust，可编译到 Windows/macOS/Linux/Android/iOS）：
拼音切分 → 词典 → 整句解码（n-gram + 用户模型）→ 小型 Transformer 重排 → 联想。
架构设计见 [docs/architecture.md](docs/architecture.md)。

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

演示里：输入拼音回车出候选，输入数字选择（可分段选，整句完成后自动学习），空行看联想；
`:ctx 文本` 设置上文，`:scene 名称` 切场景，`:privacy on` 隐私模式，`:alpha 0.3` 调神经权重。

## 评测结果（2026-12-12，容器内 CPU 单线程）

测试集：从两份评论语料中按整条评论留出（不参与训练），取 4–12 字短句，输入为无分隔全拼。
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
training/    数据构建、小型 Transformer 训练/微调/导出
docs/        架构文档
data/        生成的数据与模型（不入库）
```
