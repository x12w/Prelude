# Prelude / 闻弦 · 跨平台输入法架构草案

> 2026 年 12 月 16 日更新。Linux（Fcitx 5、IBus）、Windows TSF、macOS InputMethodKit 和 iOS 键盘扩展已接入 [Rust 原生会话](../engine/src/native/mod.rs)。前端代码在 [platforms](../platforms/)，构建、操作、评测和验证范围见[预览版说明](native-input.md)。下文的框架选型、个性化与联网功能为早期设想。

> 截至 0.1.52，Android 使用 Java 和 ONNX Runtime，Rust 仍为独立原型。两端共享静态预测表。Android 已支持本机个人训练、文件跟踪、官方新词和通用重排模型的独立更新。中英键盘内置，七种可选语言通过[签名语言包](language-packs.md)安装。Java 代码负责组合输入与张量计算，语言包提供声明式布局、词表和两组模型权重。后文保留初期设计假设，实际行为参见[当前使用说明](prediction-updates.md)、[词库格式](word-pack-format.md)和 [Android 版本记录](../android/README.md)。

> 状态：草案 v0.1（2026-12-12）。标注【假设】的条目需要你确认；标注【待验证】的条目尚未实测。

## 0. 目标与假设

目标：覆盖 Windows / Linux / macOS / Android / iOS；**候选词预测引擎是核心**，离线为主、联网留接口；结合输入历史与前缀文本做个性化与场景化预测；界面简洁有层次，支持用户自定义皮肤；提供隐私模式、剪贴板、自动填充；支持全拼、九键、五笔、手写等方案。

假设：
- 【假设】第一优先语言为简体中文，英文混输次之；繁体、日韩等后续通过 RIME 方案扩展。
- 许可证已定（2026-12-12）：混合许可，见第 9 节。
- 【假设】端侧模型预算：模型文件 ≤ 10MB、单次查询 P95 ≤ 30ms（中端手机），iOS 键盘扩展内存受限（Apple 未公开具体上限，社区经验约几十 MB），所以 iOS 端模型取更小档位。

## 1. 开源方案调研

| 项目 | 平台 / 角色 | 许可证 | 本项目怎么用 |
|---|---|---|---|
| librime | 跨平台输入法核心库（C++），方案/词典/拼写运算 | BSD-3-Clause | **复用**：输入方案层（全拼、双拼、五笔、九键等方案的 YAML 生态） |
| Weasel 小狼毫 | Windows 前端（TSF） | GPL-3.0 | fork 或参考 TSF 接入 |
| Squirrel 鼠须管 | macOS 前端（InputMethodKit） | GPL-3.0 | fork 或参考 IMK 接入 |
| fcitx5 / libime | Linux 输入法框架 / 拼音引擎 | LGPL-2.1+ | Linux 前端以 fcitx5 插件形式接入（X11 + Wayland） |
| IBus | Linux 输入法框架 | LGPL-2.1 | 第二优先，覆盖 GNOME 默认环境 |
| fcitx5-android | Android 输入法 | LGPL-2.1 | 参考（插件体系、RIME 插件） |
| Trime 同文 | Android RIME 前端 | GPL-3.0 | 参考 YAML 主题/键盘布局设计 |
| FlorisBoard | Android 键盘（Kotlin/Compose） | Apache-2.0 | **候选底座**：现代 UI、主题系统、剪贴板管理都已有 |
| Hamster 仓输入法 | iOS RIME 键盘扩展 | 新贡献 MIT，历史代码 GPL-3.0（以其 LICENSING.md 为准） | iOS 键盘扩展参考/底座 |
| rime-ice 雾凇拼音 | 词库与方案 | GPL-3.0 | 词库来源（若项目为 GPL） |
| rime-luna-pinyin / rime-wubi | 官方方案 | LGPL | 全拼 / 五笔方案模板 |
| jieba dict / pypinyin | 词表词频 / 注音 | MIT | 原型数据来源，宽松许可下也可用 |
| Zinnia | 手写识别（SVM） | BSD【待验证】 | 手写第一版；后续换自训 CNN |
| tract | 纯 Rust ONNX 推理 | Apache-2.0 / MIT | **默认端侧推理后端**（原型已用） |
| ONNX Runtime Mobile / Core ML / ExecuTorch / llama.cpp | 端侧推理 | MIT / 专有 / BSD / MIT | 更大模型或需 NPU/GPU 加速时的可选后端 |

