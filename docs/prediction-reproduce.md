# Prelude / 闻弦 · 0.1.21 预测实验的构建与复现

[使用指南](prediction-updates.md) · [实测报告](prediction-evaluation.md) · [第三方组件](../THIRD_PARTY_NOTICES.md)

以下记录对应 0.1.21 的实验环境。当前 Android 构建和回归入口见 [Android 说明](../android/README.md)。原实验在已经包含当时源码改动的项目根目录执行，使用 Linux、Bash、JDK 21、Python 3 和 Rust。Android 预览版使用 SDK Platform 35、Build Tools 35.0.0。请把缓存、密钥、原始文本与个人状态放在项目目录之外。运行期间保持同一个终端环境。

## 1. 原始基线和数据

严格复现旧结果需要当时归档的 `shurufa.bundle` 和 `shurufa-data.tar.gz`。这里保留原始文件名与散列供核对。当前仓库的历史和数据已经变更，同名文件的最新版本不能直接作为实验基线。下方检查失败时请核对归档，不要把对照组 `$BASE` 换成新版。

```bash
set -euo pipefail
umask 077
RUN=$(mktemp -d)
BASE="$RUN/base"
DATA="$RUN/data"
CACHE="$RUN/cache"
JAR="$RUN/onnxruntime-1.20.0.jar"
mkdir -p "$CACHE"
git clone -q ./shurufa.bundle "$BASE"
test "$(git -C "$BASE" rev-parse HEAD)" = 4f79b996c18555459af2e4fa151550767d9c728b
echo '289596b9ebd85cd50d34adc337bb12aaf8c1b50f3c15c02e8073e846d5e7383d  shurufa-data.tar.gz' | sha256sum -c -
tar -xzf shurufa-data.tar.gz -C "$RUN"

M=https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime
curl -fL "$M/onnxruntime/1.20.0/onnxruntime-1.20.0.jar" -o "$JAR"
echo "c46608681692b3693914defb42fa3119ad7cb6146870581ece247e0ed5793fe8  $JAR" | sha256sum -c -
python3 -m venv "$RUN/venv"
export PYTHON="$RUN/venv/bin/python"
"$PYTHON" -m pip install jieba==0.42.1 pypinyin==0.55.0 opencc-python-reimplemented==0.1.7
```

如果已有对应文件，可以直接将环境变量指向它们。基础数据包还包含开发用语料和训练权重。打包脚本使用 [资源白名单](../android/stage-assets.sh)，只复制运行时实际需要的文件。

## 2. 快速回归

```bash
python3 -B training/test_prediction.py
bash android/jvmtest/audit/run.sh "$DATA" "$JAR"
export CARGO_TARGET_DIR="$RUN/rust"
cargo test --manifest-path engine/Cargo.toml --locked --no-default-features
cargo test --manifest-path engine/Cargo.toml --locked --release
cargo fmt --manifest-path engine/Cargo.toml -- --check
cargo clippy --manifest-path engine/Cargo.toml --locked --all-targets --release -- -D warnings
```

JVM 控制用例通过编辑器替身驱动实际 IME 逻辑。替身不实现 Android 文件提供器和后台调度。新增的预测及授权断言输出 `PASS 294 assertions`。早期审计包中另有 24 个回归项，报告所述结果是在临时副本的编译列表里补入新依赖后运行的。

## 3. 重建内置预测资源

运行应用、编译 Rust 和做常规测试均可直接使用仓库中的 `prediction/context.tsv`、`prediction/words.tsv`。独立验证时输出到临时目录。

```bash
"$PYTHON" -B training/build_prediction.py model --cache "$RUN/common" --fetch --out "$RUN/rebuilt"
cmp prediction/context.tsv "$RUN/rebuilt/context.tsv"
cmp prediction/words.tsv "$RUN/rebuilt/words.tsv"
"$PYTHON" -B training/build_prediction.py pack prediction/examples/extended.txt "$RUN/rebuilt/Prelude.tsv" --version 20261213
cmp prediction/examples/Prelude.tsv "$RUN/rebuilt/Prelude.tsv"
```

