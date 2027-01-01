# 更换键位、样式、预测模型和词库

支持独立切换四类数据。比如应用 Colemak 键位，选用「杏仁朱砂」，再换一份整词索引。暂停 Colemak 时，原来的键盘排布恢复，样式和词库保持原样。更换模型不会清空个人短语或选词记录。

## 从哪里开始

| 平台 | 键位与样式 | 模型与词库 | 生效时机 |
| --- | --- | --- | --- |
| Android | 首页 → 键盘扩展。点「试用示例」查看六个样例，或从文件选择器导入。预览区右侧可切换适用的键盘 | 首页 → 词库与模型。按需选择「长句模型」「整词索引」或「我的词库」 | 布局和样式等待手指抬起、当前输入完成。模型还会等待已选段和待上屏文字处理完毕 |
| Linux 独立版、Windows、macOS | 外观 → 样式扩展。选择、导入或移除候选窗样式 | 资源 → 预测模型 → 单项替换。也可以从预测引擎进入中文资源页 | 绘制新的候选窗时读取样式。新组合触发资源检查，后台加载完成后，后续新组合使用新版本 |
| iOS | 宿主应用 → 外观 → 键位扩展或样式扩展 | 宿主应用 → 资源 → 单项替换，或导入手机资源包 | 宿主和键盘需要能访问同一 App Group。收起并重新打开键盘后读取新选择，共享目录不可用时沿用内置资源 |

移动端更换屏幕按键。桌面端保留系统物理键盘布局，只给闻弦绘制的候选窗应用扩展配色。使用通用 Fcitx 5 或 IBus 前端时，系统绘制的窗口遵循系统外观。

**先试再用**。Android 在预览中点「使用」才保存。打开正在使用的条目可「暂停使用」，以后还能再选。移除只删除应用中的副本。桌面端选「内置样式」可停用样式扩展。iOS 的导入菜单会直接安装并启用。导入前请确认文件来自可信来源。

## 键盘文件

示例位于仓库的 `extensions/examples/`。桌面预览压缩包把样例放在 `extensions/`。Linux 图形设置安装的两个样式在 `share/prelude/extensions/`。扩展是普通 UTF-8 文本，只描述已有的键、尺寸和颜色，不执行脚本，也不获取输入内容。

| 示例文件 | 作用 |
| --- | --- |
| [qwertz.tsv](../extensions/examples/qwertz.tsv) | 交换 Y 和 Z，最小的字母键示例 |
| [colemak.tsv](../extensions/examples/colemak.tsv) | 重新排列全键拼音和英文的 26 个字母 |
| [left-hand.tsv](../extensions/examples/left-hand.tsv) | 把删除键移到左上，交换标点，九键上左右对调 |
| [reach.tsv](../extensions/examples/reach.tsv) | 全键和九键的边键加宽，保留原顺序 |
| [lagoon.tsv](../extensions/examples/lagoon.tsv) | 海盐薄荷，较大的圆角和细描边 |
| [apricot.tsv](../extensions/examples/apricot.tsv) | 杏仁朱砂，较小的圆角，不加描边 |

### 编写规则

- 每个文件最多 16 KiB，无 BOM。使用制表符分列，行末用 LF 或 CRLF，最后一行也需要换行。不要插入空行或注释。摘要使用统一成 LF 的文档计算。
- 首行依次写格式名、稳定标识、版本号、显示名。标识符合 `[a-z][a-z0-9-]{0,31}`。版本号为 1 到 999999999 的十进制整数，不加前导零。显示名为 1 到 40 个 Unicode 码点，首尾没有空白。禁止控制字符、双向控制符、零宽分隔符和尖括号。
- 每种类型最多保留 12 个条目，可启用其中一个。相同类型、相同标识的文件只有更高版本能替换旧内容。重复导入相同版本和内容可以再次选择。修改示例时建议更换标识，保留原示例。

### 键位文件

下面两行是可以直接保存的 TSV。导入并启用后，原来显示 Y 的位置会显示 Z，点按也输入 Z。

```tsv
PreludeLayout1	swap-yz	1	交换 Y 和 Z
qwerty	y z	z y
```

每行依次指定输入方式、原键位、对应的新按键、可选的宽度权重。列表内用单个 ASCII 空格分隔。每种输入方式最多一行，至少包含一种方式。

