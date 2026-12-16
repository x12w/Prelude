# 日常语料训练与长上下文回放

[结果与适用范围](../../docs/daily-prediction.md) · [来源、授权和署名](../../THIRD_PARTY_NOTICES.md) · [语料快照](sources.tsv) · [离线模型快照](teachers.tsv)

训练目录与应用目录分开。脚本只向指定工作目录写入语料、权重和离线评测结果。语言包的原始下载缓存另见下文。没有联系人、剪贴板、输入框日志、个人词库、设备 ID 或服务器上报数据参与训练。保留训练工作目录在本地。Beta 只分发经过复核的推理资源和汇总结果。

## 准备

在项目根目录运行。实测环境为 Linux x86-64、JDK 21、C++17、ONNX Runtime 桌面 JAR 1.20.0。构建 Android APK 另用 SDK 35 和 Android AAR 1.22.0。可用三个 Python 环境，也可以在兼容的平台合并。

| 环境变量 | 本次环境和依赖 |
| --- | --- |
| `DATA_PY` | Python 3.12、NumPy、pyarrow 21.0.0、fugashi 1.5.2、unidic-lite 1.0.8、jieba 0.42.1、pypinyin 0.55.0、opencc-python-reimplemented 0.1.7 |
| `TRAIN_PY` | Python 3.14、PyTorch 2.13.0 CPU、NumPy 2.5.2、onnx 1.23.2、onnxruntime 1.32.0、transformers 4.57.6、tokenizers 0.22.2、safetensors 0.8.0，另装上述三个中文处理库 |
| `GPU_PY` | 同训练环境，PyTorch 使用 CUDA 13.0 版。可设置 `DEVICE=cpu`、`GPU_PY="$TRAIN_PY"`，速度和数值结果可能不同 |

需已备好项目的 `data/corpus.txt` 及 Android 基础字词典。七种扩展语言复用 [V1 和韩语 V2 的快照](../languages/sources.sha256)，缓存分别在 `data/languages/v1/raw` 和 `data/languages/v2/raw`。脚本校验 SHA-256。Tatoeba 的日期滚动导出可能已更新，遇到摘要不符需要提供对应版本的原始文件。改用新快照时应另建实验和测试集。BGE 只读取固定词表，使用 safetensors 和本地分词器。除下载公开快照外，训练和测试可以离线运行。

### 先试一句

在项目根目录运行。脚本优先使用环境变量 `ORT`，默认读取 `android/jvmtest/onnxruntime-1.20.0.jar`。每行独立模拟一次光标前的文字。输出包含行号、输入长度、前五候选和三个首键。中文按末尾 10、32、64 个字符分别尝试，标点占一个位置。英文和扩展语言按末尾 3、8、24 个词尝试，各模型还会应用自己的上限。不会保存输入或修改词频。

```bash
printf '%s\n' '我明天早上到了车站以后，再给你打' | bash training/daily/inspect.sh zh
printf '%s\n' '我明天早上到了车站以后，再给你打' | bash training/daily/inspect.sh t9
printf '%s\n' 'could you please remind me to turn off the' | bash training/daily/inspect.sh en
printf '%s\n' 'après le travail on peut se retrouver à la' | bash training/daily/inspect.sh fr
```

扩展语言支持 `ja ko de es fr pt ru`。脚本读取本地 `data/daily/packs`，也可指定环境变量 `PACKS` 或直接将 V3 包路径作为第二个参数。使用目录时会核对本地清单、尺寸和摘要。该清单只用于离线实验。

### 用自己的例句对照原版

[compare.py](compare.py) 在两个独立进程中分别运行原版和新版引擎。输入仅含光标左侧的文字。每行可以再用制表符分隔期望词和首键。多个可接受的整词用 `|` 分隔。下例在中文全键盘上比较两句相同结尾的话。

```bash
printf '%s\t%s\t%s\n' \
  '我买了明早的火车票，行李已经全都收拾好了，明天早上你要是有空的话，能不能提前半个小时开车送我去' '火车站|车站' h \
  '我买了明早的飞机票，行李已经全都收拾好了，明天早上你要是有空的话，能不能提前半个小时开车送我去' '机场' j \
  | python3 training/daily/compare.py zh
```

也可直接执行 `python3 training/daily/compare.py zh`，逐行输入，按 Ctrl+D 开始计算。期望词与按键都留在评分程序里。两个引擎只收到前文。不写输入文件，不使用个人输入历史，不触发学习。控制台会显示候选，建议用改写过的公开例句。缺少期望词或首键时，对应名次标成“—”，不参与该项汇总。“未中”指前五个整词或前三个首键中未命中。计算汇总时，每行只用原版和完整的新版各一次。标为“新版截短”的中间结果可以帮助判断是哪些文字改变了预测。

