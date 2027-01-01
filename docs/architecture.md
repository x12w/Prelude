# 闻弦的系统架构

本文介绍 Android 0.2.23 Beta 及桌面、iOS 预览版的输入链路。各端如何共用解码资源、原生设置和试打模块，见[跨端公共逻辑与平台边界](shared-architecture.md)。

[键位、样式和预测文件](extensions.md) · [资源切换与各端技术选型](runtime-architecture.md) · [重构前的界面架构](frontend-architecture.md)

## 一分钟理解项目

闻弦有**两条产品输入链路**。Android 由 Java 管理输入会话、句子模型、重排与提交。Linux、Windows、macOS 和 iOS 经 C 接口使用 Rust 原生输入会话。两边共用[中文解码库](../engine/decoder/src/lib.rs)，Android 通过 JNI 调用，纯 SDK 构建提供 Java 兼容实现。排查输入差异时，先确认实际后端、输入方案和打包的资源。具体边界与测量方法见[解码器统一评估](decoder-unification.md)。

```mermaid
flowchart TB
    Source["训练与词源<br/>training / data / prediction / android/models"]
    Source --> Stage["Android 资源清单<br/>stage-assets.sh"]
    Source --> Prepare["原生资源转换<br/>platforms/prepare.py"]
    Stage --> Java["Android 会话与本地模型<br/>Engine / EnglishEngine / LanguageEngine"]
    Java --> Backend["DecoderBackend<br/>整词、拼写和学习接口"]
    Backend --> JNI["RustDecoder / JNI"]
    JNI --> Shared["整词搜索、排序与学习规则<br/>engine/decoder"]
    Backend -.纯 SDK 构建.-> Compat["JavaWords / JavaSpelling / JavaLearning"]
    Native --> Shared
    Updates["Android 词库、长句模型与签名更新"] --> Delivery["PredictionDelivery<br/>等待组合和提交队列完成"]
    Delivery --> Java
    Prepare --> Runtime["PredictionRuntime<br/>发布完整快照"]
    Selection["桌面或 iOS 选择的本地资源包"] --> Runtime
    Runtime --> Native["Rust 原生输入会话<br/>engine/src/native"]
    Java <--> IME["ShurufaIME<br/>输入状态与提交队列"]
    IME <--> Editor["Android 键盘与宿主编辑器"]
    Native <--> ABI["prelude.h<br/>会话与视图快照"]
    Platform["platforms/src<br/>配置、词包与个性化"] --> Native
    ABI <--> Host["Linux / Windows / macOS / iOS<br/>系统适配与界面"]
```

图中上半部是构建时的数据流，下半部是设备上的调用关系。普通打字在本地完成。下载资源、提交反馈和安装应用更新各有入口，均不在逐键查询的请求路径上。

| 想了解什么 | 建议从这里开始 |
| --- | --- |
| 共享搜索、候选排序和学习 | [后端入口](../android/src/com/shurufa/ime/DecoderBackend.java) → [Android 适配器](../android/src/com/shurufa/ime/RustDecoder.java) → [JNI](../android/decoder/src/lib.rs) → [公共库](../engine/decoder/src/lib.rs) ← [原生解码](../engine/src/native/decode.rs) |
| Android 服务、设置和资源加载 | [Manifest](../android/AndroidManifest.xml) → [ShurufaIME](../android/src/com/shurufa/ime/ShurufaIME.java) → [Engine](../android/src/com/shurufa/ime/Engine.java) |
| 桌面与 iOS 的候选、翻页和选择 | [prelude.h](../engine/include/prelude.h) → [FFI](../engine/src/native/ffi.rs) → [Session](../engine/src/native/session.rs) → [解码器](../engine/src/native/decode.rs) |
| 原生应用的设置、个性化和更新 | [prelude_platform.h](../engine/include/prelude_platform.h) → [平台库](../platforms/src/lib.rs) → [Profile](../platforms/src/profile.rs) 与 [命令实现](../platforms/src/commands.rs) |
| 训练、包内容及兼容性 | [training](../training/) · [prediction](../prediction/) · [内置数据格式](builtin-data-formats.md) · [词包格式](word-pack-format.md) |
| 试打、质量评测和发布验证 | [Android JVM 回归](../android/jvmtest/audit/run.sh) · [原生测试](../platforms/tests/) · [对照评测](../benchmark/README.md) · [桌面验证记录](desktop-validation.md) |