结论：**输入方案层复用 librime（BSD，许可最宽松、方案生态最大），预测引擎自研（本项目重点），平台前端按许可证策略决定 fork 还是自写。**

## 2. 总体架构

```
┌──────────────────────── 平台前端（各平台原生） ────────────────────────┐
│ Windows: TSF   macOS: IMK   Linux: fcitx5 插件 / IBus                  │
│ Android: InputMethodService (Kotlin/Compose)   iOS: 键盘扩展 (SwiftUI)  │
│  · 候选窗/键盘渲染 ← 主题引擎（统一主题规范 JSON）                       │
│  · 设置界面（分层：常用 / 进阶 / 实验）                                  │
│  · 剪贴板、自动填充、隐私开关、场景标签（App 包名/输入框类型）            │
└───────────────┬────────────────────────────────────────────────────────┘
                │ C ABI（原型手写）→ 正式版 UniFFI 生成 Kotlin/Swift 绑定
┌───────────────▼──────────── 共享核心（Rust，单一代码库）──────────────────┐
│ 输入方案层   librime（全拼/双拼/五笔/九键）  + 手写识别模块               │
│ 预测引擎     切分 → 词边 → 整句解码 → 融合打分 → 神经重排 → 联想         │
│ 用户模型     衰减词频/词对、场景权重、造词、历史（加密本地存储）          │
│ 模型运行时   tract（默认）/ ORT / Core ML，可插拔                         │
│ 云端接口     CloudPredictor trait（默认空实现，异步、不阻塞）             │
│ 同步接口     （预留）用户词库端到端加密同步                               │
└────────────────────────────────────────────────────────────────────────┘
         ▲
         │ 后台任务（充电+空闲）：读取本地历史 → 微调小模型 → 原子替换模型文件
┌────────┴────────┐
│ 本地训练器       │ 桌面：内置；Android：WorkManager；iOS：宿主 App 的 BGProcessingTask，
└─────────────────┘ 经 App Group 共享给键盘扩展
```

为什么核心选 Rust：一套代码交叉编译到 5 个平台（含 iOS/Android），内存安全（输入法跑在每个 App 进程里，崩溃代价高），与 C++ 的 librime 通过 FFI 衔接，tract 也是纯 Rust，免去各平台单独集成推理库。

## 3. 各平台技术选型

| 平台 | 接入框架 | UI 技术 | 备注 |
|---|---|---|---|
| Windows | TSF | Direct2D/DirectWrite 候选窗 | 参考 Weasel；需代码签名 |
| macOS | InputMethodKit | AppKit 候选窗 + SwiftUI 设置 | 参考 Squirrel |
| Linux | fcitx5 插件（首选）、IBus 引擎 | fcitx5 主题 / 自绘 | Wayland 走 fcitx5 的 input-method 协议 |
| Android | InputMethodService | Jetpack Compose | 底座候选 FlorisBoard；Android 11+ 支持在键盘内显示自动填充建议 |
| iOS | Keyboard Extension | SwiftUI | 联网与剪贴板需用户开启"完全访问"；密码框系统强制用系统键盘 |

## 4. 候选词预测引擎（重点）

### 4.1 流程

1. **切分**：输入码 → 音节格（全拼、简拼 `bj`、混合 `beij`、未打完的尾音节、`'` 分隔）。九键/双拼/五笔替换这一层即可，下游不变。
2. **词边**：在音节格上枚举 ≤6 音节的路径，查词典（按音节首字母索引）得到候选词边。
3. **整句解码**：beam Viterbi，状态为末词，打分用 n-gram + 用户模型。
4. **首词候选**：每个从起点出发的词，加上"后缀最优代价"，与整句候选同一尺度直接比较，解决"整句 vs 单词谁排前"的老问题。
5. **神经重排**：前 K（默认 16）个候选送小型 Transformer，以上文（前缀文本 + 已选片段）为条件计算 log P，并与 n-gram 插值。
6. **联想**：上屏后输入为空时，根据末词预测下一个词（系统 bigram + 用户词对 + 神经重排）。

### 4.2 打分公式（对数域）