使用 Python 3.10 或更新版本的标准库，另需 Git 和上述 JDK、桌面 JAR、基础词典。默认从 `data/daily/base/code` 读取原版，也可用 `--base "$base"` 指定下节创建的基准检出。七个扩展语种的旧包默认取自 `server/words/releases/languages-beta-2`，可用 `--previous-packs` 设置。新包目录与 `inspect.sh` 相同。支持上面的全部语言代号，九键用 `t9` 并填写数字首键。英文末尾按已完成的词处理，允许省略尾随空格。模拟刚进入已有文字的编辑框，两版可读长度和日语分词可能不同。这里没有刚按过的键或已经接受的分词记录。

### 准备独立实验

```bash
set -euo pipefail
export DATA_PY=/path/to/data/bin/python
export TRAIN_PY=/path/to/train/bin/python
export GPU_PY=/path/to/cuda/bin/python
export ORT=/path/to/onnxruntime-1.20.0.jar
D=training/daily
work="$PWD/data/daily-rebuild"
base="$work/stock"
mkdir -p "$work"
git clone --quiet "$PWD/shurufa.bundle" "$base"
git -C "$base" checkout --quiet --detach e639cd7be8eff0020c649a80fb4157d334eabbf7
for stage in fetch original prepare audit-data cases; do
    bash "$D/run.sh" "$stage" "$work"
done
bash "$D/run.sh" projection "$work" "$base"
"$TRAIN_PY" "$D/test_daily.py"
```

有相同版本的旧检出时，可直接设 `base` 指向它。原版引擎、词表、候选模型、按键模型和 `sentence.bin` 必须配套。不要拿新生成的文件覆盖旧检出。评测用到的旧语言包位于 `server/words/releases/languages-beta-2`，也可通过 `--previous-packs` 指定。

### 切分检查

- `reports/mirror-overlap.tsv` 对原始对话去空格，按整段比较旧训练镜像和两个留出分区。训练与评测的分词空格不同。只按压缩行或原字节去重会漏检。
- `reports/split-overlap.tsv` 对清洗后的句子再次独立核对，`reports/streams.sha256` 记录每个分区的流摘要。中文保留逗号上下文，不跨说话人或消息。先排除可能被旧阶段前 150 万段聊天见过的目标，再保留评测句，最后写新训练句。旧版完整句子索引见过更多原始对话，不能假设旧版对整套评测都从未见过。
- 中文用 jieba 的固定词典分词，关闭 HMM。输入端每个可见字占一个位置。标签为下一完整词的 ID。另一个训练任务是在多字词内部接续剩余部分。语料的真实分词只用于构造标签和评测目标。日语评测分别模拟连续输入和从编辑框恢复。
- 发言、用户请求、翻译问句和访谈要分开读。相同句子的去重不会去掉所有改写、共同模板或共享话题。不同切片会重叠。合成文本的命中率无法代表真人键盘使用率。

## 训练和导出

```bash
for stage in lexical zh-base teacher zh reuse en keys packs; do
    bash "$D/run.sh" "$stage" "$work"
done
```

`lexical` 生成语义关联、词尾统计、固定词典接续和按键辅助表，也单独构造公开词条诊断集。`zh-base` 先训练中文词预测器。`teacher` 用训练发言计算软标签，按固定序号分为 440 片，可重跑同一命令继续。它只使用分词与原始前文对齐、单独编码左侧时得到相同 token 的位置。`zh` 用软标签与真实下一词共同微调。`reuse` 必须使用最后选定的中文权重，训练同一条消息内的重复词打分并封装词表关联。教师模型、分片与会话内容均不装入应用。

可设置 `WORKERS` 控制中文分词进程数，`DUTY` 控制共享显卡上训练所占的时间比例。单独执行 `bash "$D/run.sh" fit-pack "$work" de` 可训练一种扩展语言。`packs` 会在七种训练完成后打包本地 V3 文件和未签名清单。若分开训练，需要手动打包一次，使用以下命令。

```bash
"$TRAIN_PY" training/languages/package.py "$work/out" "$work/packs" --version 3 --serial 3 --min-app 59
```

