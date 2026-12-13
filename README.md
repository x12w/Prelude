# Prelude / 闻弦 · 中文输入法

闻弦是一款以离线预测为主的中文输入法。Android 版支持全键拼音、九键拼音、五笔、手写和英文。输入时可以选择整句候选、拼音补全和表情，未输入拼音时会根据光标前的文字给出句首建议或下一个词。

## Android 0.1.46

- **首次使用**　按引导启用并切换到 Prelude，在“系统、浅色、深色”中选择显示模式，再选择键盘配色和按键样式。首页的“点此试打”可以直接试用。
- **拼音分词**　快速连打时保留已经显示的分隔，停顿后按最新候选调整。按键和候选即时响应，也可随时手动分词。
- **应用更新**　在“设置 → 关于 → 检查更新”确认下载。选“后台下载”后，通知栏显示进度和校验结果。关闭通知时仍可点“检查更新”查看进度。
- **键盘自定义**　在“外观 → 键盘自定义”分别设置全键拼音、九键拼音、五笔、英文、手写和全屏手写。拖动按键或模块调整排布，添加数字行、快捷符号行。点“试打”验证手感，再点“保存”。[布局与预设说明](docs/keyboard-layouts.md)
- **批量布局**　在“布局 → 多选”点选、滑选、选整行或整列。可以整组交换、移除、统一宽高、对齐或等距排列。调整一个键或模块时，所在行列按比例重新分配空间。
- **符号候选**　全键和九键输入 `jia`、`jian`、`dengyu`、`baifenbi`，可以点选 `+`、`-`、`=`、`%`。在“设置 → 智能输入”中可以单独关闭。输入标点后等待新联想期间，候选栏保持显示。
- **符号映射**　提供闻弦默认、中文标点、英文符号、数字分层四套预设。长按和上滑可以使用不同符号。九键拼音栏的常用标点也能改。
- **大写锁定**　点一次大写键输入一个大写字母，输入字母前再点一次锁定，锁定后再点解除。
- **常用拼写**　全键、九键都能用 `shenmo` 找到“什么”，用 `en` 找到“嗯”。适配受“设置 → 自动纠错”控制。应用内置[首批规则](prediction/spellings.tsv)，以后可以通过“预测引擎 → 官方新词”热更新。
- **预测引擎**　官方新词和通用重排模型分别授权，支持选择检查间隔、网络、测试频道和应用时机。通用模型联网更新默认关闭，内置模型仍可离线使用。
- **个人学习**　在“审阅训练数据”中确认哪些中文记录可以参与定期训练。即时调频和输入习惯统计另有开关，默认开启。训练在本机进行。
- **我的词库**　可单次导入，也可跟踪自己选定的文件或专用文件夹。试用 [140 词示例](prediction/examples/Prelude.tsv)，或按[词库格式说明](docs/word-pack-format.md)制作词库。

[Android 构建与版本说明](android/README.md) · [预测、训练与隐私](docs/prediction-updates.md) · [词库格式](docs/word-pack-format.md) · [组件与数据来源](THIRD_PARTY_NOTICES.md)

Android 键盘使用 Java 引擎和 ONNX Runtime。Rust 提供跨平台原型、命令行演示和 C 接口，两端共享通用预测表。下文介绍 Rust 原型和早期实验。另见[架构草案](docs/architecture.md)、[0.1.21 历史评测](docs/prediction-evaluation.md)和[复现说明](docs/prediction-reproduce.md)。

## 快速开始

```bash
# 1. 准备数据：词典见 training/build_lexicon.py；二元组与 LM 语料只用 CC0 句子
pip install pypinyin torch onnx jieba opencc-python-reimplemented
python3 training/build_prediction.py model --cache /tmp/cc0 --fetch   # 下载并校验 12 份 CC0 文本
python3 training/build_open_corpus.py --cache /tmp/cc0 --lexicon data/lexicon.tsv --out data
# 早期原型用过 SophonPlus 评论语料，因无许可已于 2026-12-13 移除（见 THIRD_PARTY_NOTICES.md）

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

本节保留初版训练和即时学习实验。其测试样本存在文本重复，条件与 Android 端的学习机制不同，不能与 0.1.21 的对照直接比较。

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
