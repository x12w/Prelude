# 基础词典更新（2026-12-13）

## 改了什么

- `data/lexicon.tsv` 从 jieba dict.txt + 评论语料 ×50 换成以万象词库为主的多来源合并，由 [training/build_lexicon.py](../training/build_lexicon.py) 生成。
  - 20.6 万行 → 25.5 万行（25.2 万词）：万象多字词 21.5 万、单字约 1.2 万、万象地名/名人 1 万、THUOCL 领域词 1 万、jieba 回退 3000。
  - 文件 SHA-256 `bd2365e2a5d8188b11e0ac078f906ce0bb2c5ad0c53031e6191025133118d03c`，6.3MB。
- `prediction/rare.tsv` 按新词典重建，并入万象第 21.5–45 万名的长尾词：31.6 万 → 58.7 万词，4.4MB → 10.5MB。
- 来源的提交号与散列都固定在构建器里；许可见 [THIRD_PARTY_NOTICES](../THIRD_PARTY_NOTICES.md)。

| 词 | 旧词频 | 新词频 |
| --- | --- | --- |
| 谷歌 | 无（只在补充表尾部） | 3681，gu ge 首选 |
| 微信 | 无（内置新词表，统一权重 30） | 9239 |
| 抖音 | 无 | 2718 |
| 老师 | 6565 | 49818 |
| 外卖 | 31520（评论放大） | 1946 |

## 词频口径

- 引擎用 log(词频/总词频)，其余常数按旧刻度调过，所以新词频换算到旧刻度：多字词按两边共有词做分位对应；单字按 jieba 独立成词频率排序后套用旧单字曲线（万象单字是字在所有词中出现的次数，不能直接当独立成词概率）。
- 万象的数据问题与处理：
  - 一批同音词权重疑似错位（老是 409258 / 老师 10767、行程 / 形成、几遍 / 即便等 12 对），在 [lexicon_adjust.tsv](../training/lexicon_adjust.tsv) 里互换。
  - 政务、历史类词整体偏低，部分专名被统一压到 10 或 46。处理方法：jieba 换算值更高时取几何平均，只往上修。共修补 44993 个词。
  - 知乎类语料偏置（知乎、题主、谢邀等）和个别异常词，用系数压低。
- 实体层和回退词降一档，并且不超过同音主表最高词的 0.6 倍，避免专名压过常用词。

## 评测

任务由 [training/lexicon_eval.py](../training/lexicon_eval.py) 生成（测试集 7040 项，SHA-256 `b366a7a8…f194`），引擎为当前 Java 版（含神经重排、内置预测表），用 `android/jvmtest/compare.sh` 跑。数字为首选命中数/总数。

| 组 | 任务 | n | 旧 top1 | 新 top1 | 旧 top3 | 新 top3 |
| --- | --- | --- | --- | --- | --- | --- |
| 现代词探针 | 完整拼音 | 220 | 171 | **203** | 192 | **219** |
| 现代词探针 | 简拼 | 220 | 53 | 52 | 73 | 78 |
| UD（通用书面语） | 完整拼音词 | 600 | 440 | 429 | 528 | 515 |
| UD | 简拼 | 450 | 79 | 76 | 130 | 124 |
| UD | 整句 | 200 | 73 | 65 | 90 | 91 |
| UD | 九键整句 | 200 | 36 | 35 | 53 | 52 |
| UD | 下一词 | 1000 | 71 | 64 | 114 | 109 |
| 评论（旧词典同领域） | 完整拼音词 | 600 | 536 | 515 | 582 | 566 |
| 评论 | 简拼 | 450 | 251 | 174 | 318 | 234 |
| 评论 | 整句 | 200 | 151 | 146 | 170 | 162 |

- UD 开发集 + 测试集合计：完整拼音词 872 → 861（1200 项），整句 138 → 130（400 项），简拼 154 → 142（900 项）。书面语略降 1–2 个百分点。
- 评论集下降是预期内的：旧词典把酒店/外卖评论的词频放大了 50 倍，而测试集正是同一批评论（如“酒店、房间、携程”的简拼首选）。
- 试过让 jieba 双向校正（`--down-min 50 --down-ratio 2`）：UD 简拼 142 → 151、整句 130 → 133，但现代词探针 203 → 200。最终没有采用，因为这次的目标是现代常用词。
- 二元组 `bigram.tsv` 和小 Transformer 仍是评论语料训练的，和新词典不完全匹配；换成许可清晰的语料重训后，书面语应能回升（这是已有的待办）。

## 资源与回归

- 桌面 JVM 堆（词典 + 补充表 + 二元组）：旧 122MB → 新 153MB；加载 0.9s → 1.1s。若不加长尾，可用 `--words` / `--tail` 再收小。
- `android/jvmtest/audit/run.sh`：PASS 302 assertions（与旧词典相同）。`training/test_prediction.py` 通过，`cargo test --release` 通过。
- Rust 演示程序可正常加载新词典（25.5 万条）。另外发现一个旧问题：Rust 版神经重排在 laoshi 上会把“老是”排到“老师”前面，旧词典下更严重（老师排第 7）。Java 版没有这个问题。

## 复现

```bash
python3 -m venv venv && venv/bin/pip install jieba==0.42.1 pypinyin==0.55.0 opencc-python-reimplemented==0.1.7
# pinyin_dict.json：pypinyin 0.53.0 的 pinyin_dict 导出为 {码位: 读音}
venv/bin/python training/build_lexicon.py --cache CACHE --fetch --old 原数据包/data/lexicon.tsv \
  --out OUT/lexicon.tsv --tail-out OUT/tail_pinyin.txt
venv/bin/python training/build_rare.py OUT/lexicon.tsv large_pinyin.txt,OUT/tail_pinyin.txt pinyin_dict.json prediction/rare.tsv
```

构建是确定性的：两次从空缓存运行，结果散列一致。
