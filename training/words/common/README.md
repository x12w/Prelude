# 中文补充词表

普通构建直接使用仓库里的三份产物。修改数据源或生成方法时才需要重建。本目录的脚本不读取个人历史、横评题目或其他引擎的候选。

| 文件 | 作用 | 当前规模 |
| --- | --- | ---: |
| [common.tsv](../../../prediction/common.tsv) | 给已有读音设置词频下限，并让新增词参与整句、简拼、混拼和九键搜索 | 64,774 条 |
| [homophones.txt](../../../prediction/homophones.txt) | 在桌面和 iOS 保护有词典依据的同音首选 | 4,563 个词 |
| [exact-zh.bin](../../../prediction/exact-zh.bin) | 供全拼、简拼、混拼和九键核对词语、组成部分与前缀 | 1,281,124 条读音记录，5,810 个汉字的搭配参数 |

`common.tsv` 里 10,749 条调高了已有读音的下限，54,025 条补充了基础词典没有的词。其中 10,215 条是本轮新增。保留 `lexicon.tsv` 的原始字节和顺序，先核对 PFQ1 的行数与校验值再换算词频。

## 词源与权重

- [build.py](build.py) 从 LCCC-base 训练分区按已有空格分词统计两到六字词，按同一数量级的旧词频中位数换算分值。书面语用 jieba 的词性和频次筛选。新增来源的门槛是词频至少 40，或三字及以上且至少 12，或书面与训练对话各至少 5。词典中的占位频次 3 只作拼写参考。仅有书面依据时降低权重并封顶，按同音竞争限制新增词的分值。
- [added.txt](added.txt) 收录人工补充和排除的用语。排除行以 `-` 开头。[readings.tsv](readings.tsv) 逐词核对新增读音，例如“语音转文字”的“转”和“加班调休”的“调”。其余优先采用长尾表中唯一的读音，必要时使用 pypinyin 0.55.0。
- [exact.py](exact.py) 以当前基础词典、PFQ1、长尾读音和常用表为基础，复用 [training/build_lexicon.py](../../build_lexicon.py) 固定的万象、清华 THUOCL 与 jieba 数据。保留完整词形和有依据的行政区短名，区分普通词、专业名词、口语残片。万象频次、文档频次和分词计数分别压缩，多个来源支持的词获得额外权重。两种键盘共享一份 [PXT2 二进制索引](../../../docs/builtin-data-formats.md#12-全拼和九键整词索引-exact-zhbin)，运行时再核对每个音节和分隔位置。
- [subjects.py](subjects.py) 从万象的化学、药品、医学、物种表和 Wikidata 中文标签中筛选专业名词。[naer.tsv](naer.tsv) 固定 42 份國家教育研究院词表的名称、版本和摘要。[collocations.tsv](collocations.tsv) 再记录 74 份用于核对术语和搭配的词表。
- [titles.py](titles.py) 按 [titles.tsv](titles.tsv) 校验國家圖書館 102 至 113 学年度的公开书目。只缓存题名列，结合独立词源统计不同题名中重复出现的术语。结果需通过读音和用字检查。对于只从题名得到的组合词，还会核对两个组成词的完整读音。只有平行术语表中至少两行支持同一个替代写法，且该组成词在基础词表中已知、词频约为原写法的 16 倍或以上时，才补入同音写法。同时保留原写法。当前补入 60 条，两种写法共用现有索引。题名和书目不进入运行时资源。
- [cohesion.py](cohesion.py) 从有独立词源的两段式短语训练 12 维汉字搭配向量及左右偏置。负例来自同码词和其他短语。搭配分数只用于区分已有读音。[initial_counts.rs](initial_counts.rs) 单独从四份训练文本统计日常用法和简拼热度，使专业词不轻易盖过口语。
- 常用表与整词索引有交集，不能把行数相加作为词汇量。主动推荐的用字过滤保持原规则。仅在完整拼写匹配且有普通名词、地名、食品、动物或医学来源时，允许“巴西”“宫保鸡丁”“尿酸”等词通过整词索引。各来源的版本和许可见[第三方声明](../../../THIRD_PARTY_NOTICES.md)。

## 重建

在仓库根目录准备 `data/lexicon.tsv`、LCCC-base 训练文件 `data/daily/raw/train.gz` 以及[中文训练流](../../../docs/daily-prediction/streams.sha256)中 `data/daily/out/zh/` 下的四份 `*train.lines`。重建需要 Python 3.11 以上、Rust、pypinyin 0.55.0、opencc-python-reimplemented 0.1.7、DuckDB 1.4.4、NumPy 和 PyTorch。复核时用 Python 3.12 生成 PXT1，再用 Python 3.14、NumPy 2.5.2 和 PyTorch 2.13.0 在单个 CPU 线程上生成 PXT2。下文的 `TORCH_PYTHON` 可指向另一个已安装 PyTorch 的解释器。已有完整缓存时可略过下载命令，并去掉 `--fetch`。命令把生成文件写进临时目录，逐一与仓库内发布版本比较。后两步使用仓库内通过比较的 `common.tsv`。

```bash
set -eu
work=$(mktemp -d)
export CACHE="$work/sources"
mkdir -p "$CACHE"
python3 -B - <<'PY'
import os
from pathlib import Path
from types import SimpleNamespace
from training.build_lexicon import fetch
fetch(SimpleNamespace(cache=Path(os.environ['CACHE']), fetch=True), 'jieba-dict.txt')
PY
src=training/words/common
python3 -B "$src/build.py" --count data/daily/raw/train.gz "$work/counts.tsv"
python3 -B "$src/build.py" "$work/counts.tsv" "$CACHE/jieba-dict.txt" "$work/common.tsv"
cmp "$work/common.tsv" prediction/common.tsv
python3 -B "$src/homophones.py" "$CACHE/jieba-dict.txt" "$work/homophones.txt"
cmp "$work/homophones.txt" prediction/homophones.txt
python3 -B "$src/exact.py" --cache "$CACHE" --fetch --out "$work/base.bin"
"${TORCH_PYTHON:-python3}" -B "$src/cohesion.py" --cache "$CACHE" --fetch \
  --source "$work/base.bin" --out "$work/exact-zh.bin"
cmp "$work/exact-zh.bin" prediction/exact-zh.bin
python3 -B -m unittest training.words.common.test_exact
```

本轮训练文件的 SHA-256 为 `2162e0ed923fba62329cabf7e1493fbe59248afc94a62508e4abdea61e624627`，聚合计数为 `b968accc7b43602f62b3a57350ae0794cc62e30196256e06cf36217ddecbab3e`。更新产物时同步 [Android 资源摘要](../../../android/models/prediction.sha256) 中的 `common.tsv` 和 `exact-zh.bin`，并重建三个平台的测试快照。Android 的 `-DnoExact=true` 可单独排除整词表，`-DnoCommon=true` 和原生准备脚本的 `--no-common` 会同时排除两份补充表。