[生成器](../training/build_prediction.py) 固定上游版本、12 份文件的散列、读音修正和排序规则。`--fetch` 仅补充缺少的公开源文件。已有缓存可去掉此选项。代码不会把个人历史文件当作数据源。

可选的新词发现检查如下。输出默认全部保留旧词，新建议仅为注释。最后一条命令在没有审核任何新词时应输出 `unchanged`。

```bash
"$PYTHON" -B training/discover_words.py "$RUN"/common/CN-*.txt --traditional \
  --data "$DATA" --current prediction/examples/extended.txt --out "$RUN/suggestions.txt"
"$PYTHON" -B training/build_prediction.py refresh "$RUN/suggestions.txt" "$RUN/rebuilt/Prelude.tsv"
```

[审核与发布示例](prediction-updates.md) 中有 4 个核对过的附加词。若不想从文本发现新词，可直接维护带拼音的词源。全部显式注音时生成和刷新词包只需 Python 标准库。

## 4. 重做 9,900 项对照和授权实验

```bash
bash android/jvmtest/benchmarks.sh "$BASE" "$DATA" "$JAR" "$CACHE" "$RUN/results" --fetch
cmp docs/prediction-bench/tasks.sha256 "$RUN/results/tasks.sha256"
for name in dev-before dev-after test-before test-after test-with-pack; do
  diff -u <(cut -f1-7 "docs/prediction-bench/$name.tsv") <(cut -f1-7 "$RUN/results/$name.tsv")
done
for name in paired paired-pack extended learning-dev learning-test; do
  cmp "docs/prediction-bench/$name.tsv" "$RUN/results/$name.tsv"
done
```

[完整脚本](../android/jvmtest/benchmarks.sh) 生成开发、测试和两个个人化文件，再顺序运行旧版、新版、授权、撤销和词库对照。按 `tasks.sha256` 验证样本。`top1/top3/top5/shown` 都是次数，`shown` 是至少提供一个候选的次数。`paired.tsv` 给出每个阈值的新增、丢失和两版都命中的数量，`filtered` 为额外排重对照。耗时会受设备负载影响，所以比对时去掉两列计时。

在 `learning-test.tsv` 中，`travel` 与 `study` 分别独立运行。`first16` 和 `first128` 只确认前 16、128 条，`approved` 确认全部 512 条，`weekly`、`day30`、`day90`、`day240` 是没有新增授权的重算结果。`revoked` 从 `weekly` 单独恢复并全部撤销。`demo` 单独使用 32 条合成词，只确认其中一半。测试还逐条断言未确认、权重归零和撤销后的完整候选与初始状态相同。