`engine/` 还保留了[命令行原型](../engine/src/engine.rs)及其[早期 FFI](../engine/src/ffi.rs)。产品原生会话的入口是 `engine/src/native/`。[平台专用 Cargo 清单](../platforms/core/Cargo.toml)把同一份 Rust 库源码编为 `rlib`，供 [platforms](../platforms/Cargo.toml) 链接。原型的可选 `tract` 后端、`cloud` 接口和 [benchmark 里的对照引擎](../benchmark/adapters/)均不能用来判断正式键盘运行了哪些组件。

## Android 怎样完成一次输入

[ShurufaIME](../android/src/com/shurufa/ime/ShurufaIME.java) 继承 `InputMethodService`。系统可以让服务长时间存活，也可以在同一个服务中连续切换编辑器。理解这里的关键是分清对象的寿命。

| 作用范围 | 持有者和典型状态 | 更新时机 |
| --- | --- | --- |
| 进程 | `shared`、英语引擎、[LocalRecords](../android/src/com/shurufa/ime/LocalRecords.java)、静态单线程 `worker` | [ResourcePlan](../android/src/com/shurufa/ime/ShurufaIME.java) 根据启用的方案安排加载和释放。中文引擎也保存可变上下文和分段状态 |
| 当前输入框 | `ShurufaIME` 的 `session`、编辑器引用、字段限制、学习许可、撤销记录 | [进入输入框](../android/src/com/shurufa/ime/ShurufaIME.java)时重置，结束时使旧任务失效并请求保存 |
| 当前组合 | 原始编码 `input`、光标 `cur`、已选前缀 `pendingLocal`、候选对应的 `candsFor` | 输入、撤销、切换方案、完成或取消组词 |
| 一次异步计算或提交 | `querySeq`、`languageEpoch`、`learningEpoch`、`Out` | 分别防止旧查询、旧语言和旧学习许可生效。待提交的编辑操作还需保持先后顺序 |

以全拼输入 `nihao` 为例，组合期间看到的拼音和已经写入应用的文字属于不同状态。

1. `KeyboardView` 把按键交给服务。主线程检查目标输入框和当前方案，更新原始串。[update](../android/src/com/shurufa/ime/ShurufaIME.java) 给查询编号，把耗时解码交给 `worker`。
2. `Engine.query` 返回首批候选。可用时再做重排。主线程核对查询编号、编码和结果有效性，[刷新候选条](../android/src/com/shurufa/ime/ShurufaIME.java)。快捷短语、英文、表情和符号可能改变显示顺序。
3. [分段选择](../android/src/com/shurufa/ime/ShurufaIME.java)只消费一部分编码时，保存前缀，对剩余部分重新查询。例如先选「你」，再选「好」。此时退格可以撤销前一次分段选择。
4. 选择完整候选或按空格确认后，服务通过 `InputConnection` 写入目标编辑器。结果未就绪时，[freezeCommit](../android/src/com/shurufa/ime/ShurufaIME.java) 固定当时的编码并腾出下一段输入。[outQ](../android/src/com/shurufa/ime/ShurufaIME.java) 让这类异步提交及其后续操作按序执行。直通字符等另有直接编辑路径。中英文混输时，[MixedCandidates](../android/src/com/shurufa/ime/MixedCandidates.java) 统一候选栏和排队确认的英文整词优先级。[CandidateRow](../android/src/com/shurufa/ime/CandidateRow.java) 统一文字、提示、插入项和原始候选下标。
5. 提交和学习分开判断。服务要核对[当前编辑器](../android/src/com/shurufa/ime/ShurufaIME.java)、写入结果和学习许可，再决定后续记录与撤销。[CommitTrail](../android/src/com/shurufa/ime/CommitTrail.java) 跟踪已提交的编辑。学习记录先进入本机模型，后续另行保存。

这里有两种不同的时序要求。**过期候选可以丢弃，已确认的文字需要有序交付给原输入框**。切换输入框后不得把旧提交送到新目标。[RuntimeTests](../android/jvmtest/audit/RuntimeTests.java) 现在覆盖空格、句号、切换键盘、表情和回车的两种时序。

