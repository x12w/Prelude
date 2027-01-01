# 闻弦的前端界面架构

[系统架构](architecture.md) · [键盘操作指南](keyboard-guide-and-testing.md) · [桌面指南](desktop.md)

本文按 2026 年 12 月 26 日的代码梳理各端界面。前端负责接收系统输入、展示候选并向宿主写字，也提供设置和试打。它们有时共用绘制代码，但编辑目标和生命周期不同。仓库里的 HTML 评测页属于测试工具。重构后的接口和职责见[跨端公共逻辑与平台边界](shared-architecture.md)。

## 先确定正在调试的界面

| 场景 | 界面入口 | 谁修改文本 |
| --- | --- | --- |
| Android 任意应用唤起键盘 | [ShurufaIME.onCreateInputView](../android/src/com/shurufa/ime/ShurufaIME.java) | 输入法服务通过当前 `InputConnection` 操作宿主编辑器 |
| Android 设置首页「点此试打」 | [SettingsActivity 中的 EditText](../android/src/com/shurufa/ime/SettingsActivity.java#L1196) | 系统当前启用的输入法。可验证真实编辑器交互 |
| Android 版型编辑与试打 | [KeyboardSizeActivity](../android/src/com/shurufa/ime/KeyboardSizeActivity.java#L177) | `KeyboardTrial` 通过 `TrialTyping` 更新页内试打区，可在正式保存前测试草稿 |
| 桌面系统输入 | Linux 独立服务、可选 Fcitx 5 / IBus，Windows TSF，macOS InputMethodKit | 系统适配层把会话结果交给当前应用。候选面板由服务、客户端或所选框架绘制 |
| 桌面图形设置 | Linux Qt Quick、Windows Win32、macOS AppKit | 设置程序持有独立的 `PRE_TRIAL` 会话，试打结果只进入预览 |
| iOS 键盘与宿主 | [Keyboard.m](../platforms/apple/iOS/Keyboard.m) 和 [Host.m](../platforms/apple/iOS/Host.m) | 键盘扩展通过 `textDocumentProxy` 写字。宿主负责设置、说明和资源操作 |

## Android 系统键盘

### 窗口和绘制

[FullHand](../android/src/com/shurufa/ime/FullHand.java#L45) 负责整个输入窗口里的层次、可见区域和尺寸。下面展示常规停靠时的关系。手写、悬浮和自动填充层按条件出现。

```text
系统输入窗口
└─ FullHand.window  FrameLayout
   ├─ root  纵向 LinearLayout
   │  ├─ HandOverlay        全屏手写扩展区
   │  ├─ floatLayer         悬浮容器、移动手柄
   │  └─ KeyboardDock       键盘可用空间、位置与预览
   │     └─ KeyboardView    绘制组合行、候选、工具栏、键和面板
   └─ inline                对齐键盘头部的系统内联填充区
```

`FullHand` 根据导航栏留白、实际可见范围、当前字段和键盘模式更新布局。悬浮时会调整容器关系和可触区域。[KeyboardDock](../android/src/com/shurufa/ime/KeyboardDock.java) 与 [FloatingPreview](../android/src/com/shurufa/ime/FloatingPreview.java) 处理键盘位置和浮动预览。排查“挡住应用”“点击穿透”“横屏错位”时，先看窗口和坐标转换，再看单键绘制。相关约束见[键盘窗口](keyboard-windows.md)。

[KeyboardView](../android/src/com/shurufa/ime/KeyboardView.java) 是自绘 `View`。候选单元和键帽由 [onDraw](../android/src/com/shurufa/ime/KeyboardView.java) 等方法绘制，触摸由 [onTouchEvent](../android/src/com/shurufa/ime/KeyboardView.java) 分发。检查范围包括以下三层。

| 层次 | 数据与职责 | 修改时要保持一致 |
| --- | --- | --- |
| 逻辑版型 | [KeyboardLayout](../android/src/com/shurufa/ime/KeyboardLayout.java#L17) 的逻辑宽度为 1080，每行高 100 单位。矩形包含左上边，不含右下边 | 键位 ID、可见范围、符号绑定、边界命中、旧配置迁移 |
| 屏幕几何 | `KeyboardSize`、`KeyboardDock`、`KeyboardSplit` 将版型放到实际窗口中 | 停靠、悬浮、横屏分体、留白和可触范围。逻辑单位和屏幕像素需转换 |
| 手势与反馈 | `KeyboardView` 处理点按、长按、滑动和面板切换。`TouchModel`、`TouchCalibration` 和监听器的 `keyPrior()` 参与触点判定 | 可视位置、触摸命中、声音与振动、按下态、抬手动作以及辅助功能语义 |

### 从一次触摸到候选更新

```mermaid
flowchart TB
    Touch["触摸与手势"] --> View["KeyboardView"]
    View -->|Listener| Target{"当前监听器"}
    Target -->|正式输入| Service["ShurufaIME"]
    Target -->|版型试打| Trial["KeyboardTrial"]
    Service --> Query["查询与重排"]
    Query --> Row["CandidateRow"]
    Row -->|文字和提示| View
    Row -->|动作和原始下标| Service
    Service -->|确认写入| IC["InputConnection"]
    Trial --> Sim["TrialTyping"]
    Sim -->|笔画、五笔和手写| Row
    Sim -->|拼音和其他输入| View
    Sim --> Local["页面内的 TrialText"]
```

`Listener` 用 `onKey(code)` 和 `onTool(tool)` 传达按键和工具动作，`onCandidate(index)` 和 `onClip(index)` 使用显示下标，`onStrokes` 传递笔迹。光标移动、删除预览和下一键先验各有回调。界面拥有当前手势、滚动、按下态和候选可见性。正式输入的编码、已选段、编辑器身份和提交队列由服务持有。

**显示下标和引擎下标可能不同。** [CandidateRow](../android/src/com/shurufa/ime/CandidateRow.java) 在插入英文、表情、字面符号和快捷项时同步更新提示与点击位置。`ShurufaIME.onCandidate` 校验当前输入框和查询状态，按操作类型提交。原始词条保留各自的消费长度，同名候选也能对应不同分段。

| 交互时刻 | 现有防护 | 调试入口 |
| --- | --- | --- |
| 下一批结果未返回 | 可以短暂保留旧候选的视觉内容，`holding` 期间拦截候选点击。安全字段清空候选 | [KeyboardView.setState](../android/src/com/shurufa/ime/KeyboardView.java) |
| 手指按住时发生重排 | 记录按下时绘制的文字、提示和编码。抬手重新匹配，找不到就取消 | [KeyboardMotion.Press](../android/src/com/shurufa/ime/KeyboardMotion.java#L49) · [抬手处理](../android/src/com/shurufa/ime/KeyboardView.java) |
| 展开候选继续浏览 | 展开页绑定当前输入框、请求、视图、模式和原始串，限制迟到结果扰动浏览 | [MorePage](../android/src/com/shurufa/ime/ShurufaIME.java) |
| 按空格确认 | 可能直接选择已显示的英文或引擎候选，也可能冻结编码后交给工作线程 | [空格分支](../android/src/com/shurufa/ime/ShurufaIME.java) · [混输时序回归](../android/jvmtest/audit/RuntimeTests.java) |

改动候选来源时，要同时检查显示拼接、点击反查、空格确认、部分选词、上屏后的学习和撤销。只验证截图无法覆盖这些行为。

## Android 设置与编辑器

### 页面从哪里进入

[SettingsActivity](../android/src/com/shurufa/ime/SettingsActivity.java#L144) 是启动入口，首次配置按需转到 [OnboardingActivity](../android/src/com/shurufa/ime/OnboardingActivity.java)。设置采用 Java 动态构建 Android View，通用字号、间距、颜色和控件由 [PreludeUi](../android/src/com/shurufa/ime/PreludeUi.java) 提供。`I18n` 和 [ui.tsv](../android/i18n/ui.tsv) 负责文案。界面语言与正在使用的输入语言分别设置。

| 一级页面 | 下级页面或操作 | 状态与实现 |
| --- | --- | --- |
| 设置 | 真实输入框、常用开关、剪贴板、应用更新和反馈 | `buildSettings`、`buildQuick`、`buildAbout` |
| 输入法 | 语言列表 → 方案 → 方案设置，另有切换列表、版型编辑 | `language`、`subMode`、`switching` 和 [InputChoices](../android/src/com/shurufa/ime/InputChoices.java) |
| 输入记录 | 解锁、记录列表、审阅、迁移 | `recordsUnlocked` 控制可见性。[ReviewPage](../android/src/com/shurufa/ime/ReviewPage.java) 与 [RecordTransferUi](../android/src/com/shurufa/ime/RecordTransferUi.java) 负责具体内容 |
| 外观 | 方案列表 → 方案编辑 → 键盘预览 | `lookEdit` 指向编辑中的方案。[LookPicker](../android/src/com/shurufa/ime/LookPicker.java#L20) 用示例候选和空操作监听器创建外观预览 |
| 预测引擎 | 分语言设置、中文资源、兴趣词库、跳转审阅 | [PredictionSettings](../android/src/com/shurufa/ime/PredictionSettings.java)、`chineseResources`、`reviewReturn` 和 [InterestActivity](../android/src/com/shurufa/ime/InterestActivity.java) |

[showTab](../android/src/com/shurufa/ime/SettingsActivity.java#L964) 会重建顶栏、标签栏和页面内容，并按参数恢复滚动位置。[返回逻辑与状态保存](../android/src/com/shurufa/ime/SettingsActivity.java#L275)通过页面字段重建路径，例如从预测引擎进入审阅后返回原来的语言和位置。`InputChoices.REVISION` 等偏好变化也能触发重建。新增子页需要考虑返回路径、旋转恢复、异步回调时页面是否仍在、输入焦点是否应保留。

记录页有独立的可见性约束。进入该页设置 `FLAG_SECURE`，离开时清理敏感视图。[onPause](../android/src/com/shurufa/ime/SettingsActivity.java#L340) 会锁定迁移界面、收起敏感弹窗，在没有等待认证结果时重新锁定记录。保存导航路径时不能把“已解锁”一起恢复。

### 版型修改何时才生效

[KeyboardSizeActivity](../android/src/com/shurufa/ime/KeyboardSizeActivity.java) 按输入方案维护 [KeyboardDrafts](../android/src/com/shurufa/ime/KeyboardDrafts.java)。`KeyboardCanvas` 接收选择、拖动和缩放等操作，`KeyboardEdit` 计算布局修改，草稿保留撤销和重做记录。可用键、符号、工具栏、尺寸与可放置区域共同决定草稿能否保存。

[KeyboardTrial](../android/src/com/shurufa/ime/KeyboardTrial.java#L111) 复用正式键盘的触摸与候选绘制，在自己的单线程执行器上调用 [TrialTyping](../android/src/com/shurufa/ime/TrialTyping.java)。回调检查序号和页面关闭状态，更新 [TrialText](../android/src/com/shurufa/ime/TrialText.java)。这个文本控件带模拟光标，不会调起第二个输入法。例如[英文试打](../android/src/com/shurufa/ime/TrialTyping.java#L190)单独打开词典，不挂载用户历史。[KeyboardGuide](../android/src/com/shurufa/ime/KeyboardGuide.java) 也使用了这条路径。

[保存入口](../android/src/com/shurufa/ime/KeyboardSizeActivity.java#L298)区分四种用途。

- 练习任务只返回完成结果，丢弃练习版型。
- 横屏分体编辑通过 `KeyboardSplit.save` 写入分体配置。
- 首次引导把草稿快照交还引导页，由引导流程决定何时应用。
- 常规编辑先检查缺失键、尺寸与可用空间，再通过 `drafts.save` 保存。返回时还要处理工具面板、试打模式和未保存的草稿。

复现版型问题时，先用[布局说明](keyboard-layouts.md)和编辑器定位逻辑几何，再到真实输入框验证系统窗口、输入连接和候选提交。

## 桌面与 iOS

### Linux 有两条界面路径

**系统输入和候选窗**。默认由 [prelude-global](../platforms/linux/global/main.cpp) 接入桌面。原生 Wayland、XIM、GNOME 与直连客户端共用 [Ribbon](../platforms/linux/desktop/ribbon.cpp) 和[本地输入服务](architecture.md#linux-桌面和终端如何共享服务)。GTK 3 直连和兼容插件使用同一个[分数缩放图层](../platforms/linux/desktop/client/gtk3_layer.cpp)，与原生面板共用像素密度计算和缓冲区。支持 Wayland 文本输入的沙盒程序由宿主显示候选，无需加载宿主插件。

可选的 [prelude-service](../platforms/linux/desktop/service.cpp) 内嵌 Fcitx 5 核心，复用 [fcitx5.cpp](../platforms/linux/fcitx5.cpp)。单独安装的 Fcitx 5 和 IBus 插件由各自框架管理候选与切换。

**设置与试打**。[main.cpp](../platforms/linux/desktop/main.cpp) 加载 Qt Quick [Main.qml](../platforms/linux/desktop/Main.qml)。`section` 控制试打、语言、外观、系统、预测、资源、记录、工具、指南、手写十个页面。`appModel` 连接 C++ 对象，职责如下。

| 对象 | 对外职责 |
| --- | --- |
| [Controller](../platforms/linux/desktop/controller.cpp) | 暴露选项、翻译、保存与通知，协调试打和系统重载。部分 Linux 选项使用 `prelude/desktop.json`，共享选项经 `prelude_option` 等写入用户目录 |
| [Trial](../platforms/linux/desktop/trial.cpp) | 将键盘事件送入独立会话并暴露试打视图。单纯调整外观时应保留正在输入的组合 |
| [Library](../platforms/linux/desktop/library.cpp) | 从公共快照读取资源、个人记录和词条，通过 `prelude_command` 执行管理操作，通过子进程执行下载 |
| [独立服务接入](../platforms/linux/desktop/session_integration.cpp) 与[兼容接入](../platforms/linux/desktop/integration.cpp) | 查询实际输入通道和登录状态。独立版调用 `prelude-session` 选择、检查或恢复输入法 |
| [RibbonView](../platforms/linux/desktop/ribbon_view.cpp) | 把候选栏绘制接入设置预览 |

Linux 两套配置在 [Profile](../platforms/src/profile.rs#L51) 汇合。隐私标志取限制更严的一侧，旧的五笔默认值受共享配置 `managed` 条件控制。诊断设置显示值与输入进程行为不一致时，检查两个文件、配置刷新、试打会话和正式会话。

### Windows 和 Apple

| 平台 | 事件如何走到界面 | 需维持的约束 |
| --- | --- | --- |
| Windows | [TSF 服务](../platforms/windows/service.cpp)处理预询问和编辑会话，[panel.cpp](../platforms/windows/panel.cpp) 与 [card.cpp](../platforms/windows/card.cpp) 展示候选。[settings.cpp](../platforms/windows/settings.cpp) 单独实现 Win32 设置和试打 | 预询问不消费按键。编辑会话要核对上下文和候选版本，确认交付后才回执 |
| macOS | [main.m](../platforms/apple/macOS/main.m)按启动参数进入 IMK 服务或设置进程。[PREController](../platforms/apple/macOS/PREController.m) 连接客户端、组合文本和 [PREPanel](../platforms/apple/macOS/PREPanel.m)，[PRESettings](../platforms/apple/macOS/PRESettings.m) 提供 AppKit 设置 | 保持 marked text、光标范围、候选窗与面板内预编辑策略一致 |
| iOS | [Keyboard.m](../platforms/apple/iOS/Keyboard.m#L139) 创建会话时同时启用 `PRE_TOUCH` 和 `PRE_LIGHT`。英文建议另用串行队列和会话。宿主与扩展通过可用的 [App Group 目录](../platforms/apple/Shared/PREStorage.h)共享设置和资源 | 选择英文建议前重查文档上下文和请求代次，避免在光标变化后替换旧前缀。无共享目录时外观可由扩展本地管理 |

Apple 两端共用 [PREInput.m](../platforms/apple/Shared/PREInput.m)。它把借用的 `PreludeView` 复制为 `PREState`，把光标转为宿主使用的字符串位置，并区分事件成功后的提交与普通界面刷新。桌面数字键用于选词，触屏会话保留九键模式，不能把桌面菜单的位置直接当作模式编号。

## 跨端外观和文案

[外观目录 catalog.json](../platforms/linux/desktop/theme/catalog.json) 是共享样式与强调色的源头。[appearance.py](../platforms/appearance.py) 生成 [C 颜色表](../engine/include/prelude_colors.h) 和 Android [EditionLooks](../android/src/com/shurufa/ime/EditionLooks.java)。Linux 构建也会读取目录。Android 另有五种原有键形，第一辑四种和第二辑八种由不同材料类处理。iOS 保留原生样式和第二辑。**不同端的样式下标不能直接互抄。** 外观与逻辑版型分开保存，切换明暗或配色不应改变按键布局和当前输入。

Android 使用 [android/i18n/ui.tsv](../android/i18n/ui.tsv)，桌面使用 [platforms/src/ui.tsv](../platforms/src/ui.tsv)。改变界面语言时需要检查长文案、选项顺序、预编辑是否保留。现有界面示例见[外观与各平台预览](keyboard-appearance.md)。

<a id="checks"></a>

## 如何验证界面修改

| 改动 | 可自动验证 | 仍要在真实环境核对 |
| --- | --- | --- |
| Android 手势、版型、候选 | [JVM 审计](../android/jvmtest/audit/run.sh)覆盖大量几何、选择和编辑逻辑。其服务测试替换了 [KeyboardView](../android/jvmtest/audit/stubs/com/shurufa/ime/KeyboardView.java) | [设备测试](../android/devicetest/)配合真实应用，覆盖横竖屏、悬浮、按住重排、切框、读屏和导航栏区域 |
| 设置路由与编辑器 | 草稿序列化、撤销、保存分支和试打用例 | 修改后取消、返回、旋转、进后台后锁定、语言切换、下载途中离开、首次引导恢复 |
| Linux 设置、翻译和外观 | `python3 -B platforms/appearance.py --check`、`python3 -B platforms/tests/check-labels.py`、[desktop-ui.cpp](../platforms/tests/desktop-ui.cpp#L106) 用真实 QML 跑多语言和窗口尺寸 | 不同缩放比例、输入框光标定位、桌面合成器及客户端实际候选窗 |
| 原生会话与适配 | [session.cpp](../platforms/tests/session.cpp) 检查 ABI 和会话，[features.cpp](../platforms/tests/features.cpp) 检查桌面功能 | TSF、IMK、iOS 扩展分别验证焦点、预编辑范围、重复提交和失败回执 |

[桌面验证记录](desktop-validation.md)列出了系统前端与设置界面的测试范围。
