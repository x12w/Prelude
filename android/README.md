# 安卓测试版

临时方案：引擎是 `engine/`（Rust）的 Java 移植（算法一致，JVM 上复测 600 句结果与 Rust 版完全相同），
神经重排用 ONNX Runtime Android 1.20（Java 8 字节码版本，便于 dx 处理）。
正式版将用 NDK 编译 Rust 引擎并通过 JNI 调用，届时删除 Java 移植。

构建（不需要 Gradle/NDK）：
```bash
sudo apt install android-sdk android-sdk-platform-23 aapt zipalign apksigner dalvik-exchange
curl -LO https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.20.0/onnxruntime-android-1.20.0.aar
./build.sh ../data onnxruntime-android-1.20.0.aar   # 产物 build/shurufa-test.apk
```

JVM 校验：见 `jvmtest/EvalJvm.java`。

## 输入方式（0.1.4）

键盘顶栏第一个按钮或设置页"输入方式"切换：

| 方式 | 键盘 | 实现 | 数据与许可 |
|---|---|---|---|
| 全键拼音 | 26 键 + 触摸纠错 | Engine | 自建词库 |
| 九键拼音 | 3×4 数字键 + 左侧拼音栏（选定音节） | Engine 数字串切分（`t9`），中间不支持简拼，末尾允许未打完的音节 | 同上 |
| 五笔 86 | 26 键 + 键名字根，`重输` 键 | WubiTable：四码唯一自动上屏、第五码顶屏、补全显示剩余编码 | rime-wubi wubi86（LGPL-3.0），`tools/build_wubi.py` 生成 `wubi.tsv` |
| 手写 | 书写板 + 删除（撤销一笔）/ 重写 | Handwriting：Zinnia（BSD）SVM 的 Java 移植 | Tegaki handwriting-zh_CN（LGPL-2.1+），`tools/convert_zinnia.py` 转成 `hw.bin`（6763 字，13MB） |

手写停笔 1 秒后再落笔，会先把上一个字的首选上屏。

JVM 评测（`jvmtest/`）：九键整句 top1 64.3% / top3 72.7%（全拼 76.0% / 86.7%，同 300 句），平均 16ms；
手写用 Make Me a Hanzi 笔画中线（非真实手写）测 1500 字 top1 54.6% / top5 69.7%，约 6ms/字。

## 0.1.5

- **自动分词**：中文全键不再有手动分词键（该位置改为"重输"，长按/上划仍可插入 `'`）；输入行显示首选候选的拼音切分，切分由词频、用户历史（cache LM）和上文（bigram + 小 Transformer）共同决定。
- **长串纠错**：容错从"整串只允许一次编辑"改为在音节格里做——每个音节可有一处相邻键替换、漏打、多打（连按更便宜）或颠倒，整句可有多处。输入本身能切成合法拼音时罚分 8，切不通时 5。JVM 150 句（含神经重排）：

  | 情况 | 旧（单次变体） | 新（音节格容错） |
  |---|---|---|
  | 无错 | 78.0 / 88.7 | 78.0 / 88.7 |
  | 一处错键 | 52.0 / 57.3 | 60.0 / 69.3 |
  | 一处漏打 | 2.0 / 4.0 | 28.7 / 32.7 |
  | 一处多打 | 47.3 / 52.0 | 78.0 / 88.0 |
  | 两处混合错误 | 0.7 / 0.7 | 38.0 / 45.3 |
  | 三处混合错误 | 0.0 / 0.7 | 26.7 / 33.3 |

  （top1 / top3，%；平均延迟 45ms → 约 75ms。Rust 版引擎尚未同步。）
- **英文候选**：`EnglishEngine`——前缀补全、键盘距离加权纠错、空格自动改正（明显拼错才改，用过的词不改）、漏撇号（dont → don't）、下一词联想、句首自动大写、用户习惯学习、触摸先验。常用词随机打错一键：首选 91.4%，前三 99.4%；词表抽样误改 0.3%。数据见 `tools/build_english.py`。
- **手写**：候选用上文 + 小 Transformer 重排（合成手写 800 字：首选 74.3% → 89.4%，`jvmtest/HwEval2.java`）；停笔计时（默认 0.8 秒，可设）自动上屏首选并清空书写板，候选保留可改选替换，直接继续写即下一个字。
- **界面**：设置页分为 常用 / 输入 / 记录 / 隐私 / 关于；所有弹窗改用 `PreludeUi` 自绘（圆角卡片、胶囊按钮、单选）；"记录"页可搜索、编辑/删除输入历史、忘掉中英文常用词。
