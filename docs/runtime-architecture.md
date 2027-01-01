# 输入法的资源切换与各端架构

键盘排布、界面样式、公共预测文件和个人学习记录各有独立的生效范围。恢复中文模型不会清空学习记录，停用键盘样式也不会撤销键位。操作入口、示例和文件限制见[扩展指南](extensions.md)，各端的复用关系见[跨端公共逻辑与平台边界](shared-architecture.md)。

## 从设置里更换资源

| 平台 | 去哪里 | 可以更换什么 | 何时生效 |
| --- | --- | --- | --- |
| Android | 首页或中文预测页 → 词库与模型 | 「我的词库」导入扩展词库，可选跟踪原文件。「长句模型」选择 WX01 格式的 `sentence.bin`，最大 6 MiB。「整词索引」支持 PXT1、PXT2，最大 12 MiB | 普通更新等待当前组合、已选段和提交队列完成。引擎尚未创建时，下次加载读取已保存版本 |
| Linux、Windows、macOS | 预测引擎 → 通用设置 → 中文预测资源，或打开资源页的「预测模型」 | 用「单项替换」切换一个模型或词库，也可选择含 `prediction.sha256` 的完整目录 | 开始新组合时检查选择标记，后台完成加载后，下一次新组合使用新版本 |
| iOS | 宿主应用 → 资源 → 单项替换或导入手机资源包 | 选择一个兼容文件，或包含九键文件的手机版目录。宿主和扩展须能访问同一 App Group | 先收起键盘，让正在进行的查询完成，再打开键盘。共享目录不可用时继续用内置资源 |

只导入可信来源的文件。摘要可以检测内容变化，无法证明发布者身份。选择文件夹后，程序将需要的内容复制到自己的目录，移走原文件夹不影响已安装的版本。Android 只有明确选择「导入并跟踪」的词库才会再次读取原文件。神经重排模型沿用带签名、版本和兼容检查的[预测更新](prediction-updates.md)流程，文件选择器只接受规定的数据格式。

安装失败时，先保留原资源，检查格式、空间和读取权限。想撤销单项时，在同一页点「恢复此项」。整包导入和恢复内置中文资源会清除所有单项选择。若已安装的文件后来损坏，正在运行的桌面引擎继续使用最后能读的快照，重新启动时可回退到内置版本。桌面菜单显示已选择的资源，不能用来判断另一进程中尚未结束的组合用了哪一版。

## 制作与验证离线资源包