| 输入方式 | 普通键标识 | 适用平台 |
| --- | --- | --- |
| `qwerty`、`english`、`wubi` | `a` 到 `z` | Android、iOS |
| `t9` | `T1` 到 `T9` | Android、iOS |
| `double` | `a` 到 `z` | Android 双拼 |
| `stroke` | `S1` 到 `S6` | Android 笔画 |

第二列列出 2 到 30 个不重复的键，第三列使用同一组键，每个恰好一次。可以交换 `DEL`、`ENTER`、`COMMA`、`DOT` 等已有功能键。不能新增按键、删除功能、注入命令或改变输入法切换键。没有宽度列时要求顺序确实改变。

若只希望左端两个键一宽一窄，可以保留原次序并加上第四列。

```tsv
PreludeLayout1	left-edge	1	左边键加宽
qwerty	q w	q w	110 90
```

权重按**原位置**排列，个数与第二列一致。范围为 90 到 110 的整数，至少两个值不同。含权重的行只允许普通键。每组相邻等高键保持原总宽度，按原宽度乘以权重后重新分配，空隙和未指定键不动。分体键盘的两半分别处理。单独一个不相邻的键不能挤占旁边的区域。

宿主缺少所需按键时，整行沿用原布局。Android 基于用户已保存的版型应用变换，几何校验失败时回到原版型，编辑器中的原稿不变。iOS 在字母或九键层应用排布，跳过安全输入和需要按原样输入的字段。数字、符号面板和系统切换键由宿主管理。

### 样式文件

```tsv
PreludeStyle1	mint-demo	1	薄荷示例
light	#DBEEE9	#FCFFFD	#B9E0D6	#123D3A	#006A60	#FFFFFF
dark	#102826	#21413D	#2D5650	#E9FFF9	#77E1CB	#073B35
shape	13	1
```

首行之后固定为 `light`、`dark`、`shape` 三行。明暗两行均按背景、普通键、功能键、文字、强调色、强调色上的文字排列。颜色写为 `#RRGGBB`。正文相对于前三种底色、强调色文字相对于强调色的对比度都要达到 4.5，强调色相对于背景至少达到 3。

`shape` 的两个整数分别为圆角半径（0 到 24）和边框宽度（0 到 2）。各端按屏幕密度和可用空间绘制，共用颜色含义，保留原生触摸、字体和候选窗行为。

## 更换预测数据

**给自己加几个词**时，优先选择个人短语、兴趣词库或[扩展词库](word-pack-format.md)。下面的「单项替换」会替换该项的**整份**数据。例如，仅包含一条测试词的五笔文件会暂时替代原来的五笔词表。

Android 的长句模型支持 `WX01`（最大 6 MiB），整词索引支持 `PXT1` 或 `PXT2`（最大 12 MiB）。这两个入口分别提供文件预览、摘要和「恢复内置版本」。它们与「我的词库」互相独立。只有明确启用「导入并跟踪」的扩展词库才会继续读取原文件。通用神经重排模型仍按[签名更新流程](prediction-updates.md)安装。

桌面和 iOS 通过同一份目录提供下列选择。大小按文件字节计算，单位为 MiB。

| 单项 | 命令行标识 | 默认文件 | 格式 | 桌面上限 | iOS 上限 |
| --- | --- | --- | --- | ---: | ---: |
| 长句模型 | `sentence` | `sentence.bin` | WX01 或 WX05 | 48 | 6 |
| 整词索引 | `exact` | `exact-zh.bin` | PXT1 或 PXT2 | 12 | 12 |
| 拼音主词库 | `pinyin` | `pinyin.bin` | PYP1 或 PYP2 | 32 | 10 |
| 五笔词表 | `wubi` | `wubi.tsv` | TSV | 16 | 3 |
| 词预测模型 | `words` | `words.bin` | PWW1 | 6 | 6 |
| 拼写模型 | `spelling` | `spelling.bin` | PSP1 | 3 | 3 |
| 联想词表 | `links` | `links.tsv` | TSV | 16 | 3 |
| 对话词库 | `dialogue` | `dialogue-zh.bin` | PDL1 | 2 | 2 |
| 领域词库 | `fields` | `fields-zh.bin` | PFL1 | 2 | 2 |
| 接续模型 | `continuation` | `dialogue-next.bin` | PDC1 | 2 | 2 |
| 成语诗文 | `classics` | `classics.bin` | PCL1 | 3 | 3 |
| 生僻字表 | `rare` | `rare.tsv` | TSV | 16 | 1 |

