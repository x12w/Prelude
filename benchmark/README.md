# 闻弦预测回放

用相同的题库和选词规则对比两个构建。每次回放使用独立的引擎会话。Android 由 JVM 调用查询与重排，桌面和 iOS 使用各自的 Rust 资源。实测数据和命令见[无上文九键简拼与长简拼延迟](../docs/initials-ranking-2026-12-26.md)。

在 Linux 上准备 Rust、JDK 21、Python 3.10 或更新版本、ONNX Runtime Java 1.20.0 和本地预测数据。用 `ORT_JAR` 指定运行库，`DATA` 指向数据目录。所需基础文件见 [snapshot.py](snapshot.py) 的 `DATA_FILES`。构建时 Cargo 以离线模式运行，需事先准备好依赖。

```bash
bash benchmark/build.sh ours
python3 -B -m unittest discover -s benchmark
python3 -B benchmark/run.py -e android --cases "$cases" --out "$results" --timing 0
```

运行前将 `cases` 指向准备好的题库，将 `results` 设为新的输出目录。每行七列，以制表符分隔，依次是编号、领域、输入方式、上文、按键、逐字按键和目标文字。使用 `android_private` 配合 `--no-context` 可复测禁止个性化学习的编辑框。构建快照和逐条结果保存在本机。仓库不附训练原文和对话测试集。

## 接入新引擎

写一个从标准输入读命令、向标准输出回结果的程序，再登记到 `run.py` 的 `engines()`。字段用制表符分隔，每条命令回一行：

| 命令 | 回复 |
|---|---|
| 启动时 | `ready`、支持的键盘（`pinyin`、`t9`，逗号分隔）、特性（`context` 能用上文，`words` 上文要切词，`next` 能联想，没有写 `-`） |
| `start 九键(0/1) 上文 按键` | `ok` |
| `list 数量` | 候选列表，每项是 `文字\x1f用掉的按键数`，不知道写 -1 |
| `pick 序号` | 剩余按键数；不知道写 `ok`；失败写 `fail` |
| `next 上文` | 联想出的词，只有声明了 `next` 才会收到 |
| `time 九键 上文 按键` | 逐键耗时，单位微秒 |
