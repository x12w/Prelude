# Android 与原生端共用中文解码库

**Android、Linux、Windows、macOS 和 iOS 现已共用 Rust 解码库，各端保留原有的整句搜索和重排。** 整句候选会影响分段提交、耗键数和个人学习，宿主仍负责维护会话状态。

[绑定时机](#何时选择代码与数据) · [接入新宿主](#在其他宿主中复用) · [依赖约束](#如何约束依赖方向) · [改动位置](#新需求应该改哪里) · [架构图](architecture.md) · [验证](#如何验证)

## 哪些决策由公共库完成

[shurufa-decoder](../engine/decoder/src/lib.rs) 只依赖 Rust 标准库，禁止 unsafe。两个产品入口都可以调用它。Android 的 [DecoderBackend](../android/src/com/shurufa/ime/DecoderBackend.java) 选择实现，词包和学习记录只依赖 [SpellingMatcher](../android/src/com/shurufa/ime/SpellingMatcher.java)、[LearningPolicy](../android/src/com/shurufa/ime/LearningPolicy.java) 与 [ExactWords](../android/src/com/shurufa/ime/ExactWords.java)。通过 [RustDecoder](../android/src/com/shurufa/ime/RustDecoder.java) 和 [JNI](../android/decoder/src/lib.rs) 传入当前按键、读音、候选与必要的评分信息。[原生会话](../engine/src/native/decode.rs) 直接使用同一份 Rust 源码。Android 无需链接桌面服务、整套原生会话或第二份 ONNX 运行时。

| 职责 | 共用实现 | 留在宿主的输入与状态 |
| --- | --- | --- |
| 词典检索 | [PXT1/PXT2 校验与索引](../engine/decoder/src/exact.rs)、[整词查询](../engine/decoder/src/terms.rs)处理全拼、简拼、混拼、字段词、九键、锁定音节和组合词 | 当前启用的词库、禁用词、用户词条。iOS 保留按需读取，Android 用常驻索引并取回读音 |
| 音节与选词范围 | [按键映射](../engine/decoder/src/keys.rs)、[读音对齐](../engine/decoder/src/spelling.rs)计算最少省略、音节终点和可接受的前缀 | 用户真正选择的候选、剩余按键和撤销位置。点击补全允许提前停止，普通上屏仍要核对完整读音 |
| 候选排序 | [词频与上下文证据](../engine/decoder/src/ranking.rs)、[整词与当前首选的比较](../engine/decoder/src/preference.rs)、[简拼、九键和混拼的首选规则](../engine/decoder/src/initial.rs)、[句中同音词替换](../engine/decoder/src/embedded.rs) | 宿主提供已验证的词边界和本地句子模型的分数。原生端保留单精度比较，Android 保留双精度，避免临界值翻转 |
| 用户学习 | [过滤条件](../engine/decoder/src/review.rs)、[衰减、选择权重、增益上限和授权样本生成](../engine/decoder/src/learning.rs) | 由输入会话判断是否获准学习、是否真的提交、能否撤销。Android 继续管理历史和场景，桌面继续管理已确认的按键与词条记录 |
| 装载与切换 | 只读索引与可重复调用的规则。查询不会更新用户计数 | 宿主决定何时接纳快照、回退到内置资源或取消过期请求。每次查询只改自己的候选副本 |

Android 保留 [Java 查词](../android/src/com/shurufa/ime/JavaWords.java)、[拼写匹配](../android/src/com/shurufa/ime/JavaSpelling.java)和[学习规则](../android/src/com/shurufa/ime/JavaLearning.java)，供纯 SDK 构建、旧的 JVM 工具和逐项对照使用。超出 160 键或 160 音节的拼写路径仍走 Java。维护两份兼容实现有成本。两种实现从相同的[规则源](../common/learning_rules.py)、音节表和排除词表读取限制。新增规则要运行生成检查和两端差分测试。构建选择见 [Android 说明](../android/README.md#构建与测试)。

### 何时选择代码与数据

| 时机 | 决策 | 失败时的行为 |
| --- | --- | --- |
| 构建应用 | [构建脚本](../android/decoder/build.sh)读取 `PRELUDE_DECODER`。`java` 只打包兼容实现，`rust` 要求指定的每种 ABI 都能编译，`auto` 在缺少工具链时可以生成 Java 包 | 编译或链接报错时停止构建。兼容包不接纳旧的解码动态库 |
| 进程首次使用解码器 | [装载入口](../android/src/com/shurufa/ime/RustDecoder.java)读取 `prelude.decoder`。`auto` 在 Android 尝试装载 JNI，主机 JVM 默认走 Java。也可显式指定 `rust` 或 `java` | Android 自动模式无法装载库时用 Java。强制 Rust 无法装载、选项无效或已装载库的协议不匹配时均报错 |
| 装载或切换资源 | 各端会话接收验证过的[预测快照](prediction-updates.md)。内置与导入的模型和词库可以在运行时切换，已在使用的索引仍有效 | 选定的后端拒绝损坏的词典，沿用有效快照，不交给另一种解析器重试 |
| 逐次查词与选词 | 调用者提供本次的排除词集合和候选副本。会话在提交时检查授权并决定是否更新档案 | 查询和评分本身不会写入学习记录，撤销与清理仍由会话处理 |

- [JNI 索引表](../android/decoder/src/words.rs)用单调递增的编号区分快照。表锁只用于获取或移除引用，查词、评分、回调和释放不持有该锁。正在使用的旧索引由引用计数保护。Java 预览和引擎都不再引用快照后，由引用队列回收。回收时刻取决于虚拟机。[并发回归](../android/jvmtest/DecoderParityTest.java)在评分回调中暂停一个查询，从另一线程强制移除旧索引。旧编号不能再发起查询，已进入的查询可以完成，其他索引仍可查询。将释放操作临时替换为空实现，测试能检出失效。
- 词条批量返回读音、权重和索引内记录号。重排前重新核对记录边界。混拼匹配按批传递音节，保留空行与同分顺序。上下文变化会清除敏感判断，仅在当前编辑器文字未变时复用布尔结果，待提交片段单独判断。
- [授权学习](../android/src/com/shurufa/ime/PredictionModel.java)只接受已授权记录，跨条目学习还要求相邻关系有效。旧记录缺少读音时沿用系统词典推断。不能确定有效读音时只生成短联想，不生成带拼音的词条。Java 不向 Rust 交出编辑器、磁盘路径或档案写入权。授权快照复制选中列表，只保留两端都已授权的有效相邻记录。编辑、撤权或删除不能建立新关联。Java 过滤器与 Rust 一致地拦截连续三次相同的换行符，这是对原 Java 上文过滤的收紧。

### 哪些简拼和九键可以前移

[首选判断](../engine/decoder/src/initial.rs)从词库读取前两个候选的证据，按按键数、分差、句子代价和候选是否已在首屏决定顺序。普通简拼可以直接得出保留或前移的结论。遇到较弱的九键或混拼证据，公共库会要求宿主再检查已有读音和词表。Android 能识别手工纠错和对话模型生成的候选，原生端能检查短语是否已在压缩词表中出现。两端都保留自己的否决条件和实际的列表更新。

例如，两个候选中只有数量不同，量词和剩余文字都能对上时，公共库会识别这一类短句。若分歧出现在“很”“太”等修饰词处，还需要宿主确认前半部分成词，后半部分在对话库中出现过。这些检查只对进入比较的候选运行。JNI 接口使用第 4 版协议，简拼判断一次传入前两条记录的编号，不按候选逐个回调。

### 为什么保留两套整句搜索

Android 的主搜索依赖词级转移、按键纠错、当前词包和句尾配额，再用本端模型重排。原生引擎在搜索中保留多条读音、按文本去重，并为不同键盘调整搜索宽度。两边的候选还携带不同信息，Android 提交时需要区分纠错、补全、短语和实际消费的按键。将整个 Java 搜索循环拆成逐条 JNI 回调会增加每个词边的调用成本。此次迁移以完整的一次检索、一批读音或一次候选比较为单位。只有已经验证过的句中替换需要回调宿主评分。

学习模块也有明确的使用范围。Android 把词频、前词和场景三个分布交给公共库计算增益。[桌面个性化](../platforms/src/learning.rs)共用按键与读音匹配，[桌面训练](../platforms/src/training.rs)按确认次数和记录年龄计算权重。两端沿用各自的档案格式、授予权限和撤销方式。没有改写既有用户档案，也没有把各端学习记录汇集到一起。

原生键盘不会为此新增 Android 的场景记录。Rust 命令行原型的[个人模型](../engine/src/user.rs)与[授权记录](../engine/src/review.rs)也复用了衰减和联想计算。

### 在其他宿主中复用

将 [engine/decoder](../engine/decoder/) 复制到空目录就能离线编译。宿主通过 Cargo 的 `path` 依赖接入。随附的 `shurufa-decoder.zip` 还带有 `examples/snapshot.rs`，可以先运行无资源示例，再用本地已有的 PXT 文件验证切换。新词库验证通过后再交换引用，旧查询继续持有原索引，失败时保留旧版本。不同索引间不能共用候选编号。整句模型、编辑器和用户档案由宿主提供。

按需读取的索引会保留打开的文件。宿主应先写入另一个文件，验证后再发布，不能就地截断或覆盖旧文件。Linux 独立调用程序在调试和发布构建下各用 4 个线程进行验证。每种构建切换 12 次相同内容的新文件，拒绝 12 次中断的写入。每轮让读线程保留旧版本，直到新版本已经发布。按需读取与常驻内存两种路径各完成 24,576 次查询，候选文字、权重和评分一致，释放所有引用后，文件描述符数量回到初始值。

[生成器](../common/generate.py)把两份固定规则写入 Java 和 Rust 常量。隐私检查与学习模块直接使用[同一组常量](../engine/decoder/src/learning_rules.rs)，去掉了相互引用。音节表只用于校验读音，排除表只用于隐私过滤。更新预测模型或切换用户词包时，无需重新生成校验规则。

[桌面词包](../platforms/src/word_pack.rs)不再维护第二个音节集合。它和学习记录共用 `valid_reading`。两者允许的分隔符不同，学习记录允许用斜杠标识分次提交，单个词条只允许空格。经过三版桌面库的公开接口，8,419 组格式输入均得到相同判断，837 组通过，7,582 组被拒绝。校验失败、确认后内容改变、尝试回退到旧版本都保留了已启用的文件。

在仓库根目录可分别核对生成物、独立库和[带产品词库的引擎集成测试](../engine/tests/decoder.rs)。最后一条命令在仓库的引擎环境中运行。

```bash
python3 -B common/check.py
cargo test --locked --offline --manifest-path engine/Cargo.toml -p shurufa-decoder
cargo test --locked --offline --manifest-path engine/Cargo.toml -p shurufa-engine --no-default-features --test decoder
```

[独立编译检查](../common/check.py)只复制公共库的 `src`。在临时副本中分别加入主引擎、JNI 和跨目录读取音节表的引用，三次编译都失败。另用空的 Cargo 缓存测试解压后的源码包，完成了离线打包验证和外部调用。

### 如何约束依赖方向

在仓库根目录运行 `bash android/jvmtest/audit/decoder-layers.sh` 即可[检查依赖方向](../android/jvmtest/audit/decoder-layers.sh)。完整的 [JVM 审计](../android/jvmtest/audit/run.sh)也会执行这一步。脚本按解码接口、后端、装载入口、词包、学习历史、归档和用户档案分七次编译，关闭隐式查找源码。每一步只能看到声明的前置层。词包和学习历史可以各自编译，均不能直接访问具体后端或 Android 引擎。归档需要校验两种数据的格式。用户档案通过归档读写，不直接依赖词包和预测引擎。

OpenJDK 17 和 21 的 `jdeps` 均确认这七组代码只需要 `java.base`。在临时副本中分别加入 20 条反向引用，编译均被拒绝，包括接口直接取具体实现、让查词依赖用户历史、让 JNI 适配器依赖预测文件管理，以及用户档案借用预测模型的常量。

对完整预览应用的 Java 类文件运行 `jdeps -verbose:class -filter:none`，只计算 `com.shurufa.ime` 同包类的有向引用。内部类并入所属的顶层类，排除自引用和重复边。以下统计中，“互相可达”指从 `Engine` 能沿引用到达该类，也能沿引用返回，包含 `Engine` 自己。

| 编译输入 | 顶层类 | 同包有向引用 | 与 Engine 互相可达的类 | 解码层指向其他业务类的引用 |
| --- | ---: | ---: | ---: | ---: |
| 迁移前 | 224 | 1,147 | 34 | 2 |
| 共享库中间版 | 232 | 1,182 | 36 | 4 |
| 交付源码 | 232 | 1,179 | 25 | 0 |

旧版的 224 个类均保留。解码层按交付版 12 个接口、实现、规则和入口类的名称取交集，旧版仅有其中 4 个。新增后端增加了类与调用关系。循环依赖缩小主要来自切断解码层返回引擎的路径。`WordPack`、`ReviewHistory`、`RecordArchive`、`UserModel` 等 9 个类退出了这个循环。`PredictionModel` 仍要借助引擎推断旧记录的读音。6 个排序或候选模块还直接引用 `Engine.Candidate`，是继续拆分数据类型的切入点。

类文件会保留或内联部分常量，不能据此推断每条引用都有运行开销。测量快照里，`UserModel` 通过 `PredictionModel.START` 读取句首标记，Android 编译的类文件中仍有这条引用，主机回放的编译结果里已经消失。两边分别有 26 和 25 个类与引擎互相可达。改成从 `LearningPolicy.START` 读取后，两边均为 25 个。用同一工具链重编，预览包的 `classes.dex` 和主机回放的 224 个类文件分别与测量快照逐字节相同。此处只统计编译期引用，未追踪反射、JNI 回调和动态装载。

- 组合查询由调用者显式提供本次生效的只读排除词集合。并发查询可使用不同集合，共用索引无需替换全局状态。
- Java 兼容实现由入口传入学习策略，校验按键和索引大小时使用独立规则。词典无需访问历史管理器、更新服务或整个引擎。
- 进程选择后端，词包切换索引，会话保存学习状态。每个引擎的学习评分器只复用参数完全相同的计算结果。三个衰减值与用于未见词的 512 个槽位都只存数值。未请求这类评分时不分配槽位。数值数组占 8.5 KiB，未计对象头。缓存不保存编辑器文本或候选词，发生冲突时重新计算。

### 新需求应该改哪里

| 变更 | 入口和验证 |
| --- | --- |
| 增加一种已有格式的词库或模型 | 沿用[资源交付](prediction-updates.md)和快照切换。无需变更解码后端，也不注册新的 JNI 方法 |
| 改动两端都适用的查词或排序规则 | 在公共库中用相同的输入和期望结果写测试，再检查[两种 Android 后端](../android/jvmtest/DecoderParityTest.java)和原生会话。接口输入不变时 JNI 层只负责传递原有参数 |
| 新增依赖编辑器或系统权限的判断 | 放在会话入口。公共库只取必要数据，计算结果由宿主决定是否提交和写回 |
| 继续迁移整句搜索 | 先保留原会话，按同一组按键比较读音、分词、候选、耗键数与撤销行为。可先共享无状态的扩展和剪枝规则，避免为每条搜索路径回调平台 |

## 如何验证

按 [Android 构建与测试](../android/README.md#构建与测试)分别使用 `PRELUDE_TEST_DECODER=java` 和 `PRELUDE_TEST_DECODER=rust` 运行 JVM 审计。Rust 组会启用 `-Xcheck:jni`，通过[后端一致性测试](../android/jvmtest/DecoderParityTest.java)核对切分、排序、学习和无效索引处理。Android 设备上的原生库还需要检查目标 ABI 和 16 KiB 对齐。

在仓库根目录执行 `cargo test --manifest-path engine/Cargo.toml --locked --no-default-features`，验证公共库和原生会话。执行 `cargo test --manifest-path platforms/Cargo.toml --locked --features local` 检查设置、资源切换与 Linux 终端交互。