### 同一服务下的其他输入方式

| 输入方式 | 实现与差异 |
| --- | --- |
| 中文编码 | 全拼、九键进入中文查询。[CodeKeys](../android/src/com/shurufa/ime/CodeKeys.java) 处理双拼和注音等编码转换。五笔和笔画分别查 `WubiTable`、`StrokeTable` |
| 英文 | [EnglishEngine](../android/src/com/shurufa/ime/EnglishEngine.java) 提供建议。[EnglishEdit](../android/src/com/shurufa/ime/EnglishEdit.java) 处理已输入前缀。中文拼音下插入英文候选还有独立分支 |
| 下载语言 | [LanguageProfile](../android/src/com/shurufa/ime/LanguageProfile.java) 描述语言资源，[LanguageSession](../android/src/com/shurufa/ime/LanguageSession.java) 管理组合状态，`LanguageEngine` 负责预测。[语言包格式](language-packs.md)约束布局、词表和权重 |
| 手写和语音 | [HwCnn](../android/src/com/shurufa/ime/HwCnn.java) 与 [Handwriting](../android/src/com/shurufa/ime/Handwriting.java) 处理笔迹。[VoiceInput](../android/src/com/shurufa/ime/VoiceInput.java) 协调录音与离线识别。返回结果仍需核对输入目标 |

## Rust 原生会话与系统适配

