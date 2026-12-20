# 桌面输入与外观验证

本轮以本地预览版为准。安装、设置和试打见[桌面版使用指南](desktop.md)，构建方法和原有预测指标见[原生版文档](native-input.md)。下表的「通过」只表示列出的环境和用例通过。

## 已验证的范围

| 环境 | 覆盖与结果 |
| --- | --- |
| Linux 独立版、Fcitx 5 和 IBus | 在隔离的 X11 显示和会话总线上，分别用 GTK 3 和 Qt 6 文本框验证。六组都通过组词、九键、英文实时输入与主动补全、翻页、切换、撤销、剪贴板开关、设置快捷键和密码框测试 |
| KWin | 虚拟 Wayland 会话通过原生输入、外观热加载、联想透传和密码框测试 |
| Ubuntu 24.04 amd64 | 从旧包 `preview2` 升级数据、设置、Fcitx 5 和 IBus 四个 DEB 到 `preview3`，检查依赖、文件与应用菜单。切换和关闭偏好、英文 v2 的资源与策略文件在升级前后摘要一致。Qt 6.4 下试打、深浅色、切换、手写和资源管理均可打开 |
| Windows | MinGW-w64 编译两种架构。Wine WoW64 中的 COM 宿主加载两种 TSF DLL，通过输入服务、会话和桌面功能测试。用真实图形程序试打、改外观、导入词库和管理下载。仍需原生 Windows 应用验证 |
| macOS | 用 macOS SDK 编译 Intel 和 Apple 芯片版本并链接通用程序。未实测系统输入源、菜单与授权 |
| iOS 与 iPadOS | 编译设备及模拟器的三个核心静态库。用 Mac Catalyst 编译检查 UIKit 源码。未在 iPhone、iPad 或 Xcode 模拟器运行 |
| Android | API 34 模拟器离线安装独立预览包，三组设备检查分别通过 1852、139 和 142 项断言 |

macOS 预览包采用本地临时签名。分别核对了两个架构的应用标识、Info.plist 和资源清单摘要，并逐一比对 62 个资源。签名没有开发者证书及 CMS 数据。Linux 上的 `rcodesign verify` 会报告缺少 CMS，尚需在 macOS 用系统工具验证和实际试打。预览包没有公证。

Android 另用 JVM 回归脚本验证，预测与授权组通过 335,637 项断言，中文对话模型通过 1,355 项检查。界面表检查覆盖 1,666 个标签、9 种语言和 1,509 处文本引用。JVM 断言包括大量逐条枚举的键位、分词和候选检查，数量不代表独立使用场景数。

### 预测和资源

- 用稳定与测试语言包对照 Android 与桌面端的候选和按键模型。在空上下文、正常序列及越界标识序列上，共比较 240,666 个概率，最大绝对差约 0.000000298。它衡量两端计算的一致性，无法推算聊天命中率。
- 用同一手写模型对照 Android 的 ONNX Runtime 和桌面实现。17 组笔迹首选全部一致，114,971 个相对分数按测试精度比较无差异。另测空指针、过长笔迹和生僻字读音。
- 依据本地测试频道签名目录逐一读取 742 个兴趣词库，核查 77,591 条词条及 2,601 条直接输入短语。另测语言隔离、错误文件拒绝、个人词库预览与替换、撤销选择、隐私模式、重复确认和资源变更后拒绝旧候选。
- 跨语言切换的微基准使用同一个输入会话，轮换后依次输入单键，跳过每个模型第一次加载。日语 `k` 和韩语 `d` 交替 60 次，首次按键处理的中位耗时由 49.55 ms 降至 0.30 ms。西语 `h`、法语 `b` 和德语 `h` 轮换 60 次，由 47.30 ms 降至 0.10 ms。缓存前后候选相同。计时包含保护状态同步和首键求值，未计入切换动作、绘制与应用响应。上述结果依赖测试机，缓存容量为三个语言包。

### 界面语言与切换

桌面词表包含 775 条界面文本，检查 18 个源码文件及样式和配色名称。Qt 设置窗口在 760 × 580 和 960 × 720 两种尺寸下逐一切换 9 种界面语言，遍历 10 个页面，共 180 个组合。测试机没有报告文字截断或越过窗口左右边界。在试打区输入 `nihao`，打开输入方式菜单再取消，改强调色、记色方式、样式和界面语言后，仍能用原始候选的点击信息选中「你好」。