- 训练选模使用 `valid`。查看 `out/<code>/*.trace.json`、`*.json`、`*.vectors`。训练损失、训练过的标签数、选中的训练步和量化后回放得分含义不同。不同硬件、并行库和混合精度可能导致最终哈希变化。
- 中文微调按 108,000 步安排预热与余弦衰减，每 6,000 步验证一次。原训练在第 89,250 步后中断，已验证的最佳权重在第 84,000 步，累计 81,581,276 个监督位置。另一次提高长句采样比例的续训也提前中断，已验证的检查点均未超过上述权重。脚本保留 `--steps 108000 --until 84000`，以同一学习率曲线复现选中点。仅设置 `--steps 84000` 会改变前面每一阶段的学习率。恢复权重后重新导出、量化并用该权重重新拟合 `reuse`。最终测试集不参与选模。
- `assets` 包含内置模型。PLQ3 在一次推理中为不同拼音候选共享相同历史，分支只能看自己的祖先。PLS6 保存高频接续、上下文相关词、重复词评分、额外词尾、主词表外的普通词典词以及每个整词之后的拼音首键分布，引用时校验主词表摘要。直接接续以 2 至 4 个前文汉字为条件，至少观察到 6 次，平滑比例不低于 3.5%。表里只保存词典编号、前文编码和量化强度。PLP 包使用受限的定长数组，下载包不能提供 ONNX 图。
- `projection` 从指定旧检出读取原版字符图并校验摘要。保留原网络参数，按字合并候选的公共前缀。注意力掩码保证每个节点只访问自己和祖先。仅投影有后继请求的节点，按请求顺序取分。导出程序比较完整序列、批量输入和有分叉的路径，回放阶段再用 Java 检查长句分段、重复词和超过单批容量的分支。
- `keys` 将公开文本转为全拼、简拼、混拼、九键数字和英文序列。保留上屏与输入中的分界，按真实按键顺序截取窗口。五层因果网络只接收按键编码。另有一项独立测试，验证候选词概率投到下一按键后能否改善触点判断。
- 复现中间对照可另跑 `bash "$D/run.sh" gru "$work"`。其两个导出和主模型共用 16,384 个中文 ID 及同一 PLS2 词对表。64 字 GRU 从 32 字模型续训，训练步数、采样和字内监督也变化。纯窗口效果应看同一权重截断后的对照。

### 离线语言预览与覆盖安装

用 [Android 预览构建脚本](../../android/build-preview.sh)时，设置 `PREVIEW_LANGUAGES` 为上一步打包的语言目录。请按[独立预览构建说明](../../docs/prediction-reproduce.md)准备测试签名和依赖。该模式只用于离线预测版，不能与联网预览配置共用。

同一批包在同一频道上复用相同的签名目录。第一次打包会在语言目录创建 `preview-stable.json` 或 `preview-beta.json`。只读目录可用 `PREVIEW_CATALOG` 指定一个可写的本地文件路径，此后构建沿用同一路径。文件保存公开测试目录、签名和公钥，不保存临时私钥。保留文件可避免同一序号出现不同签名。更换包或频道时，程序校验所有包的版本和摘要，拒绝不匹配的回执。

七个 V3 包的线上目录要求 `minApp=59`。早期隔离预览内置了实验读取器，离线构建兼容其 `minApp=57` 的历史回执。离线测试目录序号 4 沿用了前三份预览相同的包摘要。构建时逐份验证三份历史测试目录的签名、包内容和升级顺序，旧回执仍可验证。正式版的发布密钥、在线目录、检查逻辑均未使用这些预览公钥。