- 「恢复此项」回到当前资源包里的对应内容。如果基础资源包不包含这个可选项，恢复后该项停用。其他单项保持原样。
- 「导入整包」和「恢复内置中文资源」会清除**全部**单项替换，保留键盘扩展、个人短语和学习记录。需要同时调整多项依赖时，请使用[完整预测资源包](runtime-architecture.md#制作与验证离线资源包)。
- 词预测和拼写模型依赖 WX05。带这些模型的资源包无法只把长句模型降为 WX01。首字母、混合键和部分九键文件涉及配套词表，仍通过整包更新。iOS 按最终组合核算 42 MiB 预算，整词索引另计。格式检查不能判断新模型的预测质量，关联表应由同一批兼容数据生成。
- 三种 TSV 词表均采用 UTF-8，无标题行。每行写键、词条、非负整数权重，按键的 UTF-8 字节顺序升序排列。五笔键为 1 到 4 个小写英文字母，生僻字表支持小写字母和数字 2 到 9。联想词表的键使用上下文文本。词条非空，最多 256 字节。

## 用命令行试验

以下示例从仓库根目录执行，适用于提供 `prelude-settings` 的系统。先使用临时 Linux 用户目录，避免影响正在使用的输入法。要让已运行的输入服务看到切换，设置程序和输入服务必须使用同一用户目录。

```sh
out="$(mktemp -d)"
export XDG_DATA_HOME="$out/profile"
python3 -B platforms/prepare.py "$out/base" --data data --utilities

prelude-settings extension layout check extensions/examples/reach.tsv
prelude-settings extension style install extensions/examples/lagoon.tsv
prelude-settings extension style list
prelude-settings extension style active
prelude-settings extension style pause
prelude-settings extension style activate lagoon
prelude-settings extension style remove lagoon

prelude-settings prediction catalog
printf 'wq\t扩展测试\t10\n' >"$out/test-wubi.tsv"
prelude-settings prediction set wubi "$out/test-wubi.tsv" "$out/base"
prelude-settings prediction parts
prelude-settings prediction status
prelude-settings prediction unset wubi "$out/base"
```

- `extension layout` 和 `extension style` 使用相同的子命令。`check` 只验证文档格式并打印标识、版本、名称和摘要，不创建配置。`install` 还会检查本地版本和容量，成功后立即选中。`active` 输出完整的所选 TSV，暂停时输出为空。`reset` 清空指定类型的全部条目，可用于修复损坏的目录。
- `prediction catalog` 每行显示标识、名称、格式和单项摘要，`-` 表示沿用基础包。`parts` 只列出已选单项。`status` 重新核对已选文件并返回当前组合的标识。
- `set` 与 `unset` 的最后一个参数是应用随附的数据目录，用于在没有自选整包时校验最终组合。实际安装中要指向**当前版本的随包目录**，例如 Linux 的 `share/prelude`。`prediction install 目录` 导入完整包，`prediction restore` 清除所有单项和整包选择。
- 选择文件后会保存私有副本。删除、改名或重新编辑来源文件不会改变已安装版本。替换失败时原选择继续生效。不要直接改写应用的内部目录。

## 验证与故障排查

1. **导入失败**。核对首行格式、制表符、文件大小、末行换行、版本和文件类型。对照上表检查资源依赖。文件摘要用于核对内容，无法确认作者身份。
2. **键位未变化**。先结束当前组合并抬起手指，确认文档包含正在使用的输入方式和按键。iOS 还要重新打开键盘，并确认宿主和扩展使用同一共享目录。
3. **当前组合仍显示旧词**。旧组合保留启动时的资源，支持继续输入和撤销。等后台加载完成后，再开始一段新输入。导入提示失败时可以单独恢复相关项。
4. **更换后想恢复**。只恢复目标文件或暂停相应的键盘扩展即可。无需清空用户数据。

工程中的 `extensions/cases.tsv` 由 Java 和 Rust 共同读取，覆盖成功和拒绝案例。可以用 `python3 -B platforms/tests/extensions.py /path/to/prelude-settings /path/to/prepared-data` 在临时目录中复测所有示例和该版本可用的预测文件。更多技术说明见[资源切换与各端架构](runtime-architecture.md)。
