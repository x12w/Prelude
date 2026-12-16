# 2026-12-16 多语言词库

Beta 目录第 5 版供 Android 0.2.4 Beta（versionCode 59）使用。日语、韩语、葡萄牙语沿用第 4 版文件。西班牙语、法语、德语、俄语使用第 5 版文件。第 4 版用户只需检查后四种语言。

[Beta 目录第 6 版](https://apps.x12w.com/prelude/languages/v1/beta/manifest.json)沿用上述七个文件。英语的 122 个单词和 37 个词对已合入[英文资源 v2](../../../docs/english-resources.md)，Android 0.2.5 Beta 起可选。下文的英文基线和增量测试均保留当时的测试条件。

## 选词和适配

查阅[49 个公开来源](sources.tsv)，结合各语种键盘常用的工作、移动设备、社交和输入场景整理候选。年度新词、网络用语、较早出现的常用词和补充词形均有收录。来源表按语言记录查阅日期、主题与链接。一个网页可以支持一种用法或拼写，表内没有逐词热度或用户输入统计。

| 语言 | 候选 | 新增 | 替换低频词形 | 修正显示 | 搭配 | 最终词条 | 适配重点 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| [日语](ja.tsv) | 210 | 184 | 0 | 0 | 20 | 48,276 | 汉字与假名读音，罗马字和十二键假名共用词表 |
| [韩语](ko.tsv) | 330 | 110 | 110 | 0 | 30 | 60,000 | 两套式键位、完整音节、初声与分写搭配 |
| [西班牙语](es.tsv) | 440 | 128 | 128 | 0 | 27 | 60,000 | 重音与 ñ，保留无重音检索 |
| [法语](fr.tsv) | 441 | 105 | 105 | 0 | 26 | 60,000 | 重音与连字、双布局和地区词汇 |
| [德语](de.tsv) | 291 | 129 | 129 | 10 | 23 | 60,000 | 名词首字母、缩写、复合词和变音字母 |
| [葡萄牙语](pt.tsv) | 521 | 101 | 0 | 1 | 27 | 56,748 | 兼顾巴西与葡萄牙用法，保留 ç、重音与 Pix |
| [俄语](ru.tsv) | 339 | 112 | 112 | 0 | 27 | 60,000 | 西里尔拼写、е 与 ё、常用屈折变化 |
| [英语](en.tsv) | 428 | 122 | 0 | 0 | 37 | 50,122 | 本地合并测英美拼写、空格纠错及下一词 |

同一语言按小写表记去重。3,000 个候选里有 1,998 个已经存在且保持不变，11 个只调整显示，991 个是新增词条。七个下载包新增 869 词，腾出 584 个位置，净增 285 词。基线为闻弦 Android 0.2.4 发布版，英文基表含 50,000 词和 131,579 个词对。

- 每份语言 TSV 的三列依次是主题、优先级和用空格分隔的表记。日语可以写作 `推し活:おしかつ`。片假名可自动转成平假名读音。每条都检查 NFC、字符范围、长度和重复。读音和拼写由 [ScriptInput](../../../android/src/com/shurufa/ime/ScriptInput.java) 和实包回放再次核对。
- 优先级从 1 到 3，3 较常用。下载包按原总频次的 0.42、3.8、6 ppm 换算整数权重，韩语为 1.6、5.2、9 ppm。最高不超过模型词表末项权重。英语直接用 640、1300、2600。权重表达人工排序意图，不能据此计算搜索量。
- [搭配表](phrases.tsv)给出前词、后词和权重。七包共增加 180 组接续提示，前词也为新增词的 29 组另建普通词对供长上下文使用。英语使用相对计数，保留每个前词已有的后词和加载器 24 个后词上限。
- [显示修正](display.tsv)保持小写键、读音与频次。达到 60,000 词的包只从[指定名单](retire.tsv)腾出位置，不改动模型前 8,190 个词 ID。名单排除模型词、已有词对、表情触发词以及本批选词和搭配。每个替换项都核对原频次和保留的较高频同前缀词。词尾重排后按旧 ID 重建搭配索引，对照表记和读音核验全部 627,615 条旧关系。
- [第 4 版原名单](history/retire-v4.tsv)仅供复核。第 5 版恢复了西 22、法 24、德 45、俄 5 个词形，其中 94 个依赖变音符号或大写，另两个为 `интеллекте` 和 `информационном`。改选同一语言中无大小写或变音还原需求的低频词形。西、法、俄保留同一归一化键下更高频的规范表记。德语优先调整少见拼写与低频屈折形式。键位、表情、模型和原有署名均保留。

## 复现数据

从项目根目录执行。脚本只读基表与快照，拒绝非空输出目录。支持 Python 3.10 及以上版本。单独生成英语不需要 OpenSSL、语言包、签名密钥、训练数据或联网。

```bash
src=training/languages
work=$(mktemp -d)
python3 "$src/test_lexicon.py" -v
python3 "$src/adapt_lexicon.py" "$work/en-build" --english data
(cd data && sha256sum -c "$work/en-build/delta/en/base.sha256")
(cd "$work/en-build/delta/en" && sha256sum -c SHA256SUMS)
```

`delta/en/en_words.tsv` 和 `delta/en/en_bigram.tsv` 是无表头、Tab 分隔的增量。`english/` 是仅供回放的合并表，按权重降序稳定排序。不要用增量文件覆盖 `data/` 中的基表。`audit/` 保留每个候选的收录状态，`stats.tsv` 给出各语言总数。

复现七包还需 OpenSSL 和本地留存的签名快照。构建始终从已验证的第 3 版开始，避免把本批词条重复叠加。第 4 版是第 5 版发布时的上一份签名目录。下列命令只生成无签名测试包并对照文件，不执行发布。

```bash
ops=server/words
pub="$ops/words-signing-pub.pem"
base="$ops/releases/languages-beta-3"
final="$ops/releases/languages-beta-5"
python3 "$src/adapt_lexicon.py" "$work/build" --catalog "$base" --pub "$pub" --english data
python3 "$src/package.py" "$work/build/out" "$work/part4" --serial 4 --version 4 --min-app 59 \
  --code ja --code ko --code pt
python3 "$src/package.py" "$work/build/out" "$work/part5" --serial 5 --version 5 --min-app 59 \
  --code es --code fr --code de --code ru
for pack in "$work/part4/"*.plp "$work/part5/"*.plp; do
  cmp "$pack" "$final/$(basename "$pack")" || exit 1
done
python3 "$src/verify_lexicon.py" "$base" "$final" --pub "$pub" --output "$work/structure.tsv"
```

`package.py` 按当前训练目录的 `layouts.tsv` 写入键盘布局。复核历史版本时使用 0.2.4 的布局、模型和客户端源码。若要重建完整第 4 版，在临时目录复制八语源表及规则，用 `history/retire-v4.tsv` 替代副本中的 `retire.tsv`，通过 `--source` 传给构建器，再以版本 4 打包全部七语。

## 复现回放

使用 JDK 17 或以上，把 `ORT` 设为桌面版 ONNX Runtime 1.20.0 JAR 的绝对路径。以下命令调用 [LexiconReplay](../../../android/jvmtest/LexiconReplay.java)、[EnglishDeltaTest](../../../android/jvmtest/EnglishDeltaTest.java) 和 [RetiredInputTest](../../../android/jvmtest/RetiredInputTest.java)。仅测英语时无需任何签名目录。完整命令带上 `--daily test` 后会额外读取 `data/daily/test`。没有这套语料时省略该参数即可复测所有定向用例。

```bash
ORT="$PWD/android/jvmtest/onnxruntime-1.20.0.jar"
python3 "$src/replay_lexicon.py" "$work/en-build" "$work/en-checks" --ort "$ORT"
python3 "$src/replay_lexicon.py" "$work/build" "$work/checks" --ort "$ORT" \
  --previous "$base" --current "$final" --pub "$pub" --daily test --jobs 3
```

- `target-detail.tsv` 对齐前后版本的相同输入、目标、名次、前五项和空格结果。`target-metrics.tsv` 按语言、布局、测试项汇总。0 表示在返回范围内没有命中。原文回显不算词库命中。`retired-after.tsv` 另测低频词形的原样输入与空格确认。
- 每个语言取第一种布局计一次。八语 991 个新增词完整输入后 983 个首位、990 个前三、991 个前五。按键数约六成和少最后一键时分别有 723、940 个位于前三。七语 180 组接续的前三命中从 26 增至 164，前五全部命中。
- 英语 `english-space.log` 记录新增词空格误改从 22 降至 0，原 50,000 词改写结果不变。37 组下一词在纯词对下有 31 组进前三，加载 `daily-en.bin` 后只有 9 组。`phrase-isolation.tsv` 每次只留同一前词的一个后词做诊断，模型前三仍为 9 组。
- `holdout.tsv` 在 130,926 个下一词位置的前三命中从 45,976 增至 45,978。带上文的半长前缀共 103,332 个，前三从 80,894 增至 80,900，首位从 43,749 降至 43,748。第 4 版后根据回放和原文保留检查调整过替换表，这组结果适合作回归对照。实际使用还受输入分布、上下文和个人学习影响。
