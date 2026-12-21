# 中文场景词与上屏续写

[试打与对照](../../docs/fields-prediction.md) · [配对计数](../../docs/fields-prediction.tsv) · [语料来源](../dialogue/README.md#语料与选词) · [使用限制](../../THIRD_PARTY_NOTICES.md#日常用语与长句预测)

## 数据边界

本次在原有中文拼音引擎旁增加词形和续写的统计模型 PFL1。使用 2026 年 12 月 21 日的本地场景资料，原始文件和行级测试结果不随项目分发。当前训练入口只接受 [fit.py](fit.py) 中五份 SHA-256 匹配的文件。

| 输入 | 用途 |
| --- | --- |
| `01-行业场景/用法明细.tsv` 和 `02-日常与网聊/用法明细.tsv` | 读音完整、可用的行业与日常写法。含「本人前文」的行必须匹配训练分区和切分 |
| `06-预测研究/场景续写/train.jsonl` | 1,090 条自编训练例，检查前文和后文能否重组成原句，也为前文本身建立可输入的读音 |
| `06-预测研究/训练相邻对照.tsv` | 1,569 组已筛过的搭配，合并重复写法的不同切法，重新计数 |
| `07-试用词包/暂缓与原因.tsv` | 排除暂缓词形 |

不加载试用合包，总词表、引用表、广告和外部术语表不参与选词。开发集和测试集各 137 条自编句，只送入 [benchmark.py](benchmark.py) 和测试。试用合包包含其中的完整句，因此对照时不能挂载。完整句无交集仍可能有相同的子词和相近的意思。

既有 `dialogue-zh.bin` 提供已核对的长词形。`data/lexicon.tsv` 提供字音索引。沿用[四路训练分区](../../docs/daily-prediction/streams.sha256)共 14,040,229 行。无用户历史、联系人或剪贴板。`dialogue.fit.measure` 复用 [count.rs](../spoken/count.rs)，统计出现、分句开头、整分句、前缀和同码竞争。词频使用对数压缩，字母和数字分别按同码竞争量计算置信度，数字置信度不会高于字母置信度。

[endings.rs](endings.rs) 在同一分句内按分词边界统计跨多个词的结尾。前后两段都限定在已有词表和经过筛选的词形内。每行同一搭配最多一票，至少出现在 8 行。小语料的计数在估计平滑概率时乘 12，阈值检查仍用未经放大的行数。高频搭配经组合过滤和字音核对，只参与上屏后的接续。长词差一字时仅开放核准行业和日常词的切口。所有临时计数都留在本机。

## 重新生成

需要 Python 3.10 或更高版本、pypinyin 0.55.0、jieba 0.42.1、Rust、已有中文词典和四路训练流。在项目根目录执行。`SNAPSHOT` 可以指向另行取得的同一批资料。没有原始资料时也可直接运行 `python3 -m unittest discover -s training/fields -v` 来复核模型结构和公开计数。

```bash
set -euo pipefail
umask 077
SNAPSHOT="$PWD/output/zh-fields-2026-12-21"
scratch=$(mktemp -d)
(cd "$SNAPSHOT" && sha256sum --quiet -c SHA256SUMS)
python3 training/fields/fit.py "$SNAPSHOT" "$scratch/fields-zh.bin"
cmp "$scratch/fields-zh.bin" prediction/fields-zh.bin
PRELUDE_FIELD_SNAPSHOT="$SNAPSHOT" python3 -m unittest discover -s training/fields -v
```

使用 `--counts "$scratch/counts"` 可在多次训练时缓存两个聚合计数文件。当前文件长 555,745 字节，SHA-256 为 `2a3736d7b18334346cf2798f6a2ddf99bc1974fd52cd09945b709ba08de2b4b4`。无缓存复训已逐字节对齐。资源变更后同步复核 [Android 资源摘要](../../android/models/prediction.sha256) 和原生资源构建。

## PFL1 文件

多字节整数使用大端序。文件头为 `>4sIIII`，依次为标识 `PFL1`、对应基础词典的条目数、字音表项数、记录数、头部以外全部字节的 CRC32。本次基础词典有 255,188 条，字音表有 2,335 项。

- 每个字音使用 `>IHB`，依次为词典索引、汉字码位和拼音字节数，随后为 1 至 6 字节小写 ASCII。加载端核对基础词典中的字和音。
- 每条短语先写 12 字节。首字节高四位表示类型，低四位为字数 3 至 12。再写词频、字母简拼置信度、数字简拼置信度和八个续写权重。第一个权重表示剩一字，依次类推，零表示不提供这个切分。
- 随后按字数写入 16 位字音表索引。短语按汉字严格升序且唯一。24,930 条记录中，既有长词回退 8,965 条，行业 4,597 条，日常 1,196 条，训练搭配 1,497 条，自编场景 1,090 条，额外学习到的结尾 7,585 条。共 26,732 个非零续写权重，其中 3,781 个用于最后一字。
- 类型 0 和 5 不进入独立按键索引。类型 5 仅在无按键时生效。已有上文只返回尚未输入的部分。全拼、简拼、混拼都要逐音节核对。保护用户选择、短码、同码单字和词典中的完整读音。手动分词、隐私模式和预测开关沿用已有约束。
- 该文件随应用资源构建，加载失败可以继续用原引擎。`platforms/prepare.py --no-chat-priors` 从暂存目录移除这套资源。这里没有变更线上更新协议、旧 PDL1 格式或 ONNX 参数。

## 配对回放

准备基线 `50f9c4348a9634d04c15ab0cb96ebe75c068a182` 的独立源码目录，设 `PREVIOUS_TREE` 为其绝对路径。另需 JDK、ONNX Runtime Java 1.20.0 的 JAR 路径 `ORT_JAR`、桌面 `data/desktop.bin` 和 `data/spelling.bin`。中文测试数据来自 [daily](../daily/README.md)。继续使用上文的 `scratch` 和 `SNAPSHOT`。只在私有目录生成含语料的测试输入。

```bash
cases="$scratch/cases"
python3 training/fields/benchmark.py "$SNAPSHOT" "$cases" \
  --streams data/daily/out/zh --daily data/daily/test
pins="$PWD/docs/fields-cases.sha256"
(cd "$cases" && sha256sum --quiet -c "$pins")
for version in base final; do
  tree="$PREVIOUS_TREE"
  if [[ "$version" == final ]]; then tree="$PWD"; fi
  root="$scratch/$version"
  mkdir -p "$root/classes"
  javac --release 8 -nowarn -encoding UTF-8 -cp "$ORT_JAR" -sourcepath "$tree/android/src" \
    -d "$root/classes" android/jvmtest/PredictionEval.java
  cargo build --locked --release --no-default-features --bin native-eval --jobs 2 \
    --manifest-path "$tree/engine/Cargo.toml" --target-dir "$root/rust"
  python3 "$tree/platforms/prepare.py" "$root/desktop" --data data \
    --desktop data/desktop.bin --spelling data/spelling.bin
  python3 "$tree/platforms/prepare.py" "$root/mobile" --data data --nine
  while read -r digest file; do
    suite=${file%.tsv}
    java -XX:ActiveProcessorCount=2 -Xmx1800m -cp "$root/classes:$ORT_JAR" \
      -Ddeferred=true "-Doutcomes=$cases/$version-$suite.ranks" \
      com.shurufa.ime.PredictionEval data "$cases/$file" "$tree/prediction" \
      > "$root/$suite.log"
    awk -F'\t' '$2 !~ /^t9/ && $4 !~ /^[0-9]/' "$cases/$file" |
      "$root/rust/release/native-eval" "$root/desktop" 24 --outcomes \
      > "$cases/d-$version-$suite.ranks"
    "$root/rust/release/native-eval" "$root/mobile" 6 --outcomes \
      < "$cases/$file" > "$cases/m-$version-$suite.ranks"
  done < "$pins"
done
python3 training/fields/compare.py --suite "$cases" > "$scratch/paired.tsv"
cmp "$scratch/paired.tsv" docs/fields-prediction.tsv
```

`compare.py` 校验样本文件、分组顺序、行数和名次范围。输出按平台、回放集、来源和任务分组。`top5_added` 和 `top5_lost` 记录两次运行间新进、掉出前五的行数。名次 0 表示前五没有完整目标。使用 `python3 training/fields/compare.py "$cases/base-natural-test.ranks" "$cases/final-natural-test.ranks" --group task` 可合并同一任务的不同来源。

`diagnostics` 和 `partial` 检验已知词的覆盖、竞争和续写缺口。`train`、`dev` 和 `test` 每句分别测试无按键续写、五种从头输入及五种有上文输入。`natural-valid` 与 `natural-test` 保留原分区的自然句。`typed`、`mistakes` 使用固定日常样本，`sentence` 在已有整句任务中增补无上文版本。桌面实际不提供九键，计数中排除了九键和纯数字按键。