运行 `python3 -B android/preview/test_catalog.py` 可在本机检查目录复用、序号递增、公钥和内容一致性。设备回放见[离线安装与切换](../../docs/language-packs.md#从空配置到多键盘切换)。覆盖安装测试需要保留前一个预览应用已装好的语言，用同一测试应用签名安装新包后，再以 `-e transport bundled -e incremental yes` 执行 `LanguageBenchmark`。

## 从检查点复核模型

对完整实验目录或随预览提供的 `checkpoints` 目录运行下列命令。检查点仅从自己信任的本地来源加载。无需下载对话或教师模型。

```bash
"$TRAIN_PY" training/daily/reexport.py "$work"
```

脚本在临时目录重做中文和英文的整词图、共享按键图和七个语言包的词及按键权重，核对 17 个神经模型与两份含词表的内置封装。共享按键还会用两份原始权重重做插值。可以用 `--only zh en` 或 `--only keys ja ko es fr de pt ru` 分组。词频、词尾和共现表等语料统计仍需相应训练阶段复现。

训练时 `rotary.npy` 记录导出所用的正弦和余弦表。两种 PyTorch 2.13.0 构建在 CPU 上计算同一角度时最大相差约 1.2×10⁻⁷。复核先检查该表的类型、尺寸和误差界限，再逐字节核对模型。没有该文件的早期实验需使用原来的 PyTorch 构建。此校验衡量从既有权重导出时的一致性，重新训练仍可能出现数值差异。

## 回放

```bash
"$TRAIN_PY" "$D/evaluate.py" "$work" "$base" "$ORT" --assets "$work/assets"
# 可选，在 gru 阶段和完整回放之后执行
"$TRAIN_PY" "$D/evaluate.py" "$work" "$base" "$ORT" --assets "$work/assets" \
    --stages architecture architecture_report
```

省去 `--assets` 使用当前源码树内置文件。用 `--stages primary --languages zh` 可单独重跑中文主集。所有主集语言、扩展集、候选池和各截断对照都跑完后再执行 `--stages summarize verify`。输出的 TSV 采用 UTF-8。完整回放需要较长时间，中途可以按阶段重跑，不要把不同模型的旧行混进同一份汇总。

| 阶段 | 检查内容 |
| --- | --- |
| `primary`、`extended` | 同一批输入分别运行基线和新 Java 引擎。记录候选名次、按键预测和独立的长句压力切片 |
| `closing`、`tails` | 检查只缺最后一字的补全，再在同一模型上关掉字内接续打分，核对它对词尾和完整下一词的影响 |
| `quantities`、`risa`、`kdconv`、`english_lengths`、`japanese` | 短数量和时间、外部任务对话、跨轮重复的话题词、较长英语和日语编辑框恢复 |
| `cloze` | 九语种真人填空数据。按原研究的回答比例和前文长度分组。固定新模型再仅保留最后三个汉字或三个词。日语从编辑框恢复连续文字，韩语只有短句 |
| `smoltalk` | 合成日常交流中的中文用户发言。只取同一句内前文超过 32 字的位置，比较旧版、新版、截断和替换前文。按原对话聚类 |
| `transcript` | CS-Dialogue 自发对话的文字转写。三个源分区全部只做外部测试，不获取语音或人物资料。逐发言保留一段连续中文，按说话人聚类，另作截断和替换对照 |
| `ascend` | 使用中英混说的文字转写，英文片段替换为占位符。对照组只切断新模型在占位符之前的输入 |
| `adjacent` | 同一条消息中的相邻两句，分别使用真实前句、切掉前句及来自另一段对话的等长前句。复述词子集单列，不能用它估计复述的频率 |
| `legacy`、`typed` | 旧聊天回归、长上下文后的单词和短语输入，含简拼、混拼、错序、漏键、重键和邻键。`sentence.tsv` 另测已上屏至少 12 个汉字后，连续输入 11 至 16 个字的整段命中率和首选字符错误率 |
| `contacts` | 只看“电话”“打电话”“邮箱”等固定通用词的填空。这组按目标筛选，不能代表总体输入分布 |
| `continuity` | 未输入、逐键输入和拼完分别回放。只接受完整消耗当前编码且与目标词完全一致的候选。检查新增点选补全不会替换自动上屏首选。`saved-keys.tsv` 另列首次命中首位或前三时点选可减少的按键数，已扣一次点选成本 |
| `ablate`、`branch` | 分别截断整个引擎及单独截断中文新模型。额外对照替换前文并保留相同末尾 |
| `pool`、`probes` | 检查目标有无进入候选池，并将没进前三的原因分成四类。手写的 `contrast` 用于开发。`diagnostics` 单列 80 条日常提示和 200 组相同结尾的对照，不并入语料准确率 |
| `distant` | 在 `extended`、`ablate`、`branch`、`smoltalk`、`transcript` 和 `cloze` 之后运行。比较截短、替换远处文字及只截短新词模型，并按原文中目标词是否出现过分组。按真人猜中比例分档复核 BSC |
| `verify` | 在 `summarize` 之后逐个切片核对 8 组中文候选池与正常引擎回放的样本数、首选、前三和前五，以及四类漏选的计数 |
| `history` | 用可见左侧重新分词，模拟当前句逐词上屏。另取相同结尾的成对题，比较接受首选、主动选其他词后，同样前文和切换话题的首词变化 |
| `touch`、`wordkeys` | 固定布局的偏移触点模拟和有词级上下文的首键、后续键预测。另测词内上屏后的全拼首键和首个九键数字。未使用真实触屏轨迹 |
| `preedit` | 一次连打多个词，检查一个词尚未打完、恰好打完但未上屏、已经开始第二个词这三个位置。另从较长发言独立抽取未上屏的按键前缀。名称含 `one-word` 的表只关闭跨词按键和混拼扩展 |
| `switching` | 在同一段中文里模拟上屏后全拼转简拼、简拼转全拼和混拼，随机抽取已输入至少两键的位置，回放下一键 |
| `pack_first` | 扩展语言主版型的首键预测。保持同一段前文与目标，和旧引擎、只使用新按键模型分别对比 |
| `summarize` | 生成配对比较、语料覆盖、不同前文长度和理论可省按键数。访谈按访谈聚类，有对话编号的切片按对话聚类 |

`continuity.tsv` 选取 2 到 5 字、全拼长度 3 到 12 的目标。表中 `partial` 以已输入至少一键但尚未拼完的位置为单位。`entire` 是从空码到拼完前每一步均在前三的整词数。`both-started` 只比较两个版本均从空码命中的词，`exact` 单列拼完。按对话或句子重采样时，同一词的所有按键一起抽取。诊断集和长句压力集分别统计。数字键由引擎的全拼映射生成。`context-keys-zh-contacts.tsv` 使用相同的固定普通词诊断集，按键位分别记录目标按键名次。输入一键后的候选词名次与输入前预测首键是两项不同的任务。

`onsets.py` 从训练分区的连续词对学习后一词的拼音首键分布。词级标签在词首位置，未知词可用开头汉字。句首、逗号或文件结尾都会阻断词对。按 26 个键保存开平方后量化的概率，九键推断再合并到 8 个数字。表格占 425,932 字节。运行中只根据已显示候选对应的模型结果和已有按键推断词边界。保留第一个词的完整拼音、声母与全简混拼等多种匹配，在键盘触点路径上不追加模型推理。

在 `context-keys-zh-closing.tsv` 和 `context-keys-zh-inside.tsv` 中，拼音标签由原词的完整读音截取。例如“去银”之后的“行”按“银行”中的读音取首键。模型只读光标左侧。读音工具仍可能判断错多音字。同一处空码分别回放全拼、九键、没有前序按键以及模拟刚刚上屏的按键，不能将这些条件当作互不相关的用户样本。

检查内置模型和 V3 语言包的量化导出、文件边界、隔离和键盘切换时，可复用同一工作目录。

```bash
classes=$(mktemp -d)
javac --release 8 -encoding UTF-8 -cp "$ORT" -sourcepath android/src -d "$classes" \
    android/jvmtest/DailyWordsTest.java android/jvmtest/languages/{NetworkTest,LanguageTest}.java
java -DcheckDictionary=data -cp "$classes:$ORT" com.shurufa.ime.DailyWordsTest \
    "$work/assets" "$work/assets/keys.onnx" "$work/out/zh" "$work/out/en"
java -cp "$classes:$ORT" com.shurufa.ime.NetworkTest "$work"/out/{ja,ko,es,fr,de,pt,ru}
java -DlanguageVersion=3 -DlanguageDirectory=packs -cp "$classes:$ORT" \
    com.shurufa.ime.LanguageTest "$work"
```

检查 Android 端行为时，还需运行 `android/jvmtest/audit/run.sh`、`android/jvmtest/languages/run.sh` 及设备回放。比较前请确认两个 APK 的键盘布局、设置和模拟器一致。设备验证使用专用 Android 模拟器。`TIMING=true bash android/devicetest/context.sh emulator-5674` 会调用测试输入框并移动光标，请将设备号换成实际的测试实例。重复运行可观察普通点选后的跨话题排序。测试也依次打开密码框和禁止个性化学习的编辑框，在起始位置及光标移动后检查候选栏，并核对测试输入连接没有收到 `getTextBeforeCursor` 请求，随后回到普通输入框。显式的内存采样与计时分开运行，避免强制回收影响延迟。

手工诊断中的“正确”仅指预先指定的一组答案。自然语言还可能有其他合适的接续。

## 生成结果表

完成所有回放及 GRU 对照后可执行下列命令。输出为汇总计数，不包含原始语料、编辑器内容或个人记录。Android 的时间和内存由模拟器基准单独测量。

```bash
"$TRAIN_PY" training/daily/tables.py "$work/reports" "$work/tables"
```

`primary.tsv` 保留每个语种、来源、长度和任务的计数。`words.tsv` 汇集各窗口和其他对照，`context.tsv` 按目标是否在较早位置出现分层。`keyboard.tsv` 只在同一个语种和同一种输入模式内合并不同来源的按键次数。其余表的口径见[阅读说明](../../docs/daily-prediction/methods.md)。分组间可能共享光标位置，勿跨行直接相加。
