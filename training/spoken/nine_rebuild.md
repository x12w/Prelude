# 重建无上文九键简拼模型

Android 和轻量原生引擎共用这组资源。普通打包使用 `prediction/` 下的成品。重训时请在同一份源码和词表上同时生成四个文件。桌面版不加载这组九键数据。格式和兼容性见[内置资源](../../docs/builtin-data-formats.md)。

## 数据与方法

- [nine.py](nine.py) 复用[清单](../../docs/daily-prediction/streams.sha256)中四份中文训练流，生成 19,760,926 个 3～24 字样本。再从[口语词表](../words/zh_dialogue/)选择 1,166 种能独立使用、在训练流中出现过至少 64 次的日常或轻松表达，按整分句计数加权成 91,916 行。权重不使用原始消息的统计列。
- 从旧版 `P9I1` 开始，第一轮训练 78,000 步，提高整句可辨别的样本所占比重。第二轮训练 44,500 步，增加同一句内较难位置的损失权重。每轮在固定步数取参数均值。损失权重不参与反向传播。两轮均保留逐字预测的损失，降低前一个字选错时对后面的影响。
- [NineOrders.java](NineOrders.java) 枚举 3～6 位数字串，在新模型上独立计算每个数字串的排序，清空前一次的词语模型路径，避免并行分配影响同分项。导出时和 Android 运行时使用相同的 ONNX Runtime 会话配置。简拼模型和 PLQ3 在建会话时折叠固定权重的反量化操作，避免每次按键重复计算。更改推理配置后也要重建排序表与短码缓存，浮点舍入误差可能改变接近同分的项。再用 [nine_usage.rs](nine_usage.rs) 追加训练分句统计。按训练频次为 4,608 个常用码保存候选路径，另为 20,962 个易与全拼或混拼混淆的码保存备选。短码导出同时需要旧、新两份模型，以保留高歧义短输入的已有选择。命中缓存后仍须校验读音、手动边界、模型字表和实际消耗的按键。
- [nine_phrases.rs](nine_phrases.rs) 从相同四个训练流统计可独立使用的短语、开头和结尾。保留 114,841 条词表编号组合（P9C2，去掉尾部零填充后共 1,626,953 字节），其中 38,729 条带低频分句权重。五至十字短语至少出现在六条不同消息的开头或结尾，并且至少两次独立成句，才能进入补充层。只有同码没有高频整句时才保留一条。该层只补充首页后四项，不参与首选打分。五、六位数字的歧义更多，只有原候选与同页另一整句在相同位置连续重复至少三个字，且新读法没有这样的重复时，才允许换位。口语短语只在无上文时使用。整句拼接须同时匹配重叠文字和读音。没有为横评题目添加映射，也不读取用户历史。

轻量原生引擎另用 `nine-spans.bin` 核对九键全拼的四字搭配。它只比较已经拼出的、长度与首选相同的完整多词路径。由 [nine_spans.py](nine_spans.py) 按消息统计 MASSIVE 和 CrossWOZ 训练分区里四字搭配的频次，同条消息只计一次。取两份统计中较大的次数，至少有 6 条消息支持才进入表。产物有 5,715 行指纹和量化权重，不能生成新的候选。它独立于前面四个文件，旧包没有该文件时跳过这一步。

## 操作步骤

先按[语料准备](../daily/README.md)和[既有模型说明](README.md)准备本地数据、Python 依赖与工具链。还需要 JDK、Rust、ONNX Runtime 1.20.0 JAR 及编译横评所需的模型。以下命令在仓库根目录运行，训练和蒸馏均写入临时目录。训练流的使用范围见[第三方说明](../../THIRD_PARTY_NOTICES.md)。

```bash
set -euo pipefail
work=$(mktemp -d)
old=c99e96b46d181c5e14628263bde203a2e3f4df09
git show "$old:prediction/nine-initials.bin" > "$work/previous-initials.bin"
git show "$old:prediction/nine-order.bin" > "$work/previous-order.bin"
python3 -B training/spoken/nine.py samples "$work/train"
python3 -B training/spoken/nine.py refine "$work/train" "$work/encoder" "$work/previous-initials.bin"

mkdir -p "$work/models" "$work/classes"
cp prediction/{daily-zh,sentence}.bin "$work/models/"
cp "$work/encoder/nine-initials.bin" "$work/models/"
bash benchmark/build.sh ours
cp="$PWD/data/benchmark/build/ours/classes:$PWD/android/jvmtest/onnxruntime-1.20.0.jar"
javac -cp "$cp" -d "$work/classes" training/spoken/NineOrders.java
orders=(java -Xmx2600m -cp "$work/classes:$cp" com.shurufa.ime.NineOrders)
"${orders[@]}" "$PWD/data" "$work/models" "$work/models/nine-initials.bin" \
  "$work/train" "$work/order-2.bin" 2 6
rustc --edition=2021 -O training/spoken/nine_usage.rs -o "$work/usage"
"$work/usage" data/daily/out/zh "$work/order-2.bin" > "$work/models/nine-order.bin"
"$work/usage" data/daily/out/zh --phrases > "$work/models/nine-phrases.bin"
"${orders[@]}" --short "$PWD/data" "$work/models" "$work/previous-initials.bin" \
  "$work/train" "$work/previous-order.bin" "$work/models/nine-short.bin"
for name in initials order short phrases; do
  sha256sum "$work/models/nine-$name.bin"
  cmp "$work/models/nine-$name.bin" "prediction/nine-$name.bin"
done
python3 -B training/spoken/nine_spans.py "$work/nine-spans.bin"
cmp "$work/nine-spans.bin" prediction/nine-spans.bin
```

若换用其他显卡、数学库或编译器，先比较编码器的散列，再检查派生文件。编码器变化可能同时影响排序表与短码，短语表可独立校验。原始对话、逐条回放和训练检查点只保存在本地。

| 文件 | SHA-256 |
| --- | --- |
| `nine-initials.bin` | `e0fae78588adfac50960fe840a21f9b4f60a943b8d8043cd87ccf215247d91c1` |
| `nine-order.bin` | `2f4298f15fde45d9c71e0726be04ce5cb204284ea8923e151d5e1fc5bc7e5c7c` |
| `nine-spans.bin` | `87a9524959825d60a2dc35ca5ae39cfbdd1e892d2f0cadb829579978a886defa` |
| `nine-short.bin` | `20a3bd710c1cfb0f838ea5dd6d2ecec0ad9b1ef52c2cc8e3cfeb28878dbd7a93` |
| `nine-phrases.bin` | `10ffca0d7fe8fcb78ff63588b1fb52d58827fa23d2d953122655ffd6806c6bae` |