[引擎宿主](../engine/src/native/host.rs)集中管理共享资源与会话创建。C ABI 和[独立输入服务](portability.md#接入新的编辑器)都从同一个会话读取候选快照。前者由系统适配层持有，后者为每个连接分配会话。Linux 虚拟终端可直接嵌入引擎，图形直连客户端只带显示、按键和协议所需代码。[Android 解码器](decoder-unification.md)通过 JNI 复用公共库。

[PredictionRuntime](../engine/src/native/runtime.rs) 分开管理常驻的宿主服务和可更换的[中文模型与词表快照](../engine/src/native/data.rs)。一次组合只使用一个快照，加载失败时保留上一版。[prelude_load_user](../platforms/src/lib.rs) 在其上接入用户目录、英文更新与退出策略，桌面还注入 `Profile`。每个输入上下文拥有独立的 [Session](../engine/src/native/session.rs)，由一个线程操作。会话管理模式、原始串、已选段、分页、高亮、待交付文字和版本号。窗口、光标坐标、焦点与系统写入仍由平台负责。

```mermaid
sequenceDiagram
    participant U as 系统适配层
    participant S as 原生会话
    participant E as 宿主编辑器
    U->>S: 更新隐私与配置，按许可提供上文
    opt 系统预询问
        U->>S: prelude_test 不改变会话
    end
    U->>S: prelude_key 或 prelude_choose
    S-->>U: 事件是否成功
    U->>S: prelude_view
    S-->>U: revision、preedit、候选、commit
    opt 本次操作成功且有提交
        U->>E: 交付一次 commit
        opt 已交付且允许桌面学习
            U->>S: prelude_acknowledge 对应版本
        end
    end
    U->>E: 按显示策略更新或结束预编辑
```

读取 [C 接口约定](../engine/include/prelude.h)时有四个容易出错的地方。

- **预编辑与提交**。`preedit` 是可以继续修改的草稿。开启 `prelude_panel_preedit` 后，草稿和光标只在面板里显示。普通重绘、配置刷新和异步收集均不能重复投递 `commit`。
- **快照寿命**。`PreludeView` 里的 UTF-8 字符串借自会话，有效期到下次修改为止。跨回调保存需要复制。光标按 Unicode 标量计数，宿主若使用 UTF-16 需要转换。平台命令返回的自有字符串另按 `prelude_free_text` 释放。
- **候选身份**。点击时带上绘制时的 `revision` 和**页内**下标。[choose](../engine/src/native/session.rs) 检查版本及范围。数字选词、翻页、切换输入方案或焦点变化后，旧按钮不能据新列表执行选择。
- **异步范围**。Linux 的 [Fcitx 5](../platforms/linux/fcitx5.cpp#L234) 和 [IBus](../platforms/linux/ibus.cpp#L145) 可监听文件描述符。部分拼音编辑先显示草稿，[后台计算](../engine/src/native/background.rs)完成后在输入线程收集并重绘。确认操作仍可能等待结果。销毁会话前要移除监听。其他前端不能假设有这套事件循环。

### Linux 桌面和终端如何共享服务

Linux 默认的[独立服务](portability.md#不经过-fcitx-的全桌面输入)把启动、显示和输入分开。桌面和终端可以按任意顺序启动。以套接字为单位，只有取得租约的进程加载字典和模型。同一用户的各个输入框共享资源。Fcitx 5、IBus 和内嵌 Fcitx 的兼容运行时按需单独构建。

| 模块 | 负责的状态和行为 |
| --- | --- |
| [prelude-session](../platforms/linux/direct/prelude-session.in) | 根据登录环境选择原生协议和工具包，维护个人登录项与 KWin 的键盘选择。系统登录脚本、图形设置与 CLI 共用此入口。 |
| [prelude-global](../platforms/linux/global/main.cpp) | Wayland、XIM 与 GNOME 焦点、键盘、弹窗和系统明暗色。可选的 X11 连接中断时继续处理 Wayland。通过[独立控制套接字](../platforms/src/local/global.rs)报告状态和退出，不拥有终端生命周期。 |
| [输入客户端](../platforms/linux/direct/client.cpp) | 图形事件转换和[候选栏](../platforms/linux/desktop/ribbon.cpp)绘制。Qt 5/6、GTK 3/4 只适配各自的事件、坐标与文本投递。 |
| [prelude-local serve](../platforms/src/local/socket.rs) | 连接租约、同用户校验、协议协商和每个连接的输入会话。通过[协议 v2](../platforms/src/local/protocol.rs)加入桌面的编辑器仅共享输入方式、标点和系统明暗色。 |
| [终端设置](../platforms/src/local/terminal/config.rs) | 用[设置接口](../platforms/src/local/settings.rs)读写共享配置。终端专用预设存入 `tui.json`，无需让桌面解释字符边框或 ANSI 颜色。 |
| [TUI](../platforms/src/local/terminal.rs) | 子进程 PTY、按键流、终端能力与样式。复用服务，保留自己的草稿、模式、隐私开关和颜色选择。 |

输入会话在干净的编辑边界跟随桌面切换。有未处理草稿、候选或菜单时保留当前版本。Qt 在旧窗口仍处于活动状态时可能请求提交，客户端在焦点即将变化时先撤销草稿。切换焦点不会把未确认的候选写入另一个程序。服务重启时可重新连接，无法确定是否已投递的按键不会自动重放。

### 隐私和持久状态

| 边界 | Android | 原生桌面和 iOS |
| --- | --- | --- |
| 输入限制 | [字段初始化](../android/src/com/shurufa/ime/ShurufaIME.java)区分密码、禁止个性化及用户隐私设置。密码走受限按键路径，禁学场景仍可有本地转换 | `PRE_PRIVATE` 保留转换，`PRE_SECURE` 让事件直通。重置或隐私级别变化会清掉组合和上下文。上文、粘贴、英文替换各有额外条件 |
| 本地记录 | 偏好由 `SharedPreferences` 管理。中文 [UserModel](../android/src/com/shurufa/ime/UserModel.java)、英文、输入习惯、剪贴板分别保存。[记录迁移](record-transfer.md)有单独入口 | 桌面 [preferences](../platforms/src/preferences.rs) 管理 `desktop-v1.json`，[personal](../platforms/src/personal.rs) 管理短语和可选的选择计数。[composition](../platforms/src/composition.rs) 保存切换、关闭、退格策略 |
| 试打和跨进程 | 设置页真实输入框与版型编辑器内的模拟试打路径不同，见[前端架构](frontend-architecture.md) | 桌面 `PRE_TRIAL` 隔离试打学习。iOS 键盘扩展与宿主通过 [PREStorage](../platforms/apple/Shared/PREStorage.h) 定位目录，外观使用 [appearance-v1.json](../platforms/src/touch.rs)，不加载桌面 `Profile` |

调整开关时，要分别检查是否读取上文、是否使用已有个人数据、能否新增记录、是否可提供剪贴板或自动填充。一个“开启预测”的布尔值无法描述这些权限。Android 还需处理查询开始之后用户撤销学习权限的情况。

## 数据怎样到达键盘

1. **生产与校验**。[training](../training/) 生成词表、统计表和模型。`data/` 是本地准备的构建输入，未纳入版本库。[prediction](../prediction/) 和 [android/models](../android/models/) 存放随版本交付的资源与[校验清单](../android/models/prediction.sha256)。部分表通过词典行号关联，替换词典要连同依赖表核验。具体见[格式说明](builtin-data-formats.md)。
2. **Android 打包**。[stage-assets.sh](../android/stage-assets.sh) 按清单收集词典、预测模型、界面语言和兴趣词库目录等。服务按输入方案加载资源，部分模型由 [Neural](../android/src/com/shurufa/ime/Neural.java) 调用 ONNX Runtime。资源进入 APK 与模型在内存中启用是两个步骤。
3. **桌面与 iOS 打包**。[prepare.py](../platforms/prepare.py) 将数据转换为 `pinyin.bin`、`links.tsv`、`sentence.bin` 等文件。[桌面 CMake](../platforms/CMakeLists.txt) 根据选项和本地文件选择 WX05 或轻量 WX01，`--utilities` 加入工具表与手写资源，生成的 `prediction.sha256` 只列出可独立更换的中文预测文件。[Apple 构建](../platforms/apple/prepare.py) 为 iOS 加入九键资源，常规包用 `--phone`，符合条件时加入拼写模型。
4. **加载与降级**。原生会话依赖基础字模型、拼音索引、词语关联表和五笔表。对话表或领域表不可用时可继续加载。符合加载条件的 `words.bin`、`spelling.bin` 如果存在但格式损坏，错误会向上传播。排查“能启动但缺少某类候选”时也要核对包内文件和构建选项。

### 运行时更新与服务边界

- Android 由 [PredictionJob](../android/src/com/shurufa/ime/PredictionJob.java) 和 [PredictionUpdates](../android/src/com/shurufa/ime/PredictionUpdates.java) 协调后台维护。词包和模型走各自的校验、存储及启用流程。[PredictionDelivery](../android/src/com/shurufa/ime/PredictionDelivery.java) 在主线程核对引擎身份和编辑状态，普通更新等待组合、已选段和提交队列空闲，再经解码队列应用。紧急撤销只处理受影响的资源。详细策略见[预测更新](prediction-updates.md)。
- [语言包](language-packs.md)、[兴趣词库](interest-dictionaries.md)、[应用安装包](../android/src/com/shurufa/ime/AppUpdate.java)和[用户反馈](../android/src/com/shurufa/ime/Feedback.java)有各自入口。反馈先进入本机待发队列，再尝试发送。本文只描述客户端与外部服务的交互。
- 原生端由设置工具或宿主应用发起下载，平台库处理资源校验和本地存储。本地导入的中文资源由[安装器](../platforms/src/predictions.rs)核对清单和格式，再原子发布选择标记。[原生宿主](../platforms/src/prediction_host.rs)负责加载，桌面会话在组合边界观察变更，iOS 在键盘两次展示之间切换。入口见 [prelude-settings](../platforms/src/main.rs)、[词包管理](../platforms/src/bundles.rs)及 [Apple 更新适配](../platforms/apple/Shared/PREUpdate.m)。

## 修改前先确定验证范围

| 改动 | 先做什么 | 还要覆盖什么 |
| --- | --- | --- |
| 解码、简拼、候选重排 | 在两条产品链路回放相同编码和上下文，注明各端资源版本 | 比较前几名、消费的编码、分段退格和最终上屏。可参考[对话回放](initials-ranking-2026-12-26.md) |
| 会话、异步提交、学习 | 跑 Android JVM 审计与 Rust 会话测试 | 加入迟到结果、切换编辑器、隐私变化、写入失败。见[提交队列测试](../android/jvmtest/audit/CommitQueueTests.java) |
| 版型、候选面板、设置 | 按[前端验证表](frontend-architecture.md#checks)选对应测试 | 区分模拟编辑器、真实 View、平台框架和实机 |
| 模型、资源格式、共享数据 | 重建 Android、完整桌面、轻量桌面和触屏包 | 比较增量和全新构建，检查缺件、损坏、老版本兼容及实际加载 |

历史草案记录了早期技术选型。判断某项能力是否已交付，应从对应平台的入口、构建清单和回归结果交叉确认。