[通用任务生成器](../training/prediction_eval.py) 固定 UD 的 r2.17 数据及 [Tatoeba](https://tatoeba.org/en/downloads) 普通话快照的 SHA-256。Tatoeba 下载链接随时间更新，若校验不同，精确复现需使用原快照。允许做新一轮实验时，可给完整脚本增加 `--new-snapshot`，保留新的结果和散列，不应要求它们和上表相等。脚本会清除临时的逐句任务与逐项排名。`$CACHE` 仍会保留外部原文，切勿打入 APK 或提交。

## 5. 独立的 Android 预览版

构建脚本需要 `ANDROID_HOME` 指向 SDK，并安装 `unzip`、`zip`、`readelf` 和 `sha256sum`。下方示例在单独的私有目录创建一把本地测试签名。要在自己构建的预览版上继续覆盖升级，请妥善保存该签名及口令。

```bash
: "${ANDROID_HOME:?请先设置 SDK 路径}"
ORT="$M/onnxruntime-android/1.22.0/onnxruntime-android-1.22.0"
curl -fL "$ORT.aar" -o "$RUN/ort.aar"
curl -fL "$ORT-sources.jar" -o "$RUN/ort-sources.jar"
export PREVIEW_KEYSTORE="$HOME/.local/share/prelude-keys/preview.jks"
mkdir -p "$(dirname "$PREVIEW_KEYSTORE")"
read -rsp "预览签名口令 " PREVIEW_PASSWORD
echo
export PREVIEW_PASSWORD
if [[ ! -e "$PREVIEW_KEYSTORE" ]]; then
  keytool -genkeypair -alias prelude-preview -keyalg RSA -keysize 3072 -validity 3650 \
    -keystore "$PREVIEW_KEYSTORE" -storepass:env PREVIEW_PASSWORD -keypass:env PREVIEW_PASSWORD \
    -dname "CN=Prelude Local Preview"
fi
bash android/build-preview.sh "$DATA" "$RUN/ort.aar" "$RUN/ort-sources.jar" "$RUN/prelude.apk"
```

[构建脚本](../android/build-preview.sh) 校验 Android ONNX Runtime 1.22.0 的 AAR 和源码包散列，编译 Java，打包 arm64-v8a 与 x86_64，检查原生库与 APK 对齐并验证签名。预览包使用独立应用 ID `com.shurufa.ime.prediction`，不会覆盖 `com.shurufa.ime`，不会读取旧包的历史。交付的测试 APK 使用本次临时签名，签名私钥未分发。自行构建且签名不同时，请用独立测试设备或模拟器。卸载已有预览版会丢失它的应用数据。

[原应用构建脚本](../android/build.sh) 仍要求原 `android/debug.jks`。本工作区没有该密钥，本次没有生成可覆盖原应用签名的版本。

## 6. 在独立测试设备计时和验证更新

```bash
bash android/devicetest/build.sh "$JAR" "$RUN/benchmark.apk"
adb install -r "$RUN/prelude.apk"
adb install -r "$RUN/benchmark.apk"
for i in 1 2 3 4 5; do
  adb shell am instrument -w com.shurufa.preview.bench/com.shurufa.ime.DeviceBenchmark
done
```

请使用同一把预览密钥构建目标与计时包。单独的 [计时程序](../android/devicetest/DeviceBenchmark.java) 只读取 APK 内资产并构造内存样本，不访问应用的输入历史和偏好。成功时返回 `INSTRUMENTATION_CODE: -1`。`load-ms` 依次是基础词典、新增表和神经模型加载时间。其他每组的两列分别是 P50 和 P95 毫秒。`pack-5000-ms` 与 `recalculate-512-ms` 是单次计时。

验证更新时，在系统文件选择器中选专用文件夹并确认“导入并跟踪”。用新版同名文件替换顶层 `Prelude.tsv`，点“立即检查更新”，确认版本和候选变化。若想检查系统调度，可选每天，待超过对应间隔后，在测试设备触发 `adb shell cmd jobscheduler run -f com.shurufa.ime.prediction 27121`。强制触发只唤起系统任务，不能绕过应用内的周期判断。报告里的时间推进来自隔离模拟器专用测试夹具，交付 APK 不含调钟或改写授权的测试入口。

## 7. Rust 演示

```bash
cargo run --manifest-path engine/Cargo.toml --release --bin demo -- "$DATA" "$RUN/demo.tsv"
```

输入拼音后按数字选词，输入空行看联想。用 `:ctx 人工` 再按空行可测试“智能”。用 `:history 1` 查看合格记录，`:approve 1` 和 `:revoke 1` 仅操作刚查看的那一条。处理后需重新查看再选择。`:privacy on` 进入隐私模式，`:clear` 清除演示记录与个人偏好。省略状态路径时优先使用 `XDG_STATE_HOME` 或 `LOCALAPPDATA`，否则放在 `~/.local/state/prelude/demo.tsv`。默认文件位置与基础数据分离，Unix 新文件模式为 `0600`。