从完整仓库根目录运行以下命令。需要本地已有配套训练产物，构建输入和许可说明见[原生端构建指南](native-input.md#从源码构建)。每种配置用单独的输出目录。

```sh
out="$(mktemp -d)"
python3 -B platforms/prepare.py "$out/light" --data data --utilities
python3 -B platforms/prepare.py "$out/desktop" --data data --utilities \
  --desktop data/desktop.bin --spelling data/spelling.bin
python3 -B platforms/prepare.py "$out/phone" --data data --phone --nine \
  --spelling data/spelling.bin
(cd "$out/desktop" && sha256sum --check prediction.sha256)
```

在提供 `prelude-settings` 的桌面环境中，以下命令会更改当前用户的选择。Linux 做隔离试验时可以先设置 `export XDG_DATA_HOME="$out/profile"`。使用同一用户目录启动的输入法才能观察到变更。

```sh
prelude-settings prediction status
prelude-settings prediction install "$out/desktop"
prelude-settings prediction status
prelude-settings prediction restore
```

`status` 重新核对清单和文件。只有内置资源时输出 `prediction bundled`，仅整包替换时输出清单的 SHA-256，另有单项选择时返回由基础包和各项摘要确定的组合标识。若文件失配，命令以非零状态结束，仍可执行 `restore`。语言包、兴趣词库、个人短语和键盘外观继续使用各自的管理入口。

[资源表](../platforms/src/prediction-files.tsv)按行定义文件名、功能组、桌面及手机版单文件上限，单位为 MiB。构建、打包和安装共用同一顺序。清单是 ASCII 文本，每行依次为小写 SHA-256、两个空格、文件名和 LF。只读取表内已知的普通文件，清单内容不参与路径拼接。

- 桌面最少包含 `pinyin.bin`、`sentence.bin`、`links.tsv`、`wubi.tsv`。可选的词语重排、首字母、对话和拼写等文件按选项生成。已声明却缺失、格式不兼容或摘要不匹配都会导致整组导入失败。
- iOS 还需要 `nine-initials.bin`、`nine-order.bin`。新版可配套提供短码补充表 `nine-short.bin` 和短句表 `nine-phrases.bin`，后者还依赖同一版词语模型的词表。旧包可省略这两项。它们和其余预测文件共用 42 MiB 的磁盘预算。
- 可选的整词索引 `exact-zh.bin` 单独限为 12 MiB。iOS 加载时先校验整个文件，之后只常驻索引、搭配参数和少量高频项，按需从文件读取词条。以上限制都按磁盘字节计算，峰值内存还需在设备上测量。格式和依赖见[内置数据格式](builtin-data-formats.md)。
- 轻量版 WX01 和增强版 WX05 支持切换。独立词表可通过「单项替换」导入。需要同时更换有依赖的文件时，先从匹配的源数据生成完整目录。不要直接改写已发布的内部文件。

## 什么在什么时候决定

| 决定时机 | 谁负责 | 可修改的范围 |
| --- | --- | --- |
| 构建与发行 | [prepare.py](../platforms/prepare.py)、[资源清单生成器](../platforms/prediction_files.py) | 生成可分发的数据文件，约束格式和体积。符号映射从同一份 TSV 生成 Android 表和原生辅助表 |
| 安装或恢复 | [原生安装器](../platforms/src/predictions.rs)、[Android 本地预测文件](../android/src/com/shurufa/ime/LocalPrediction.java) | 验证和保存用户选择。负责读写文件的代码不接管键盘状态 |
| 键盘显示与交互 | [Android 订阅](../android/src/com/shurufa/ime/KeyboardBinding.java)、[iOS 键位适配器](../platforms/apple/iOS/PRELayout.h)、[原生样式](../platforms/src/keyboard/mod.rs) | 结合当前输入方式、版型和明暗模式选择有效的键位和样式。按下和抬起属于同一个键 |
| 宿主启动 | [原生适配层](../platforms/src/prediction_host.rs)、[Android 中文加载器](../android/src/com/shurufa/ime/ChineseResources.java) | 优先加载已验证的本地版本。首次启动、未安装、无法读取时使用随包资源 |
| 新组合开始 | [PredictionRuntime](../engine/src/native/runtime.rs)、[PredictionDelivery](../android/src/com/shurufa/ime/PredictionDelivery.java) | 状态机决定切换边界，解码期间使用同一组数据。Android 的紧急撤销单独处理被撤销项 |
| 提交与保存 | [Session](../engine/src/native/session.rs)、[Android 记录管理](../android/src/com/shurufa/ime/LocalRecords.java) | 只有已获许可且成功交付的选择才可参与学习。保存成功才确认对应的记录版本 |

### 键盘扩展的边界

| 模块 | 接收 | 输出与责任 |
| --- | --- | --- |
| [Java 格式](../android/src/com/shurufa/ime/KeyboardExtension.java)与[Rust 格式](../platforms/src/keyboard/format.rs) | 最多 16 KiB 的 UTF-8 文档 | 检查键集合、宽度、色彩、对比度和版本，拒绝未知类型。两边共用[一致性样本](../extensions/cases.tsv) |
| [Android 目录](../android/src/com/shurufa/ime/KeyboardShelf.java)与[原生目录](../platforms/src/keyboard/mod.rs) | 已解析条目和用户选择 | 键位、样式各自保留 12 个条目。选中 ID 和文档合并校验并原子替换，避免选中已缺失的条目 |
| [键位覆盖](../android/src/com/shurufa/ime/KeyboardOverlay.java)与[iOS 行适配](../platforms/apple/iOS/PRELayout.h) | 原有键位、指定的置换和可选宽度 | 预览与实际键盘共用几何规则。键名、动作与触摸范围一起变化，未命中的输入方式和原始编辑稿保持原样 |
| [原生样式接口](../engine/include/prelude_style.h) | 浅色与深色语义色、圆角、边框 | 候选窗与客户端只需要渲染参数。Linux 直连模块通过独立的配色记录兼容原 8 字节协议，无需接触输入记录 |

Android 通过 `KeyboardDocuments` 读取示例和文档，由 `KeyboardExtensions` 在串行队列保存，主线程通知视图。按键按下到松开之间保持同一排布，未完成的拼写也继续使用原排布。预览、暂停和移除都复用同一个入口。原生端按文件身份缓存当前配色，iOS 在键盘再次显示时从 App Group 读取选择。桌面物理键盘的按键映射由系统保留。

### 原生进程和会话

设置进程先取得写入锁，把已校验的文件复制到 `predictions-v1` 下未使用的槽位，再严格加载。通过后在短暂的排他锁内原子替换 `active`。读取方持共享锁完成校验与解析，连续安装也不会在读取途中复用该目录。发布后才回收旧目录，清理只处理本功能创建的槽位和已知文件。

[选择与存储](../platforms/src/predictions/bindings.rs)管理基础包和每类文件各自的两个槽位，维护稳定的组件标识、格式和大小限制。设置界面通过 [`prelude_catalog`](../engine/include/prelude_platform.h) 取得选项与选中项，旧版 `prediction.catalog` 文本接口保留兼容。各端使用稳定标识提交操作，显示名和序号不参与持久化。安装时校验整套有效资源，损坏的替换不会破坏已发布的选择。冷启动可跳过损坏的单项，组合不兼容时重试当前基础包，必要时回退到应用自带资源。

引擎只接收[文件角色和版本](../engine/src/native/files.rs)。[资源加载器](../engine/src/native/load.rs)按依赖决定复用范围。例如，替换五笔词表时，未受影响的拼音树和句子模型由快照共享。替换拼音主词库时，读音身份、纠错表和依赖它的拼写数据也要更新。缓存比较基础版本、每项实际路径和内容摘要，避免同一槽位再次使用时误读旧数据。显式请求重新加载目录时仍重新读取，绕过这项复用。

每个宿主持有自己的 `PredictionRuntime`。宿主服务保留英文、辅助工具、配置和学习入口。可更换的 `Resources` 包含中文索引、模型和词表。加载线程在发布锁外解析文件，成功后一起替换版本号和快照。旧组合、分段撤销和未完成的后台查询持有旧快照，最后一个引用离开后释放。由词库推断的读音缓存按快照身份失效，不会让旧词表常驻。

直接嵌入原生库时，调用方可以在加载线程对同一个资源句柄调用 [prelude_reload_predictions](../engine/include/prelude.h)，传入可信的已准备目录或用空指针恢复随包数据。函数同步执行，返回非零的新版本号。失败返回零，原版本不变。`prelude_prediction_generation` 返回当前发布版本，版本号只在该句柄的生命周期内有效。调用时必须保持句柄存活。此接口只改变内存，持久安装及清单校验由上层安装器负责。

### Android 进程和服务

[公共预测组件表](../common/prediction_components.py)生成可用角色和格式。[文件角色注册表](../android/src/com/shurufa/ime/PredictionFiles.java)将对应的解析器和安装操作绑定到长句或整词索引。[本地文件存储](../android/src/com/shurufa/ime/LocalPrediction.java)处理摘要、私有副本和恢复。[文件面板](../android/src/com/shurufa/ime/PredictionFilePanel.java)只维护展示和选择器交互。订阅词库和签名神经模型保留各自的权限、依赖及撤回规则。

文件选择、解析和提交分开。用户确认的是预览时已经解析的那份字节，确认后不会重新打开提供方。保存先写临时文件、同步，再原子替换。服务重建会核对文件摘要。更新程序通过 `PredictionDelivery` 分别投递词库、长句模型、整词索引或重排模型，主线程核对当前引擎和编辑状态，解码队列负责安装及关闭淘汰的模型。新的词库更新不会覆盖尚待安装的模型。签名撤销也不会顺带提前安装无关的普通更新。

[DecoderResources](../android/src/com/shurufa/ime/DecoderResources.java) 根据启用的输入方式安排加载、替换与回收。首次建立中文解码器后，接好个人词库和辅助索引才标记就绪。[DecoderOptions](../android/src/com/shurufa/ime/DecoderOptions.java) 将设置和当前编辑器学习许可传入解码器。冷启动时，[HandwritingWorker](../android/src/com/shurufa/ime/HandwritingWorker.java) 可在没有上文时单独执行视觉识别。

[MixedCandidates](../android/src/com/shurufa/ime/MixedCandidates.java) 统一候选显示与排队提交的中英文首选规则。`CandidateRow` 保留插入项的动作与原始下标。继续显示联想的开关独立于首选确认。[PendingSave](../android/src/com/shurufa/ime/PendingSave.java) 用递增版本跟踪写入，失败、写入期间的新选择和过期回调都不能抹掉仍需保存的改动。

[ShapeResources](../android/src/com/shurufa/ime/ShapeResources.java) 供试打和系统键盘复用五笔、笔画和手写资源。[KeyModels](../android/src/com/shurufa/ime/KeyModels.java) 同时管理内置和英文下载版的按键预测器。设置页通过 [HabitStore](../android/src/com/shurufa/ime/HabitStore.java) 清除指定语言的统计，写入成功后才通知键盘重置按键状态。[ClipboardHistory](../android/src/com/shurufa/ime/ClipboardHistory.java) 将文字与时间成对保存，清空操作会使旧写入失效。只有输入服务决定是否读取系统剪贴板以及能否插入当前编辑器。

[ModelAssets](../android/src/com/shurufa/ime/ModelAssets.java) 是应用和设备测试读取 APK 内压缩资源的入口，也决定哪项资源可以使用私有缓存，目前只有内置的 `exact-zh.bin`。下载和导入的文件不经过这里。其余几层不依赖 Android，可在主机上直接测试：[BundledData](../android/src/com/shurufa/ime/BundledData.java) 读取 `PBA1` 文件头并校验长度和 CRC32，[BundledCodecs](../android/src/com/shurufa/ime/BundledCodecs.java) 与 [BundledLzma](../android/src/com/shurufa/ime/BundledLzma.java) 还原正文，[BundledCache](../android/src/com/shurufa/ime/BundledCache.java) 读写缓存副本。需要完整数组的加载器调用 `ModelAssets.bytes`，校验通过的解码结果直接交给调用者，不再复制。

两种形式都能接受的加载器先用 `ModelAssets.open` 打开，再用 `ModelAssets.claim` 询问是否已有现成数组。只有刚解码且一个字节都未读的流会交出数组，且只交一次，之后数组归调用者，流变为空。普通文件、缓存命中和已读过的流返回空值，原流不受影响，继续按流读取。无论结果如何，流都由打开它的一方关闭。[LocalPrediction](../android/src/com/shurufa/ime/LocalPrediction.java) 据此为内置资源选择 `decode(byte[])` 或 `decode(InputStream)`，解码后端不了解 `PBA1`。使用 Rust 后端首次读取整词索引时，这样可省去 Java 侧约 12 MiB 的第二份数组，JNI 仍会复制一份到原生内存。Java 后端仍自行保存正文，峰值不变。

[VerifyAssets](../android/tools/VerifyAssets.java) 在构建时检查两种读取方式、缓存、损坏输入和数组移交，只依赖 `java.base`。JVM 提供可用且足够精确的线程分配计数时，它还会测量分配量，多出一份副本即失败。计数缺失、被禁用或过粗时，日志写明 `SKIPPED` 和原因，内容检查照常执行。

## 各端技术与界面取舍

Android 的[主导航](../android/src/com/shurufa/ime/SettingsTab.java)为五个标签分配固定编号。键盘快捷入口、下载通知和配置恢复都使用该编号，调整显示顺序时保留已有编号。[底栏](../android/src/com/shurufa/ime/SettingsBar.java)只处理选中状态、标签缩写和点击。窄屏显示短标题，无障碍服务仍能读到完整名称。[详情页定义](../android/src/com/shurufa/ime/SettingsSection.java)决定哪些入口可用，[设置窗口](../android/src/com/shurufa/ime/SettingsActivity.java)保留调用页的标签、语言和滚动位置，进入输入记录后仍需通过解锁检查。

桌面端把「预测引擎」分成「通用设置」「个性化」「按输入方式」。通用设置可以直接打开模型管理。个性化页可以直接进入选词记录、兴趣词库和个人短语，避免先找资源对应的分类。不同平台用各自的导航控件，同一项设置只有一处存储。

| 平台 | 观察和采用的方案 | 代价与复测重点 |
| --- | --- | --- |
| Android | Java 管理会话、原生 View、自绘键盘和 ONNX Runtime。[公共 Rust 解码库](decoder-unification.md)通过 JNI 提供整词搜索和排序。常用设置独立成页，首页直达隐私、词库与模型，个人学习有独立入口。自绘控件按可见区域公开逐键和逐候选的无障碍节点 | 需要同步更新触摸区域、焦点和虚拟节点，须覆盖分体、展开候选和隐私场景。新绘制框架不会自动解决输入服务的生命周期问题 |
| Linux | 保留 Qt Quick、Fcitx 5 和 IBus。侧栏只负责导航，页面按需创建，已访问页面保留草稿。术语表和外观预览也延迟创建 | 缩短首次加载，首次打开其他页要承担创建开销。访问全部页面后不能按首屏对象数估算内存 |
| Windows | 保留 TSF、Win32 与系统目录选择器。将预测设置分为通用、个性化和按输入方式，模型单独成页，耗时导入交给工作线程 | 使用系统控件仍需检查不同语言、字体和缩放下的宽度。Wine 只覆盖部分界面行为 |
| macOS | 保留 InputMethodKit 和 AppKit。原生分段控件共享桌面选项定义，目录授权和反馈留在主线程，校验在后台 | 需要在真实系统上复核焦点、辅助功能与签名后的目录权限 |
| iOS | 保留 UIKit 键盘扩展。宿主用「试打、输入、外观、资源」四个标签页，保留试打内容。扩展在隐藏时释放旧版资源，避免同时持有两份大型模型 | 更换需要收起并再次打开键盘。须在实际设备检测扩展内存、App Group 权限和系统终止后的恢复 |

三套桌面界面共用[输入方式表](../engine/include/prelude_modes.h)、[设置选项](../engine/include/prelude_settings.h)和[多语言文本](../platforms/src/ui.tsv)。这样，新增输入方式或调整同一开关的含义时可集中检查，文件选择、窗口、绘制和输入焦点仍由平台处理。全量迁移至另一套跨端 UI 或把 Android 解码整体移入 JNI 都会增加迁移和行为对齐成本，现有测量支持先改资源边界、页面加载和提交一致性。

## 测量和复测

### 单项切换

在 Linux x86_64 的 Release 构建中，用同一份桌面 WX05 资源创建两个会话。第一个保留 `lanmao`，第二个触发版本检查。另一个进程依次安装一条记录的 PXT1 整词索引、尝试损坏文件和不兼容的 WX01、安装五笔表、恢复整词索引、恢复整包。旧组合继续补全为「蓝猫支援」，新组合的 `lanmaozhiyuan` 首选变成「蓝锚纸鸢」。恢复整词索引后，`wq` 仍命中五笔扩展。

以下为本轮开发中两种加载实现的对照，每种运行五轮，交替启动独立进程并使用临时配置目录，取中位数。峰值来自输入进程的 `/proc/PID/status` 中的 `VmHWM`，不计独立导入进程。发布时间从导入命令返回后开始，直到第二个会话观察到新版本，包含轮询时间，不含文件复制、导入校验或界面绘制。

| 单项替换实现 | 输入进程峰值 | 整词索引发布 | 五笔表发布 |
| --- | ---: | ---: | ---: |
| 每次重建中文快照 | 408.4 MiB | 379.9 ms | 393.8 ms |
| 共享未变资源 | 174.1 MiB | 26.5 ms | 3.9 ms |

上述数字描述这一组文件和输入顺序，并非每次按键的延迟。首轮导入仍要严格校验已有依赖。更换整包时无法假定其余组件不变。

### 其他已测场景

Linux Release 构建采用 Qt 离屏软件渲染，每次使用独立用户目录。测试从加载根 QML 到取得根对象，优化前后交替各运行 8 次。页面拆分后的首轮中位数从 518.5 ms 降至 299 ms。加入跨页面快捷入口后重新对照，第二轮从 633.5 ms 降至 309.5 ms。两轮首次创建的可视对象都从 1,337 个降至 254 个。机器负载会影响绝对耗时，这里只测量本机设置窗口初始化，不包含输入法冷启动、GPU 首帧或逐键延迟。

Android 的日语词典索引使用 [ScriptInput](../android/src/com/shurufa/ime/ScriptInput.java) 中已有的假名规则生成反向查找表。读取每条读音时直接按字符查询，避免重复分配短字符串。在 Android 14 x86_64 模拟器上，将新旧实现放入同一测试进程，比较 45,000 条词典读音和 41,413 个补充样本，转换结果全部相同。预热后交替各运行 8 次，独立重复两轮，整表读音转换的中位数从约 55 ms 降至 15–16 ms。从已解析语言包构建日语引擎的中位数从 144–146 ms 降至 90–94 ms。测试不含文件读取、下载或界面绘制，真机上的完整切换时间需要单独测量。

在 Linux 上通过 C 接口加载已安装的手机版预测包，输入 `nihao` 后保留旧组合并再次加载同一份预测数据。分别用桌面版和手机版目录提供宿主的其他资源，每组启动 5 个独立进程。下表为进程驻留内存（RSS）的中位数。

| 宿主随包资源 | 首次加载后 | 新旧预测共存时 |
| --- | --- | --- |
| 桌面版 | 71.7 MiB | 128.0 MiB |
| 手机版 | 63.0 MiB | 119.2 MiB |

宿主配置也会影响读数。最后一个旧会话结束后，分配器可能保留已释放的内存页，RSS 不一定立即降低。这两组测量均在 Linux 上完成，不能据此推定 iOS 键盘扩展的实际占用或安全上限。

- [文件级回归](../platforms/tests/extensions.py)在临时目录中读取真实清单，校验样式和键位，依次替换可用组件，检查损坏文件、单项恢复、整包替换以及键盘选择互不干扰。构建启用测试的桌面程序后，运行 `ctest --test-dir 构建目录 -R runtime-extensions --output-on-failure`。
- 原生测试覆盖并发切换、加载失败、分段、撤销、冷启动和文件完整性。运行 `cargo test --locked --manifest-path engine/Cargo.toml` 和 `PRELUDE_TEST_ASSETS="$out/desktop" cargo test --locked --manifest-path platforms/Cargo.toml`。构建图形设置后执行 [Linux 集成测试](native-input.md#linux-编译和测试)。用 `PRELUDE_TEST_PREDICTIONS="$out/light" bash platforms/tests/gtk-test.sh desktop` 在独立的临时显示和用户目录中验证换表。将最后一个参数改为 `fcitx` 或 `ibus` 可验证已安装的对应插件。
- Android 的 [RuntimeTests](../android/jvmtest/audit/RuntimeTests.java) 覆盖投递顺序、撤销和失败重试。[KeyboardAccessUiTest](../android/devicetest/languages/KeyboardAccessUiTest.java) 借助系统无障碍接口检查节点及动作。涉及清除状态的设备测试只在一次性模拟器上运行。
- 手动复测可先在输入框中选出一段，保持剩余拼音不变，再在另一窗口切换资源。确认原组合的高亮、撤销和上屏保持一致。结束组合后验证新词表，破坏一份待导入副本，确认失败后仍能使用上一版，最后恢复内置资源并重启。
