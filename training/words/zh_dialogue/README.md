# 闻弦 · 中文对话常用词与语言风格

2026-12-19 本地研究资料。按用法组织中文短答、开头、语气词、口语省略、倒装、网聊、地域表达及混合书写。与默认口语模型、兴趣词库和语言包分开维护。这里没有上传、签名或写入应用的步骤。

## 入口

- [主表源](inventory.tsv)每行一个用法，末列以空格列出写法。相同写法允许有多个意图、对象或位置。构建时按完整字符串归并，保留大小写、标点、简繁和叠字。
- [词族](families.tsv)、[原样及歧义](aliases.tsv)、[读音复核](readings.tsv)记录变体、歧义和多音字和备选读音。[末字语气用例](particles.tsv)用于比较长短只差一个字的短答。[语体对照](styles.tsv)、[同情境改写](register.tsv)区分对象、语气、关系和消息边界。
- [本人前文续写](continuations.tsv)、[情境接话](dialogues.tsv)和[同码不同语境](homophones.tsv)是自编离线题。前两类分别按场景分区，后者是固定对照组。[句内下一词](next.tsv)仅供检查已有训练搭配，单独统计。情境条件缺失时，不推断对方消息。不要用「不宜优先」列作为正例。
- [公开用例](evidence.tsv)为固定字面索引，按每种写法每个平台最多一条筛选，保留网址与证据位置。检索结果会变，不自动抓网页。重新收集时先核对原文、语义和位置，不将用户名、帖子正文、私信或其他个人信息存入源文件。
- [统计口径](method.md)说明同源训练视图、位置与相邻计数、分档、来源和许可。导出时该文档随表格一起置于 `04-统计与出处`，相对链接按导出目录解析。LCCC 原始文本商业授权不明确，限本地研究和评测。参见[项目来源说明](../../../THIRD_PARTY_NOTICES.md)。

## 生成资料包

从仓库根目录执行。使用 Python 3.10 及以上，固定 pypinyin 0.55.0。`uv` 只用来创建示例中的临时环境，也可以使用已有环境。默认导出读取此目录预计算的分档表、项目 `prediction/exclusions.txt`、`prediction/spoken.bin`、`data/lexicon.tsv` 和已有许可文本，不需要下载语料或编译应用。请选不存在的输出路径。

```bash
src=training/words/zh_dialogue
work=$(mktemp -d)
uv venv "$work/env"
py="$work/env/bin/python"
uv pip install --python "$py" pypinyin==0.55.0
"$py" -B -m unittest discover -s "$src" -p 'test_*.py'
"$py" -B "$src/build.py" "$work/zh-dialogue" --archive
(cd "$work/zh-dialogue" && sha256sum -c SHA256SUMS)
```

导出目录含使用说明、去重词表、逐条标签、语体例、按场景隔离的正例 JSONL、诊断对照 TSV、统计与出处、`summary.json` 和逐文件校验清单。`--archive` 生成同名 ZIP。各 TSV 为 UTF-8、无引号转义，推荐用 `csv.DictReader(f, delimiter="\t", quoting=csv.QUOTE_NONE)`。JSONL 的 `uses` 保留完整标签，`input` 是键序列表，`train_bins` 为空表示统计不适用。

```python
import json
from pathlib import Path

def candidate_forms(bundle: Path):
    path = bundle / "01-对话词表" / "对话词条.jsonl"
    with path.open(encoding="utf-8") as records:
        for line in records:
            item = json.loads(line)
            observed = (item["train_bins"] or {}).get("整条消息", 0)
            if observed < 64 or not item["input"]:
                continue
            for use in item["uses"]:
                if use["位置"] == "可独立" and use["适用"] in {"日常", "轻松"}:
                    yield item["form"], item["input"][0], use
                    break
```

## 复现本地回放

需要项目已准备好的中文 `train.lines`、[口语训练目录](../../spoken/README.md)、`prediction` 下的模型、JDK、rustc、项目 JVM 测试用的 ONNX Runtime JAR 及其本地运行支持。下列命令沿用上面的变量。`--jobs` 可为 1 至 3，默认 1。只在仓库外新目录内编译、临时修改副本、拟合和回放。先逐字节验证重建的原表。各试验从同一原表分别添加一批词，不能把各批次拼接。

```bash
uv pip install --python "$py" jieba==0.42.1
"$py" -B "$src/replay.py" "$work/replay" --jobs 3
"$py" -B "$src/build.py" "$work/zh-dialogue-full" --replay "$work/replay" --archive
(cd "$work/zh-dialogue-full" && sha256sum -c SHA256SUMS)
```

- [试验词](pilot.tsv)含 32 条小样及 206 个扩展词。[精简清单](conservative.txt)为小样的 16 条子集。[两字组](brief.tsv)独立取自本轮有整句统计支持但全拼未进前五的日常短答。各名单按此快照选定，不能当作独立留出集。
- [回放探针](DialogueProbe.java)复用项目 `PredictionEval.load`，采集延迟重排后整段命中的候选名次及前五。另用原版 `PredictionEval` 按相同输入复核前五名次。`build.py --replay` 会校验指纹、输入对齐、读音、模型让位项和复核结果。相关表在 `05-模型回放`。各输入文件无表头，五列为分组、模式、前文、字母键串、目标。
- 本批试验词、导读和报告针对 2026-12-19 快照。新的项目版本若已收录这些词，应重新选词和检查报告中的具体例子，再冻结下一版。每次构建都保留项目输入、试验模型和整理源的 SHA-256。

## 重新统计训练分区

这一步与常规构建分开。需要 C++17 编译器、`data/daily/raw/train.gz` 和 `data/daily/out/zh/train.lines` 的项目固定版本。统计脚本校验输入哈希，只计算库存内的写法与非文本特征。验证和测试分区不作为脚本输入。

```bash
"$py" -B "$src/aggregate.py" "$work/word-counts"
"$py" -B "$src/style_counts.py" "$work/style-counts"
"$py" -B "$src/next_word.py" "$work/next.tsv" --counts "$work/word-counts/counts.tsv"
cmp "$src/next.tsv" "$work/next.tsv"
for name in sample.json counts.tsv adjacent.tsv marks.tsv; do
    cmp "$src/$name" "$work/word-counts/$name"
done
for name in rhythm.tsv transition.tsv conditioned.tsv; do
    cmp "$src/$name" "$work/style-counts/$name"
done
```

新增或删除汉字写法后需要重算全部统计并复查差异。平台字面记录、同音词、标签与读音单独维护。训练原句、检索摘录、模型二进制、临时编译产物及个人数据均不应并入词表。
