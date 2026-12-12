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