```
P_mix = (1−Σλ)·P_sys(w|prev) + λu·P_user(w) + λb·P_user(w|prev) + λs·P_scene(w)   （λ 随用户证据量增长）
base  = Σ_词 [ log P_mix + log P(拼音|词) − 简拼罚分 ] + 后缀代价
final = base − α·Σlog P_sys + α·nn(候选 | 上文)
```
- `α` 控制神经模型权重（原型实测 0.3–0.5 最好，见第 10 节）。
- 首词候选在重排时用它所在的最佳整句打分，与整句候选同口径。
- 用户分布以 cache LM 方式插值且单独记账，神经插值只替换系统部分，所以用户习惯即时生效，不需要等模型重训。
- 正式版把这些权重改为用小规模标注数据学出来（对数线性模型 / LambdaMART）。

### 4.3 模型分层

| 层 | 作用 | 更新方式 | 大小 |
|---|---|---|---|
| 系统词典 + n-gram | 基础覆盖，低延迟 | 随版本更新 | 词典 ~5MB；剪枝 trigram 目标 ≤ 20MB |
| 用户模型（计数） | **即时**适应个人习惯、场景、新词 | 每次上屏 | 通常 < 1MB |
| 小型 Transformer | 长上下文、语义连贯 | 预训练 + 本地定期微调 | 2–10M 参数，INT8 后 2–10MB |
| 云端大模型（预留） | 长尾、热词、整句改写 | 服务端 | — |

小型 Transformer：字级、4 层、d=192、上下文 32 字、输出层与词嵌入共享，原型 2.4M 参数。正式版建议：用更大通用语料预训练；字词混合词表（~8k）；导出固定形状 ONNX 并做 INT8 量化；按设备能力分档（iOS 键盘扩展用小档）。

### 4.4 用户数据与定期训练

- 数据只在本地：词频/词对带 30 天半衰期衰减；场景维度来自前端（App 包名、输入框类型），区分聊天/邮件/代码等场景。
- 造词：分段选择的整句自动学成新词。
- 定期微调（`training/tiny_lm.py finetune`）：充电+空闲时，用最近的上屏历史微调最后两层与 LayerNorm，按 1:1 混入通用语料防止遗忘；验证困惑度不降反升则放弃本次更新；新模型原子替换。正式版可换成 LoRA，在端侧用 Rust（candle 等）实现训练循环【待验证】。
- 用户可在设置里查看、导出、清空学习数据；历史条数有上限。

### 4.5 联网接口（预留）

`CloudPredictor` trait：只发送当前输入码与 ≤32 字上文，不发送词库和历史；引擎主路径从不等待网络，前端后台调用并把云候选插入第 2 位；隐私模式、密码框、用户关闭联网时不构造请求。

## 5. 输入方案适配路线

| 方案 | 路线 | 阶段 |
|---|---|---|
| 全拼 | 自研切分 + 预测引擎（原型已实现） | 一 |
| 简拼/模糊音 | 切分层规则（z/zh、an/ang 等可配置） | 一 |
| 双拼 | 切分层映射表（小鹤、自然码、微软等），复用 RIME 方案定义 | 二 |
| 九键拼音 | 数字串 → 音节格（每个数字对应字母集合），下游复用。安卓 0.1.4 已实现（Java 移植），Rust 版待同步 | 二 |
| 五笔 | 复用 rime-wubi 码表，预测引擎只做联想与重排。安卓 0.1.4 先用独立码表实现 | 二 |
| 手写 | 先接 Zinnia 出单字（安卓 0.1.4 已移植，Tegaki 模型）；再自训轻量 CNN/Transformer（注意 CASIA-HWDB 等数据集多为非商用许可），识别结果进入同一联想/重排管线 | 三 |
| 英文 | 词典 + 键位纠错（空间模型）+ 同一神经重排 | 二 |
| 其他语言 | 经 librime 方案扩展（粤拼、注音、日文等） | 三 |

## 6. 界面与皮肤

设置界面分三层：**常用**（输入方案、键盘布局、皮肤、模糊音开关）/ **进阶**（候选数、联想、学习与隐私、快捷键）/ **实验**（神经预测强度 α、云预测、调试面板）。每层不超过一屏，默认只露常用层。