Linux 独立版首次保存外观时会把现有的自动联想偏好写入设置。之前这会使试打区的点击失效。现在自动联想只影响选词后的行为，关闭时收起自动显示的联想。另用 Windows 的最小窗口检查俄语长标签和不同样式之间的选色恢复。

### 候选布局

共享排版检查覆盖 12 种样式、横竖两种排列、10 / 13 / 17 / 22 pt、五种候选数量、有无数字、长短词与四种可用空间，共 7680 种组合。逐项检查高度、边界、重叠和中心点选词。在 Wine 图形界面里另试了 22 pt、九项、切换背景、缩小窗口和选取带提示的第七项。

### 像素终端绘制

在 Wine WoW64 的 x64 设置窗口连续输入时观察到点阵背景更新滞后。逐个点构建图形路径会产生几千次绘制请求。现在 Windows 用图案画刷一次平铺，Linux 与 macOS 批量提交矩形。背景只使用颜色和几何信息。

用同一份 [Windows 绘制测试](../platforms/tests/card-paint.cpp) 对照修改前后的 x64 渲染器。目标是独立的 32 位色深位图，九个候选、竖排、16 pt、深色。预热一帧，再记录六帧的平均时间，包含同步绘制。以下为本机 Wine 测值，未包含预测、窗口合成和应用响应时间。

| 显示缩放 | 候选区像素 | 原逐点绘制 | 图案画刷 |
| --- | --- | --- | --- |
| 100% | 712 × 279 | 289.67 ms | 2.30 ms |
| 125% | 890 × 357 | 289.31 ms | 3.39 ms |
| 150% | 1068 × 426 | 280.08 ms | 3.33 ms |
| 200% | 1424 × 568 | 327.78 ms | 5.48 ms |

在 Win32 和 x64 构建上分别用深、浅两套主题检查点阵覆盖范围、取消装饰、非零绘制起点和首项命中。`windows-card` 随 Windows CTest 运行。帧耗时供观察，不设跨机器的速度断言。

### 输入服务启动

复测 Ubuntu 的 Qt 6 文本框时观察到一次验证码选词失败。隔离排查时发现，Qt 在 IBus 发布套接字之前启动，整个测试窗口都可能直通按键。改为确认 IBus 可响应后再创建文本框，连续 16 次重新创建独立显示、总线、输入服务和测试窗口，都能正确切换剪贴板开关并选取验证码及含有重复方括号的文本。

## 复现

在解压后的原生源码根目录运行。需要先按[构建指南](native-input.md#从源码构建)准备编译依赖和资源。将下列 `build/prelude` 替换为实际构建目录。

```sh
python3 platforms/appearance.py --check
python3 platforms/tests/check-labels.py
cargo test --manifest-path engine/Cargo.toml --no-default-features --locked
cargo test --manifest-path platforms/Cargo.toml --locked
QT_QPA_PLATFORM=offscreen ctest --test-dir build/prelude --output-on-failure
PRELUDE_MODEL_DIR="$PWD/build/prelude/resources" \
  cargo test --manifest-path engine/Cargo.toml --no-default-features --lib --locked \
  packaged_dialogue -- --ignored
```

以下测试需要本机已安装对应框架和图形设置工具、Xvfb、xclip、xdotool、DBus、GTK 3 Python 绑定或测试用 Qt 客户端。每次调用脚本会创建临时用户目录、显示与总线。剪贴板测试只向隔离显示写入合成样本。

```sh
PRELUDE_TEST_GUI=1 PRELUDE_TEST_PASTE=1 bash platforms/tests/gtk-test.sh fcitx
PRELUDE_TEST_GUI=1 PRELUDE_TEST_PASTE=1 \
  PRELUDE_QT_CLIENT="$PWD/build/prelude/linux/desktop/prelude-qt-test" \
  bash platforms/tests/gtk-test.sh ibus
```

跨端对照还需要 JDK、ONNX Runtime Java 桌面版 JAR，以及包含 `languages-stable-1`、`languages-beta-6` 和 `interests-beta-2` 的发布目录。外部运行库与按需下载资源不随源码包附带。脚本读取本地目录，未连接更新服务器。

```sh
bash platforms/tests/check-ink.sh /path/to/onnxruntime.jar
bash platforms/tests/check-networks.sh /path/to/releases
```
