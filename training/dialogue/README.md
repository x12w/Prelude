# 中文对话候选的训练和回放

[试打与结果](../../docs/dialogue-prediction.md) · [逐项计数](../../docs/dialogue-prediction.tsv) · [来源及使用范围](../../THIRD_PARTY_NOTICES.md#日常用语与长句预测)

本目录处理简体中文拼音、简拼、混拼、九键和上屏后的接续。推理在本地完成。没有收集联系人、剪贴板、设备记录、个人词库或用户聊天内容。语料缓存、行级评测、临时编码和训练检查点留在本机。公开数据的限制仍然适用，尤其是 [LCCC 的原始对话说明](https://github.com/thu-coai/CDial-GPT#disclaimer)。这里的模型和预览包用于本地研究、试打与评估。

## 语料与选词

四路中文训练文本沿用 [daily 的处理流程](../daily/README.md#准备独立实验)、[原始来源和摘要](../daily/sources.tsv)与[清洗后的摘要](../../docs/daily-prediction/streams.sha256)。[train.sources](../desktop/train.py)逐一校验训练文件和字表。以清洗后的行数计，共 14,040,229 条。一行可含多个分句，同一句话也可能重复出现。

| 训练来源 | `data/daily/out/zh` 下的文件 | 行数 | 主要用途 |
| --- | --- | ---: | --- |
| [LCCC-base](https://github.com/thu-coai/CDial-GPT) | `train.lines` | 13,947,852 | 口语、短答、语气词 |
| 项目原有 CC0 中文句子 | `general.train.lines` | 66,359 | 较中性的句子和常见表达 |
| [MASSIVE](https://github.com/alexa/massive) 中文 | `daily.train.lines` | 10,021 | 问询、安排和日常请求 |
| [CrossWOZ](https://github.com/thu-coai/CrossWOZ) 用户侧 | `travel.train.lines` | 15,997 | 交通、出行、餐饮和服务 |

另取 amzxyz 及万象词库贡献者的[万象词库固定版本](https://github.com/amzxyz/rime-wanxiang-data/tree/aea2b289f60833f1a34c75a4cf16ecb42062802e/dicts)的 `abbrev.dict.yaml` 和 `t9_abbrev.dict.yaml`，分别含 34,124 和 31,532 项。按 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) 使用。校验值及地址在 [fit.py](fit.py) 的 `FILES`。提取字面、去重、过滤后有 35,570 种备选写法，独立统计并复核读音。上游的快捷码、优先级和原始文件不进模型。

[手编表](phrases.txt)另列 514 条日常用语、128 条网络表达和 40 条近期说法及其搭配。例句由本项目编写。以下资料用于核对词义、常见写法与日期，文章内容没有进入训练流。

- 2026 年“手搓”“词元”“一人公司”“不烧心”“夯爆了”等见[人民日报转引《咬文嚼字》](https://news.bjd.com.cn/2026/12/01/12050325.shtml)。
- “老己”“大结果”“幸福者退让”“纯过日子”“不吃压力”“真没招了”等参考[《语言文字周报》网络流行语报道](https://k.sina.com.cn/article_5953466437_162dab0450670bjndf.html)和[澎湃新闻](https://m.thepaper.cn/expressNews?contId=34389483)。
- “反内卷”参考[商务印书馆公布的候选词](https://www.cp.com.cn/Content/2026/12-09/0918487155.html)。其余还参考[年度网络话题回顾](https://www.digitaling.com/articles/1530976.html)、[华中师范大学的 2025 年用语资料](https://nlp.ccnu.edu.cn/news/149)和[项目内的用例索引](../words/zh_dialogue/evidence.tsv)。

“近期”按本轮 2026 年 12 月核对时间划分，包含已经出现一段时间的用法。手编先验不计作训练频次。`我还以为是`、`说的也是` 在原表中仅供分析，本轮继续排除。余下 680 项进入短语模型，其中一部分与其他词表重合。682 项都进入覆盖检查，独立对话回放单列。

## 模型

1. [短语表](fit.py)从[既有语法](../spoken/grammar.py)、[审核表](../words/zh_dialogue/inventory.tsv)、[首选读音](../words/zh_dialogue/readings.tsv)、简码词形、手编词和限定组合提出 2,484,371 种写法。[计数器](../spoken/count.rs)只统计给定写法。跨词组合需独立分句至少 8 次、分句开头至少 12 次、总计至少 18 条。一般模板需至少 10 条，并在独立分句至少 4 次或开头至少 48 次。简码表独有词需至少 3 字，独立分句至少 6 次，总计至少 40 条。另从既有候选词表筛出 395 个两字答语，要求独立分句至少 60 次，总计至少 180 条。
2. 综合独立分句、句首、出现次数及编选先验，另计全键和九键各自的同码竞争、1 至 4 字后缀强度。`PDL1` 保存 2,224 个字音和 38,381 条可查读音的短语。按来源分为模板 21,560、组合 5,543、短答 395、简码 3,769、编选 5,680、日常 890、网络 504、近期 40。前三项在运行时共用一类。装载时校验 CRC、原字典行号、读音、边界、排序和排除项。
3. [读音适配](refine.py)冻结原 `PIS1` 字母模型，训练 642 个新增键序嵌入及秩 32 的低秩参数，随机混用完整音节和声母。每条序列使用同一键盘。30,000 步，每步 3,072 个位置，随机种子 20261220。移除扩展后的基础模型 SHA-256 为 `f3aa9341944346e04fe88336051ca40ca19000635acc0793f832db9a9c27751a`。原生 `PIN1` 字母模型内容不变。
4. [按键切分](segments.py)用六层卷积同时估计每个按键的音节位置和整条输入的拼写方式，再按词典允许的音节做动态规划。常规全拼、简拼、末字简写和中间简写共用模型。56,000 步，每批 512 条，随机种子 201226。两种读音训练均使用[同一批训练分区和确定性采样](../desktop/spelling.py)。
5. [词语接续](continuations.py)只使用既有词表和短语表派生的 12,286 个输出，词长 1 至 4 字。[分句编码](continuations.rs)保留至多 16 字的连续上文，在分句和消息之间重置。96 维嵌入、192 维 GRU，64,000 步，每批 384 条，随机种子 122013。LCCC、CC0、MASSIVE 和 CrossWOZ 的采样比例为 85%、6%、4%、5%。`PDC1` 内存放定长参数和经校验的词表。

## 短语和读音的排序

- 候选必须与键入读音对齐，按语料支持、读音完整性、同码歧义和前文分配名次。保留人工确认词、手动分隔与完整读音。补全额外音节只能由点选确认。
- Android 短简拼的第二轮排序把同为三个首字母的读音路径放在一起比较。首两条模型路径分差达到 1.5 才会提升首选。无上文时，已在对话表中的首选、已加权的聊天用语和词频值达到 512 的词继续保留。句中要求紧邻至少两个汉字。上下文匹配和个人词的保护另行检查。阈值以验证分区和同码词对照检查选定，分值随模型版本而变。
- 不直接把高频整句的首选顺序套到句中。句内提升整段短语还需要有已上屏的长前缀，或与原首选共享开头且有足够语料支持。Android 的 `DialogueModelTest` 检查两种情况下的选词、上下文变化和未确认的个人学习。

## 重新训练

从仓库根目录执行。依赖项目内的 `data/lexicon.tsv`、`data/lm/vocab.txt`、原有预测模型、[daily 数据目录](../daily/README.md)和 Rust 工具链。训练实测使用 Linux、Python 3.14.10、PyTorch 2.13.0+cu130、NumPy 2.5.5、ONNX 1.23.2、pypinyin 0.55.0、jieba 0.42.1、RTX 4060。各训练脚本也可传 `--device cpu`，短语统计除外。硬件、运行库和浮点精度会影响训练结果。

```bash
set -euo pipefail
umask 077
work=$(mktemp -d)
D=training/dialogue
python3 -B "$D/fit.py" "$work/dialogue-zh.bin" --fetch --counts "$work/counts"
python3 -B "$D/refine.py" "$work/aligned-zh.bin" --base prediction/aligned-zh.bin
python3 -B "$D/segments.py" "$work/dialogue-split.onnx"
python3 -B "$D/continuations.py" "$work/dialogue-next.bin" --phrases "$work/dialogue-zh.bin"
python3 -B training/spoken/adapt.py --base "$work/aligned-zh.bin" --strip "$work/initials-base.bin"
sha256sum "$work"/*.bin "$work"/*.onnx
python3 -B "$D/test_dialogue_prediction.py"
```

`--fetch` 只补齐缺失的两个万象简码文件。已备好缓存时可省略，也可用 `--raw` 指定目录。`--streams` 指向包含 `zh` 的清洗输出目录。`--counts` 是本地计数缓存，词形、计数器或语料版本变动会使缓存失效。若要换词，更新 `phrases.txt` 后应同时重建短语和接续模型，校对多音字、同码词、首选与候选栏，再更新[应用资源摘要](../../android/models/prediction.sha256)。[原生资源构建](../../platforms/prepare.py)从同一套参数生成 `initials.bin` 与 `dialogue-keys.bin`。

## 配对回放

用相同的数据、编译参数与评测程序分别装载改动前后的引擎。比较基线为本次改动前的工作树，已有常用字词调频、九键整句和历史口语模型。基线 `Engine.java` 的 SHA-256 为 `51081e67038e9b38b79f45264fd5b465b2aba31aa7fa41e388ee732241c8e5ed`，`engine/src/native/decode.rs` 为 `b3f231a60e8402eb282da7112db5716fbe723bf9002a210e2952b474e2a1a0c6`，`prediction/aligned-zh.bin` 为 `fbc4deac820e94dc1b3aa7ceb2409c5529d67cbfa2855f560bf9f140e22f5fc8`。

本轮使用 JDK 21、ONNX Runtime Java 1.20.0、Cargo，以及项目已有的词典、语言模型、`desktop.bin`、`spelling.bin`、LCCC 和[评测用语料](../../docs/nine-key-initials.md)。本地基线目录用 `PREVIOUS_TREE` 指定。所有命令均在新版项目根目录执行。脚本会创建新目录，避免覆盖旧结果。

```bash
set -euo pipefail
umask 077
root=$PWD
work=$(mktemp -d)
: "${PREVIOUS_TREE:?请指定上一个版本的项目根目录}"
python3 -B training/spoken/nine_cases.py "$work/cases"
curl -fL https://raw.githubusercontent.com/scutcyr/CPED/1e4b81c28a123f22387e06664f37e5dc9322380f/data/CPED/test_split.csv \
    -o "$work/CPED-test.csv"
python3 -B training/dialogue/benchmarks.py "$work/cases" --cped "$work/CPED-test.csv"
(cd "$work/cases" && sha256sum -c "$root/docs/dialogue-cases.sha256")
export ORT="$root/android/jvmtest/onnxruntime-1.20.0.jar"
bash training/dialogue/replay.sh "$PREVIOUS_TREE" "$work/cases" "$work/report" all
diff -u docs/dialogue-prediction.tsv "$work/report/results.tsv"
```

[CPED](https://github.com/scutcyr/CPED/tree/1e4b81c28a123f22387e06664f37e5dc9322380f)仅取 `test_split.csv`，校验 `a4bcde678438ba1f95224d8e772e40f1f1df7c72f348796b3fafd421c2443a53`。不使用这组外部评测时，省略下载和 `--cped`，并在核对摘要时排除 `external.tsv`。单独检查一组可运行 `bash training/dialogue/replay.sh "$PREVIOUS_TREE" "$work/cases" "$work/short" android valid-brief valid-common`。`desktop` 和 `mobile` 分别使用 24 和 6 的搜索宽度，`android` 通过 JVM 调用应用的两阶段排序。JVM 启动、设备和线程配置会影响时延，浮点环境也可能使少量近分候选换位。

### 生成试打清单

只需要试打手编表时，可单独跑一次较短的三端覆盖回放。以下命令沿用上面的环境、目录和依赖。

```bash
DIALOGUE_TRIALS=1 bash training/dialogue/replay.sh "$PREVIOUS_TREE" "$work/cases" "$work/trials" all coverage
```

[制表程序](trials.py)会用 `phrases.txt` 和首选读音重新生成预期输入，逐行核对 `coverage.tsv`。仅当三套结果与输入一致时，才输出 `$work/trials/Prelude-Try.tsv`。清单只含手编词句、按键和新版名次。数字以四位为一组，键入时省去空格。「未列出」表示整个返回列表中没有完全匹配的目标，「—」表示此项未测。它不会保存用户输入、外部发言、上下文、模型错答或个人学习结果。

### 样本和指标

- [短句和长句](../spoken/nine_cases.py)使用原测试分区。`test-chat` 按消息取 3 至 6 字的首个分句，保留重复。`test-brief` 取两字首分句。`test-unseen` 按文本去重，先扣除在验证集中出现的目标，再筛去在四路训练文本任一分句中出现过的子串。已有词典、语法模板与编选表仍可能包含这些说法。`external` 去掉句末标点后取 3 至 6 字的完整发言，按文本去重。
- [拼写变体](benchmarks.py)中，`full` 是全拼，`initial` 每字取一个首字母，`mixed` 仅把最后一个音节缩写成声母首字母。`alternating` 从第一个字开始交替简写和全拼。`varied` 按文本摘要固定省略位置，至少有一个内部简写，且至少保留一个可省略的完整音节。`t9` 和 `t9_` 系列在回放器内转为数字。每组重复拼写同一批目标，不能把样本数相加当作独立对话数。
- `prefix1/2` 省去最后一或两个汉字对应的整个音节，保留至少三个全拼音节。`short1/2` 只给前部声母，保留至少四个。`next` 上屏前部后预测末两字。`last_word` 留出分词后的末词。`mid_word` 和 `inside` 分别考察句中下一词与已输入一个字后的词内续写。后面三项按来源、上下文和目标去重，再按固定摘要顺序限量。
- `test-compose` 检查打到一半再用简拼的情况。取 4 至 32 字的首个分句，从分词边界切下末尾 2 至 6 字，左侧至少保留 2 字作为已上屏内容。按上文和目标去重，各来源取固定摘要排序前 2,000 条。调参用的 `valid-compose` 来自 LCCC、MASSIVE、CrossWOZ 共 6,000 条，测试分区加上通用中文共 8,000 条。每种来源等权。这里可以包含同一分句的不同切分。
- `test-common` 依照[字词对照表生成规则](../usage_eval.py)从 LCCC 和通用中文测试分区各取高频单字、词条，每个词条在各自来源内等权。`test-controls`、`test-blends`、`test-cold`、`test-long` 和 `test-whole` 保留原来的整句与分隔符对照。`checks`、`topics`、`coverage` 和 `contexts` 属于产品检查，含既有词表、手编目标及其上下文。
- [统计程序](report.py)逐行校验输入任务、来源、条数和排名格式。仅当候选与目标逐字相同且消费了全部按键才命中。空结果、只消费部分按键、正确答案排在第六及以后，均算前五未命中。点选补全也算可见候选，单独检查其不能抢占自动提交位。
- `source=all` 汇总同一任务的所有来源。`beforeK` 和 `afterK` 为前 K 名命中数，`gainedK` 和 `lostK` 为同一道题由未中变命中及反向变化的数目。`shown` 表示有候选，`found` 表示在返回的整个列表中命中，`edits` 是首选到目标的字符编辑距离之和。`changed_lists` 比较最终列表摘要，与命中好坏无直接关系。保留[汇总计数](../../docs/dialogue-prediction.tsv)与[样本摘要](../../docs/dialogue-cases.sha256)，不在仓库中保存原始发言或逐条结果。