皮肤接口：定义一个平台无关的主题规范（JSON，可附图片资源，打包为 `.zip` 主题包）：
```json
{
  "name": "Mist", "version": 1, "mode": "auto",
  "palette": {"bg": "#F7F7F8", "text": "#1C1C1E", "accent": "#3B82F6", "candidateHighlight": "#E5EDFF"},
  "candidateBar": {"font": "system", "fontSize": 18, "cornerRadius": 10, "spacing": 12, "layout": "horizontal"},
  "keyboard": {"keyRadius": 8, "keyShadow": "subtle", "popupPreview": true},
  "dark": {"palette": {"bg": "#1C1C1E", "text": "#F2F2F7"}}
}
```
- 各平台前端负责把同一份主题渲染到本地组件；不支持的字段降级忽略。
- 版本号 + JSON Schema 校验；可选导入 Trime/RIME 现有主题的转换器，扩大可用皮肤数量。
- 后续提供"皮肤编辑器"（所见即所得），在宿主 App/设置程序里实现。

## 7. 特殊功能

- **隐私模式**：前端在密码框、无痕窗口、用户手动切换时开启；引擎层面不学习、不记录历史、不联网（原型已实现开关并验证）。用户数据加密存储（Keystore/Keychain/DPAPI 派生密钥）。
- **剪贴板**：本地剪贴板历史（条数/时长上限、敏感内容如验证码/密码可识别后自动过期），置顶、搜索；iOS 需"完全访问"。
- **自动填充**：Android 11+ 通过内联自动填充接口在键盘里显示密码管理器的建议；常用信息（地址、邮箱、电话）由用户在本地维护的"个人短语"提供；iOS 密码由系统处理，键盘只做个人短语。

## 8. 原型代码结构

```
engine/                 Rust 预测引擎（lib + cdylib + staticlib）
  src/pinyin.rs         切分
  src/lexicon.rs        词典 + 简拼索引
  src/lm.rs             bigram（插值平滑）
  src/user.rs           用户模型（衰减计数、场景、造词、历史、持久化）
  src/neural.rs         ContextScorer 接口 + tract 实现
  src/cloud.rs          联网接口（空实现）
  src/engine.rs         融合解码、上屏、联想
  src/ffi.rs            C ABI
  src/bin/demo.rs       交互演示
  src/bin/eval.rs       离线评测
training/
  build_data.py         生成词典 / bigram / 训练语料 / 测试集
  tiny_lm.py            训练、用户数据微调、导出 ONNX
```

## 9. 许可证策略（已定：混合许可）

2026-12-12 确定：自研引擎与应用 Apache-2.0（根目录 LICENSE），fork 小狼毫/鼠须管的桌面前端按 GPL-3.0 发布。第三方组件与数据见 THIRD_PARTY_NOTICES.md。以下为当时的分析：

许可证决定了能直接复用多少代码：小狼毫、鼠须管、Trime、雾凇词库都是 GPL-3.0；librime、FlorisBoard、jieba 是宽松许可。推荐**混合**：核心引擎 Apache-2.0（自研代码，可被任意前端使用），桌面前端若 fork 小狼毫/鼠须管则该前端按 GPL-3.0 发布。

## 10. 原型评测（详见 README）

- 整句首选命中率：纯 n-gram 71.5% → 加小型 Transformer 75.3%（α=0.3）；前三命中 81.0% → 85.2%。
- 用户自适应（系统模型没见过的领域）：学习前 49.8% → 学习 1976 句后 64.5%；隐私模式下不使用用户数据，回到 49.8%。
- 延迟：纯 n-gram 平均 10ms；加神经重排平均 32ms（FP32、无 KV 缓存，待优化）。
- 经验：神经分数必须和整句同口径比较（首词候选按其最佳整句打分），否则会把半截词顶到首位，首选率反而从 71.5% 掉到 48.5%；用户模型用 cache LM 插值，比直接加计数奖励稳定。

## 11. 下一阶段建议

1. 定许可证与仓库；搭 monorepo 与 CI（5 平台交叉编译）。
2. 引擎：接入 librime（方案层）、剪枝 trigram、九键切分、模糊音；权重改为学习得到。
3. 模型：更大语料预训练、字词混合词表、INT8 量化、端侧微调验证。
4. 前端：先做 Linux（fcitx5）+ Android 两个前端打通全链路，再做 Windows/macOS/iOS。
5. 主题规范 v1 与设置界面原型图。

## 12. 主要风险

- 训练语料质量与许可：原型用的是小规模评论语料，正式版需要许可清晰的大规模语料。
- iOS 键盘扩展内存与无后台限制：模型分档 + 训练放在宿主 App。
- 各平台 IME 框架差异大（尤其 TSF、Wayland）：优先 fork 成熟前端降低风险。
