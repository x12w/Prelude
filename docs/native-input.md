# 闻弦 · 桌面与 iOS 预览版

**本地扩展**　[导入与恢复指南](extensions.md)介绍如何更换候选窗配色、在 iOS 切换键位，以及单独更换预测模型和词库。

**第一次使用**　先看[桌面版使用指南](desktop.md)和[实测范围](desktop-validation.md)。Linux、Windows、macOS 的图形设置都可以试打、管理输入方式和轮换顺序、分开设置预测、更新语言资源、挑选兴趣词库、手写识字与调整外观。已启用输入法时按 `Ctrl + Shift + F10` 打开。

**更换中文模型和词库**　桌面设置打开「预测引擎 → 通用设置 → 中文预测资源」，iOS 宿主打开「资源 → 导入手机资源包」。选择含 `prediction.sha256` 的可信文件夹，当前组合保留原有候选。制作资源、切换时机和恢复步骤见[资源切换指南](runtime-architecture.md)。

新构建的拼音资源还包含[日常对话与近期用语](dialogue-prediction.md)。例如可用 `wzaidtshang` 找“我在地铁上”，输入 `shoucuo` 可以在同音词中找“手搓”。已有安装需更新引擎和对应资源。

中文拼音的[常用字词调频](common-frequency.md)在构建 `pinyin.bin` 时合并。完整拼音和九键还会查询 `exact-zh.bin` 中的[整词与分段读音](builtin-data-formats.md#12-全拼和九键整词索引-exact-zhbin)。更新源码后请重新准备对应平台的资源。英文预测参数和五笔码表保持原状。

桌面和 iOS 在重排无上文的完整拼音时，还会核对同音词。例如输入 `wendingqi`，如果模型已经把“稳定期”排在第一，精简词典里只有“稳定器”也会保留原首选。`prediction/homophones.txt` 随引擎编译，只用来保护模型已有的候选。更新基础词典后可用 `training/words/common/homophones.py` 重新生成，详见[简拼与全拼回归记录](initials-ranking-2026-12-26.md)。

在普通文本框中输入 `nihao` 或 `nh`，按空格上屏“你好”。试试 `xi'an` 分开音节、`nihoa` 纠正相邻字母错序，或在“人工”后输入 `zhineng` 查找“智能”。iOS 在键盘左上角切换拼音、九键、五笔 86 和英文。

预览目录中的 `SHA256SUMS` 可用于核对文件。`Prelude-Native-Source.zip` 包含独立构建所需的源码和资源。桌面包已包含增强模型，运行不需要 Python、显卡或网络连接。安装只需选择自己正在使用的平台和输入法框架。原生包仍使用独立的 0.1.0 预览版号。

| 平台 | 从哪里开始 | 验证范围 |
| --- | --- | --- |
| Linux / Ubuntu 24.04 amd64 | 默认安装 `prelude-ime-*.deb`，Fcitx 5 和 IBus 插件单独提供 | 在隔离的 Ubuntu 24.04 环境中构建和测试，其他发行版按本机依赖重新构建 |
| Linux / NixOS | [导入闻弦模块](nix.md)，选择 `type = "prelude"` | 独立服务在虚拟 KWin 6.8 会话及 Xvfb 中实测 GTK 3/4、Qt、Kate、Konsole 和 xterm 的 XIM 输入 |
| Windows x64、x86 | `Prelude-Windows.zip` | 在 Wine WoW64 下用 COM 测试宿主分别加载两种位数的 DLL。未在原生 Windows 桌面实测 |
| macOS 12 及以上 | `Prelude-macOS.zip` 或 `Prelude-Xcode.zip` 中的 `PreludeMac` 方案 | macOS SDK 交叉编译并链接 Intel 和 Apple 芯片双架构，尚无 macOS 实机输入测试 |
| iOS / iPadOS 15 及以上 | Xcode 工程的 `Prelude` 方案 | arm64 真机、arm64 和 x86_64 模拟器核心静态库。UIKit 代码用 Mac Catalyst SDK 编译检查，仍需 Xcode 签名与设备测试 |

Windows 包未签名，已在 Wine 下检查两种位数的图形程序和输入服务。macOS 的预览程序仅有本地临时签名，未公证。Xcode 包含源码、各架构预编译核心及资源。所有预览包供本地试用。

## 电脑键盘

| 操作 | 按键 |
| --- | --- |
| 图形设置 | `Ctrl + Shift + F10` |
| 全部已启用的输入方式 | `Ctrl + Shift + F9`，数字或点击切换，Esc 取消并返回组词 |
| 轮换快捷列表 | `Ctrl + Shift + G`，列表和顺序可修改 |
| 表情与符号检索 | 无组词时按 `Ctrl + Shift + ;`，键入关键词，Esc 退出 |
| 剪贴板候选 | `Ctrl + Shift + F11`。需先启用，Linux 需 `xclip` 或 `wl-paste` |
| 拼音和五笔 86 切换 | `Ctrl + Shift + F12`。部分键盘还需按 Fn。macOS 菜单也可切换 |
| 切换英文直通 | 单按 Shift，再按返回上次输入方式。Fcitx 5 默认备用切换键也可切到系统键盘 |
| 开关英文预测 | `Ctrl + Shift + E`。逐键写入。输入 `good mor`，点选 `morning` 或按 Tab 补全并加一个空格。空格、标点和数字均保留原拼写 |
| 中文选词 | 空格确认高亮项，数字 1～9 或鼠标选本页对应项。每页最多 9 项 |
| 中文候选和翻页 | ↑、↓、Tab、Shift + Tab 移动高亮。Page Up、Page Down 或 `-`、`=` 翻页 |
| 修改组词 | ←、→、Home、End 移动拼音光标，Backspace、Delete 编辑。单引号分词 |
| 分段选择 | 输入 `jintianwanshangchishenme`，可先选「今天」或「今天晚上」再继续。开启退格撤销选词时，可逐段返回 |
| 原码和取消 | 回车保留已经选好的字及剩余原码。Esc 放弃当前组词 |
| 标点 | `Ctrl + .` 切换中文与英文标点。中文下可输入 `，。？！：；（）【】｛｝《》、·～` 和中文引号。`@`、`#`、运算符以及数字后的小数点保留半角 |
| 候选显示 | 仅在输入中结合前文排序和补全。全部上屏、删空或取消后立即收起。没有待选输入时，数字、空格和 Tab 交给应用 |

- 全拼、首字母简拼和混拼可以连用。`nihaom` 可找“你好吗”，`wxhn` 可找“我喜欢你”。用 v 表示 ü，如 `nv` 输入“女”、`lvyou` 输入“旅游”。`lue` 和 `lve` 均可找“略”。
- 补全项会标出剩余拼音。尝试 `niha`、`zhonguo`、`shennme` 和 `nihap`。程序允许补全词尾，或在末词尝试一次漏键、多键、相邻颠倒或 QWERTY 邻键修正。有分词符时关闭纠错。需要原码时按回车。
- 输入完整音节后继续翻页可找低频同音字和补充表里的字，如 `yi` 下的“旖”“燚”。同一个字可以消耗不同数量的按键。带 `s'` 或 `sh'` 等提示的项只取标出的部分，提示本身不上屏。五笔输入 `wqvb` 可选“你好”或“您好”，四码只有一个精确结果时自动上屏，例如 `lgyi` 输入“国”。
- 长句可以按词选，也可以一个字一个字选。例如输入 `juyixibaoxianmo`，先选“聚乙烯”，剩下 `baoxianmo`，再选“保鲜膜”。如果第一段选错，开启退格撤销选词后按 Backspace 恢复原拼音。
- 中文拼音和九键最多保留 256 键的草稿，包含已选片段的原码。每次只预测开头最多 64 键。选出一段，后面的按键就会进入下一轮预测。达到 256 键后继续打字，有已选片段时先上屏其中最早的一段，否则会按当前候选结束这一串。英文词典和模型支持[独立检查、安装、恢复](english-resources.md)。

## 未完成的输入

桌面设置中的 **仅在候选栏显示原始输入** 控制拼音、五笔、日语和韩语组词时的显示位置。Linux 和 macOS 默认行内显示，Windows 默认只在候选栏显示。开启后，未确认的内容与光标保留在候选栏内，输入框只接收最终确认的文字。回车保留已选的部分和剩余原码，空格选词，Esc 取消。没有候选时也能查看、编辑和提交原码。英文逐字输入和直通布局沿用原先行为。

Linux 可用 `prelude settings panel-preedit on` 开启，`off` 关闭，省略参数查看当前值。对应的桌面偏好为 `desktop-v1.json` 中的 `panelPreedit`（0 或 1）。Windows 关闭后会请求 [TSF 临时组词](https://learn.microsoft.com/en-us/windows/win32/api/msctf/nf-msctf-itfcontextcomposition-startcomposition)。有选区、应用拒绝临时组词或处于私密输入环境时，仍使用候选窗。密码框保持直通。

「切换输入方式」与「收起键盘或结束组词」分别设置。假设先选了「你」，还剩 `hao`，可以保留「你好」「你hao」或「你」。两个设置初始都用首选。已确认的文字会保留。

| 选择 | Linux 或 Windows 命令 | 结果 |
| --- | --- | --- |
| 首选上屏 | `prelude settings switch first` | 切换时采用第一项 |
| 原文上屏 | `prelude settings switch raw` | 切换时保留剩余编码 |
| 舍弃剩余输入 | `prelude settings close discard` | 结束时只保留选好的部分 |

`switch` 和 `close` 均接受 `first`、`raw`、`discard`。省略最后的参数可查看当前选择。Windows 上将以上命令中的 `prelude settings` 换成解压目录内的 `.\prelude-settings.exe`。macOS 在输入法菜单设置，iOS 在宿主应用选择。[英文预测](english-resources.md#桌面和-ios)逐字写入，切换或收起时保留原拼写。

**退格撤销选词**默认开启。输入 `ni'hao` 选了「你」，再输入 `m`，按退格可恢复 `ni'haom`。每次撤销一段，保留分词符和后续编辑。整句上屏后，退格照常删除文字。

- Linux 使用 `prelude settings undo-pick off` 关闭，使用 `prelude settings undo-pick on` 打开。Windows 对应 `.\prelude-settings.exe undo-pick off` 和 `.\prelude-settings.exe undo-pick on`。省略参数可查看当前开关。
- macOS 在输入法菜单勾选「退格撤销选词」。iOS 在宿主应用的「未完成的输入」中设置。

只有当前输入框仍有效、前端明确报告了操作，才能处理草稿。Fcitx 5 的备用切换键和轮换归入切换，主触发键关闭和明确停用归入关闭。IBus 在仍有焦点的停用事件中按关闭处理。macOS 响应系统请求结束组词，iOS 可从键盘菜单收起。Windows 支持输入法内的模式切换。系统地球键、进程退出、切换焦点或直接卸载输入服务可能没有可靠的结束事件，此时清理未确认部分，避免跨输入框提交。

## Linux

### 全桌面独立服务

默认使用[闻弦独立服务](portability.md#不经过-fcitx-的全桌面输入)，无需安装 Fcitx 或 IBus。未设置其他输入法的 Plasma 桌面安装系统包后重新登录即可。安装到个人目录或从原输入法主动切换时，运行一次 `prelude service enable`，然后重新登录。无需逐个启动应用。

普通终端默认沿用桌面输入。图形设置的「终端输入」页和 `prelude tui settings` 共用自动启用开关及终端外观。开启后，[新开的本地终端和窗格](portability.md#自动接入新终端和窗格)可以直接使用 TUI。也可以在当前终端运行 `prelude tui start`，按 Ctrl+空格切换中文与直通。离开窗格或退出 TUI 后，图形输入自动恢复，桌面原有的中英文状态不变。两者默认共用 `prelude serve`，各自保留拼写。用 `prelude tui --styles` 预览终端样式。

`prelude status --json` 查看服务已接通的接口。`prelude status --input` 报告设置程序实际使用的 Qt 模块和当前 GTK 环境。`prelude service disable` 可撤销登录设置。

下文「Fcitx 兼容版」是可选的旧版 `prelude-service`，它保留 Fcitx 核心库与插件。Nix 用 `prelude-with-addons` 构建，NixOS 选择 `backend = "compat"`。

详见[独立服务和终端接入](portability.md)。`prelude tui` 支持 Linux 虚拟控制台，`prelude run` 可让单个 Qt 6 或 GTK 3 / 4 程序直接连接独立服务。在 KDE 里若只有某些软件的切换框或候选样式没有生效，先[检查实际加载的客户端](portability.md#kde-应用显示了另一套候选框)。

闻弦拼音在兼容版、Fcitx 5 和 IBus 中会先显示输入的字母，再在后台计算候选。连续编辑时，只保留每个输入框最新的待计算内容。按空格、数字选词或翻页会使用当前拼音的结果。按回车交给应用原文，按 Esc 可立即取消。切换焦点、进入密码框或修改隐私设置后，旧结果不能再选词或写入新输入框。

兼容版托管的 Fcitx 拼音和双拼也会把未确认的拼音标为临时文字。输入框重建时，支持此标记的客户端不会自动提交拼音尾串。

<a id="独立版试用"></a>

### Fcitx 兼容版

1. 从应用菜单打开「闻弦」，或运行 `prelude`。点击「点此试打」，输入 `nihao` 后按空格。试打使用本地引擎，不会切换系统输入法。
2. 在 KDE Plasma 6 的 Wayland 会话里，先完成当前输入框里的组词，再点「启用兼容版」。闻弦备份 KWin 的输入法选择，再请 KWin 启动 `prelude-service` 并交付 Wayland 输入接口。若约 10 秒内没有检测到服务就绪，应用会尝试恢复原设置。关闭窗口后仍可输入。
3. 打开「系统与快捷键」，点击「在这里测试当前系统输入法」。这是实际使用系统输入法的 Qt 文本框，离开此页会清空内容。需要时按 `Ctrl + 空格` 切换中文。输入 `rengong` 后按空格，选中「人工」时候选窗收起。继续输入 `zhineng`，就能选「智能」。单按 Shift 切换英文直通。
4. 在「短语与记录 → 个人短语」保存简码和短语，例如 `yx` 对应「有空再聊」。全键拼音输入完整简码后，个人短语排在首位。隐私模式暂停使用个人短语和前文。试打不会增加学习次数。实际选词学习需在「预测引擎」中开启。
5. 想切回去时，打开「系统与快捷键 → 恢复原输入法」。也可在 KDE 系统设置的「虚拟键盘」中直接选择原来的输入法。卸载前请先切回去，再移除软件包或启动入口。

兼容版将闻弦引擎直接编入服务，动态链接 Fcitx 5 核心库并复用其 Wayland、D-Bus、XIM 等模块。运行时由同一个进程提供 `org.wenxian.Prelude.Service` 和 `org.fcitx.Fcitx5`。无需加载旧版 `libprelude.so`。请勿同时自启另一个 Fcitx 5 进程。桌面原有的 GTK、Qt 输入模块和 `XMODIFIERS=@im=fcitx` 可继续使用。

- **KWin 原生输入**由合成器负责焦点、按键、光标位置和文本提交。闻弦候选窗支持鼠标选词、翻页、横竖排和深浅色。定位异常时可在「键盘外观」中关闭「闻弦候选窗」。
- **Qt、GTK 直连**继续由应用定位弹窗。配套的 Qt 5、Qt 6、GTK 3 和 GTK 4 输入模块与原生窗口复用相同的排版和绘制代码。NixOS 模块和 `prelude-with-addons` 自带这些模块。升级后请重新打开应用。使用兼容版托管的 Fcitx 拼音和双拼也支持候选栏内组词，选词和上屏规则由对应引擎决定。
- **X11** 下，先退出原有的 Fcitx 5，再在闻弦中点「启动服务」。可用「停止服务」释放接口。XIM 等无法可靠提供前文的应用只提供可安全追加的英文补全。Qt 客户端若暂时撤回修改正文的能力，也可能只提供追加补全。
- **其他桌面**的 Wayland 输入接口和启动方式各异。应用只对 KWin 提供自动切换。GNOME 等环境可继续选择下文的框架版。

兼容版把外观、隐私与旧版简码写到 `$XDG_CONFIG_HOME/prelude/desktop.json`，短语以明文保存。KWin 备份位于同目录的 `previous-input-method.json`。兼容模块使用 `$XDG_CONFIG_HOME/prelude/compat/` 和 `$XDG_DATA_HOME/prelude/compat/`，可读取已有的 Fcitx 5 配置作为初始值。首次加载设置失败时，应用保留原文件并开启隐私模式。未设置 XDG 路径时使用 `~/.config` 和 `~/.local/share`。原有的退格撤销、切换及关闭行为继续与 `prelude settings` 共用。

### 候选窗外观

打开「键盘外观」选择明暗模式、样式和强调色。默认保留自选颜色，也可以打开「按样式记住颜色」，分别设置每款样式的强调色。要恢复配套颜色，点「恢复推荐色」。上方的「晚霞」是外观示例，可以点击候选或翻页，不会向应用提交文字。[查看外观页](images/desktop-linux-looks.png)

| 样式 | 推荐色 | 原生候选窗 |
| --- | --- | --- |
| 磨砂透明 | 海洋蓝 | 背景柔化，当前选中项使用强调色 |
| 液态玻璃 | 紫藤 | 面板有弧形亮边，选中项采用胶囊形 |
| 机械键帽 | 青竹绿 | 可用数字选词时显示立体序号，按下时下沉 |
| 高对比 | 石墨灰 | 黑白实底、粗体与加粗边框 |

[第二辑八款样式](keyboard-appearance.md#第二辑)也可单独选配强调色。

- **试打**　在「试打与输入」输入 `wanxia`。切到「外观」改配色，再回来可以接着选词。输入框内容只在试打窗口内使用。字号可设为 10 至 22 pt。横排空间不足时自动换行，竖排的大字号列表会随方向键滚动。
- **系统输入**　KWin 原生候选窗和试打共用排版、点击和翻页区域。按住后移出原选项再松开可取消。真实候选由引擎生成，可能与外观示例不同。[查看 KWin 150% 缩放下的真实候选窗](images/appearance-linux-candidates.png)
- **透明效果**　预览取自内置山水图。实际背景模糊由合成器处理，闻弦不截取应用画面。开启「减少透明度」、处于隐私或敏感输入环境、系统停用模糊或缺少对应协议时，候选窗使用实色。密码框直接透传。
- **兼容窗口**　配套 Qt、GTK 模块和兼容版私有 ClassicUI（含 XIM）复用候选栏排版，使用实色背景。关闭「闻弦候选窗」后，兼容版会让当前框架或客户端按自己的兼容样式显示。其他 Fcitx 5 进程、IBus、自带输入模块的应用或无法访问配套模块的沙盒可能使用自己的主题。

已有的 `desktop.json` 可直接使用。未指定样式和强调色时默认磨砂透明与海洋蓝。新字段 `style` 和 `accent` 保存稳定的名称，`reduceTransparency` 保存布尔值。`rememberAccent` 和 `savedAccents` 保存按样式选色的开关和颜色名称。旧的明暗模式、排列方式、个人短语和隐私选项会保留。材料与配色定义见[外观色表](../platforms/linux/desktop/theme/catalog.json)。

### Ubuntu 24.04

在生成的 DEB 目录中，安装全桌面输入、设置和终端可执行 `sudo apt install ./prelude-ime-*.deb`。请使用只包含同一版本、适配本机架构的软件包目录。默认推荐中文字体。若系统禁用推荐依赖且缺少中文字形，请另装 `fonts-noto-cjk` 或现有的中文字体包。重新登录后运行 `prelude status --json`。GNOME Wayland 可在「系统与快捷键」点击「启用 GNOME 扩展与原生输入」。[各桌面说明](portability.md#在各桌面启用)列出了扩展版本与 Sway 启动方式。

仅需终端时安装数据、命令行和本地服务包。以 amd64 为例，需要单个图形程序接入时再执行最后两行。

```sh
sudo apt install ./prelude-ime-data_*_all.deb ./prelude-ime-cli_*_amd64.deb ./prelude-ime-local_*_amd64.deb
prelude tui
sudo apt install ./prelude-ime-direct_*_amd64.deb
prelude run --temporary -- kate --block -n --startanon
```

**可选的桌面框架插件**。想沿用原有的 Fcitx 5 或 IBus 时，使用[插件构建](#fcitx-5-与-ibus-插件)生成的包。

安装后可在应用菜单搜索「闻弦」，或运行 `prelude`。随插件安装的图形设置不会再启动一套独立输入服务。剪贴板功能默认关闭，使用时需有 `xclip` 或 `wl-clipboard`。

本地预览包默认版本为 `0.1.0~preview7`。如分别发布独立服务和只含兼容插件的两套包，可用 `PRELUDE_DEB_VERSION` 区分版本。两套包的设置工具接入方式不同，请按选定的方案安装同版本的依赖。升级时请将数据包、设置工具及已安装的插件一起更新。如同时安装了两个插件，需把两个插件放进同一条安装命令。

检查桌面正在使用 Fcitx 5 还是 IBus，在 `deb/` 目录运行对应的一条命令。

```sh
# Fcitx 5
sudo apt install ./prelude-ime-data_*_all.deb ./prelude-ime-cli_*_amd64.deb ./prelude-ime-tools_*_amd64.deb ./fcitx5-prelude_*_amd64.deb

# IBus
sudo apt install ./prelude-ime-data_*_all.deb ./prelude-ime-cli_*_amd64.deb ./prelude-ime-tools_*_amd64.deb ./ibus-prelude_*_amd64.deb
```

保存正在编辑的内容，重新登录桌面。在 Fcitx 5 配置工具里添加“闻弦 / Prelude”。使用 IBus 时在 GNOME 的“键盘 → 输入源”或 `ibus-setup` 的中文列表中添加“闻弦”。框架提供候选面板、选词和光标附近的预编辑显示，显示效果会随桌面和主题而异。

卸载时先从列表移除输入法，再用 `sudo apt remove fcitx5-prelude` 或 `sudo apt remove ibus-prelude`。两种框架都不用后可移除 `prelude-ime-tools`。独立服务也不用后再移除 `prelude-ime-desktop`、`prelude-ime-direct`、`prelude-ime-local`、`prelude-ime-cli` 和共享的 `prelude-ime-data`。其他发行版可从源码构建，避免混装不同发行版的动态库。

### NixOS

含训练集或没有 Git 元数据的工作目录请使用 `nix develop -f nix/local.nix devShell` 或 `nix build -f nix/local.nix default`，避免 Nix 整体导入目录。

使用 flakes 时，导入 `inputs.prelude.nixosModules.install` 即可选用独立服务。Plasma 6 提供原生 Wayland 接入，Qt 优先使用配套模块，GTK 默认使用原生输入。个人配置优先。参见[闻弦的 Nix 与 NixOS 配置](nix.md)。

#### 不使用 flakes 的旧版构建方式

Nix 默认构建独立服务及图形设置。设置 `withSettings = false;` 可省去界面。

在完整源码目录里构建默认独立服务包。保留生成的链接以便下次登录时 KWin 仍能找到它。

```sh
nix-build -o result-prelude -E 'let pkgs = import <nixpkgs> {}; in
  pkgs.callPackage ./platforms/linux { }'
./result-prelude/bin/prelude service enable
./result-prelude/bin/prelude
```

也可将上面的包加入 `environment.systemPackages`。如需在已有 Fcitx 5 系统里同时保留旧插件供回退，可以这样配置。此例假设完整源码目录与配置文件同级，目录名为 `Prelude-Native-Source`。

```nix
{ pkgs, ... }:
{
  i18n.inputMethod.fcitx5.addons = [
    (pkgs.callPackage ./Prelude-Native-Source/platforms/linux {
      withFcitx5 = true;
    })
  ];
}
```

使用 IBus 时将包加入 `i18n.inputMethod.ibus.engines`，参数改为 `{ withIBus = true; }`。要构建内嵌旧运行时的桌面应用，请另用 `{ withDesktop = true; }`，通过 `compatAddons` 选择兼容插件。

## Windows

先解压并以普通用户运行 `PreludeSettings.exe` 即可试打，无需注册或管理员权限。同目录的 `prelude-settings.exe` 用于命令行操作。以下步骤用于实际启用系统输入。

1. 完整解压 `Prelude-Windows.zip`。将 `Prelude-Windows` 目录放到稳定、普通用户不能改写的位置，例如 `C:\Program Files\Prelude-Windows`。保留两个 DLL、`PreludeServer.exe`、`data` 子目录和脚本之间的相对路径。
2. 在管理员终端运行该目录中的 `register.cmd`。64 位 Windows 同时注册 x64 和 x86 组件。脚本注册输入服务，并允许应用容器读取两个 DLL，输入语言和默认键盘仍由用户选择。
3. 打开系统“时间和语言 → 语言和区域”，在“中文（简体）”的语言选项中添加“闻弦输入法”。重新打开目标程序，使用 Win + 空格切换。必要时退出登录再进入。
4. 卸载前切换到其他输入法，在语言选项中移除闻弦，再以管理员身份运行原目录中的 `unregister.cmd`，它也会结束后台的 `PreludeServer.exe`。关闭仍加载 DLL 的程序之后才可移动或删除目录。

所有程序共用一个[后台服务](portability.md#windows-的共享服务)，由第一个使用闻弦的程序启动。组词和候选显示在随插入点移动的浮窗里，确认后经 TSF 编辑会话写入选区。已声明支持商店应用，但尚未在真实 Windows 上验证，未签名的 DLL 也可能被系统拦下。同样未验证 ARM64 原生程序与远程桌面。

## macOS 和 iOS

解压 `Prelude-Xcode.zip`，用 Xcode 打开 `Prelude.xcodeproj`。这个压缩包已含各架构静态库和资源。以下命令均在工程所在目录执行。

### macOS

本地预览也可解压 `Prelude-macOS.zip`，将 `Prelude.app` 放到 `~/Library/Input Methods/`。用输入法菜单里的「闻弦设置…」或运行 `"$HOME/Library/Input Methods/Prelude.app/Contents/MacOS/Prelude" --settings`。应用采用[支持显示界面的代理进程配置](https://developer.apple.com/library/archive/documentation/General/Reference/InfoPlistKeyReference/Articles/LaunchServicesKeys.html)，设置与输入服务分别启动。若系统限制未公证的本地程序，可从下方工程自行构建。

```sh
xcodebuild -project Prelude.xcodeproj -scheme PreludeMac -configuration Release \
  -derivedDataPath build/mac build
mkdir -p "$HOME/Library/Input Methods"
ditto "build/mac/Build/Products/Release/PreludeMac.app" \
  "$HOME/Library/Input Methods/PreludeMac.app"
```

退出登录再进入，在系统设置的键盘输入源中添加闻弦。开发构建使用本机临时签名。升级前先切换到其他输入源并退出正在运行的旧版。卸载时移除该输入源，再移走上面的应用包。未提供开发者签名或公证安装包。

### iPhone 与 iPad

1. 选择 `Prelude` 方案。真机运行时给 `Prelude` 和 `PreludeKeyboard` 选择同一个开发团队，在项目构建设置里把 `PRELUDE_IOS_ID` 设为自己的唯一标识。扩展自动使用它加 `.keyboard`。为两个目标注册同一 App Group `group.$(PRELUDE_IOS_ID)`，用以共享英文更新、组词设置和键盘外观。无共享目录时，可在键盘菜单里调整第二辑的外观。
2. 运行宿主应用，在“设置 → 通用 → 键盘 → 键盘 → 添加新键盘”中选择闻弦。扩展不要求“允许完全访问”。回到宿主的试打区，通过系统地球键切换。
3. 拼音键盘点“分词”断开音节。九键拼音用 2～9 输入，1 分词，`64426` 可找“你好”。点选候选或按空格确认，“原码”保留编码，× 取消。候选条可横滑，箭头翻页。上屏后的联想需要点选，空格仍输入空格。
4. 长按退格连续删除，横滑空格或组词行移动光标。英文键盘点一次 Shift 临时大写，双击锁定。菜单可选英文预测或直通。数字、网址和邮箱输入框临时切换布局。移除键盘后可卸载宿主应用。

九键完成一段输入后，可以点选联想词，也可以直接按 2～9 开始下一段。候选栏里的左右箭头可以继续翻页找低频字。

中文键盘的数字页和符号页使用中文标点，如 `，？！（）【】`。小数点和 `@ # % & * + - /` 等符号保留半角，英文键盘仍使用英文标点。

仅编译模拟器版本可运行以下命令。

```sh
xcodebuild -project Prelude.xcodeproj -scheme Prelude -configuration Debug \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
```

## 输入范围与隐私

桌面支持全拼、五笔 86、英文直通与英文预测，按需扩展七个语言包。桌面手写是设置中的本地识字板。系统键盘以实体按键为主，未移植 Android 的自由拖动键盘、悬浮分体和按键手势。iOS 键盘沿用全拼、九键、五笔和英文，宿主分为试打、输入、外观和资源四页，可管理中文预测与英文资源。

- 组词和上下文属于当前输入会话，临时前文最多 64 个字符。切换输入框或隐私级别时清理组词、候选和前文。宿主不提供光标前文字时，长上下文联想可能较弱。
- 当系统明确标记密码或安全输入时，桌面端放行按键。Linux 和 Windows 另对明确标记的敏感或私密输入框停用前文读取。宿主未正确告知字段类型时，输入法无法自行识别全部敏感内容。
- 输入服务离线运行。选词学习、剪贴板和验证码提取默认关闭。启用后只在明确请求时读取剪贴板，选词学习只在主动选择整词并成功上屏后记录编码、词条、次数和时间。[数据位置、限制与导出](desktop.md#隐私与数据位置)。
- 由图形设置、命令行或 iOS 宿主按需下载资源，键盘只读取通过校验的文件。训练只使用项目既有训练分区。词库、五笔和训练用中文数据的许可说明见随包 `THIRD_PARTY_NOTICES.md`。LCCC 原始对话的商业使用权限尚未明确。


## 桌面预测

桌面增强版和 iOS 轻量版共用输入状态机。拼音树同时保留全拼、声母和未输完的最后一个音节，按读音切分、词频、前文和整句概率共同排序。每次只把当前页交给系统，完整拼音的低频同音字用独立列表保留，避免被整句搜索截掉。

| 模块 | 轻量版 | 桌面增强版 |
| --- | --- | --- |
| 整句搜索 | 每个中间位置保留 6 条路径 | 通常保留 24 条。长串纯声母有专用模型时，原搜索保留 6 条无上文或 10 条有上文路径 |
| 汉字语言模型 | WX01 三元模型，约 2.5 MiB | WX05 五元模型，约 23.2 MiB。用最近 4 个字估计下一个字，未见组合退回短上下文 |
| 上下文排序与补全 | 搭配表和汉字模型 | 加入 PWW1，6 层、6 个注意力头、宽度 192，最多读取 64 字，预测 16,382 个汉字或词。组词期间复用相同前文的计算结果 |
| 按键模型 | 关闭 | PSP1，4 层双向 Transformer，宽度 192，约 228 万参数，量化后 2.26 MiB。结合最近 8 个汉字和当前编码，判断各键更可能开始一个汉字，还是继续前一个音节 |
| 整句简拼 | 词典与三元模型 | 加入 PIN1，6 层、宽度 192，以已解出的前两个字辅助后续位置，保留多音字的合法读音 |
| 英文 | 内置 PLE1 词典、搭配、候选和按键模型，支持按需更新 | 相同的资源，支持 Shift 直通、英文预测和补全 |
| 补充词表 | 11,915 条单字读音，含九键映射 | 586,838 条单字和词组读音，按完整拼音查找 |
| 资源目录大小 | 约 18.4 MiB | 约 63.7 MiB |

键盘模型只在 8 键及以上、含元音且未手动分词的字母输入中启用。日常短码和纯声母受它的帮助较少。词库仍决定拼音与候选能否匹配，五笔走独立查表路径。所有推理在 CPU 上完成。Windows 的所有程序共用后台服务持有的一份资源。表中为文件体积，内存占用另计。

### 预测效果

用项目既有中文 `test` 分区，在同一原生实现上切换配置，每组运行 42,262 个查询。每个测试目标都单独给出前文，无个人词库。命中要求候选与目标完全相同，且消费全部已输入编码。“前三”表示目标在第 1～3 个候选中。下表是 LCCC 长聊天位置和聊天整句的结果，比较对象为新内核的轻量配置。不能据此推断 Android 成品键盘的效果。

| 任务 | 样本量 | 轻量首选 | 桌面首选 | 轻量前三 | 桌面前三 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 未打字时联想下一词 | 3,536 | 9.7% | 23.4% | 17.6% | **34.8%** |
| 输入一半拼音补全词 | 3,438 | 33.0% | 40.2% | 45.8% | **61.3%** |
| 单词完整拼音 | 3,536 | 87.2% | 90.1% | 95.5% | 95.9% |
| 整句全拼 | 512 | 54.3% | 59.2% | 72.1% | **77.3%** |
| 整句混拼 | 512 | 15.8% | 19.5% | 24.2% | 32.6% |
| 整句首字母简拼 | 512 | 0.98% | 6.25% | 2.54% | 9.57% |

半拼取编码长度的一半并向下取整，跳过不足 2 键的目标。全拼整句首选的字符错误率从 7.06% 降到 6.25%。长句纯声母仍有大量歧义，建议在关键位置补一两个完整音节。各类文本差别明显。旅行领域 343 句全拼中，桌面前三命中 323 句。日常领域样本只有 42 句，命中 32 句。不同来源的分数不能直接当作实际使用时的命中率。

| 逐项增加计算量 | 全拼整句前三 / 512 | 混拼整句前三 / 512 | 下一词前三 / 3,536 |
| --- | ---: | ---: | ---: |
| `light`，轻量资源和 6 路搜索 | 369 | 124 | 624 |
| `wide`，改为 24 路 | 375 | 127 | 624 |
| `five`，使用桌面词表和 WX05 | 382 | 155 | 802 |
| `words`，再加 PWW1 | 382 | 157 | 1,231 |
| `desktop`，再加 PSP1 和 PIN1 | 396 | 167 | 1,231 |

表中的下一词任务是对模型能力的离线评测。桌面端在用户继续输入时使用词预测网络参与排序，空输入时不显示下一词。按键模型对长句排序有帮助，短词的首选率变动很小。所有来源、配置、任务的原始命中数和首选字符错误率都保存在源码包的 `docs/native-evaluation.tsv`。一条样本生成多种输入方式，计数之间有重叠。

另取 8,049 个无上文的聊天首句，桌面整句简拼前三从改动前的 692 增至 1,127。897 个有上文的整句简拼前三从 233 增至 334。日常词和短语的 5,772 个连按样例中，前三从 3,444 增至 3,618。样本组成和限制见[长简拼回放](cold-initials.md)。

### 逐键耗时与回归检查

在 Linux x86_64、Ryzen 9 7945HX 上锁定一个逻辑 CPU，以 Release 程序逐键重放上述 512 个全拼句，共 17,851 次按键。每句新建会话，表中不含框架和绘制开销。两种配置的首选与前三命中数都与整串查询一致。

| 本次测量 | 轻量版 | 桌面增强版 |
| --- | ---: | ---: |
| 一次资源加载 | 39.9 ms | 118.2 ms |
| 首键 P50 / P95 | 0.09 / 0.14 ms | 2.74 / 4.23 ms |
| 后续键 P50 / P95 | 0.66 / 1.47 ms | 4.07 / 8.94 ms |
| 后续键 P99 | 1.87 ms | 11.27 ms |

- 主表 15,762 条单字读音、补充表 11,915 条单字读音及其对应九键、87,461 条五笔记录都能找到消费完整编码的候选。读音计数包含多音字。
- 在同一批 8,129 个常用词上合成一次内部按键错误，桌面版前三命中率分别为连按 98.1%、多键 95.8%、漏键 65.8%。相邻交换去掉不改变编码的情况后剩 8,112 例，命中率 96.3%。正确拼写的首选命中数与扩展纠错之前相同，均为 7,267。这组数据来自词典，用于诊断纠错，不属于留出测试。
- 用 ONNX Runtime CPU 对照词预测网络。在 8,209 个验证位置中，两端有 2 个位置均无预测，其余 8,207 个位置的前三项及其顺序全部相同。最高 10 项顺序一致的有 8,204 个位置，量化和运算顺序会造成细小的概率差。

## 从源码构建

解压 `Prelude-Native-Source.zip` 并进入根目录，下面所有路径均相对于源码根目录。包内已有源词表、静态资源、训练好的模型、平台代码和测试，编译输入法不需要训练环境。项目工作区里的 `data/` 通常在版本控制之外，只有代码的检出目录需要先恢复这些资源。源码包不含原始对话、训练流和验证、测试文本。

构建使用 Python 3.10 及以上版本的标准库、Rust 1.89 及以上版本、Cargo 和目标平台标准库。Linux 与 Windows 另需 CMake 3.20 及以上版本和 C++20 编译器。平台层通过 `platforms/Cargo.lock` 固定签名验证和解压依赖。离线构建前可先运行 `cargo fetch --locked --manifest-path platforms/Cargo.toml` 填充缓存。应用英文模型在本地执行。

### Linux 编译和测试

默认构建和桌面 DEB 的依赖、安装与会话检查见[全桌面独立服务](portability.md#不经过-fcitx-的全桌面输入)。以下两个小节仅适用于可选兼容方案。

#### 兼容版应用

Nix 构建会自动取得与运行库匹配的 Fcitx 5 源码。直接使用 CMake 时，请解压与 `Fcitx5Core` 版本相同的 [fcitx5 源码](https://github.com/fcitx/fcitx5/releases)，把 `FCITX_SOURCE` 设为源码树的绝对路径。应用把上游通常内置在可执行文件里的键盘模块编译成动态库。CMake 会核对版本，本次测试使用 5.1.23。

额外构建依赖包括 Fcitx 5 核心与模块开发文件、Qt 6.4 及以上版本的 Quick、Controls、DBus 和 Wayland 支持、Wayland 客户端 1.22 及以上版本、wayland-protocols、wayland-scanner、Cairo、Pango、xkbcommon、xkeyboard-config、iso-codes、Expat 和 nlohmann-json。运行时需安装相应的协议模块、ClassicUI、SVG 加载器和中文字体。KDE 的一键切换使用 `kreadconfig6` 和 `kwriteconfig6`。

有 `ext-background-effect-v1.xml` 时构建标准背景效果支持。有 PlasmaWaylandProtocols 的 `blur.xml` 时同时支持旧版 KWin 模糊接口。两者均为可选依赖。构建时从同一份色表生成 C++ 颜色数据与 64 套兼容主题。运行时无需加载外部设计稿。

```sh
prefix="$PWD/build/prelude-stage"
cmake -S platforms -B build/prelude -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$prefix" -DPRELUDE_DESKTOP=ON \
  -DPRELUDE_FCITX_SOURCE="$FCITX_SOURCE" -DPRELUDE_INTEGRATION=ON \
  -DPRELUDE_FCITX5=OFF -DPRELUDE_IBUS=OFF
cmake --build build/prelude --parallel 4
cmake --install build/prelude
ctest --test-dir build/prelude --output-on-failure
export PATH="$prefix/bin:$PATH"
bash platforms/tests/gtk-test.sh desktop
PRELUDE_QT_CLIENT="$PWD/build/prelude/linux/desktop/prelude-qt-test" \
  bash platforms/tests/gtk-test.sh desktop
```

上述客户端测试需要相应的 GTK 3 和 Qt 6 输入模块、Xvfb、xdotool、D-Bus、busctl、fcitx5-remote 和 Python GI。它们检查两个服务名是否属于闻弦进程，以及旧插件是否未加载。直接构建使用系统兼容模块。若模块单独安装到另一前缀，可指定 `-DPRELUDE_COMPAT_PREFIX=/path/to/prefix`。

**兼容版配套候选窗**　NixOS 选择 `backend = "compat"` 时自动构建并安装。其他发行版可从 `platforms/linux/desktop/client` 单独构建 `libprelude-panel`（C++20、Cairo、PangoCairo）。在下表中对应的源码根目录运行 `patch -p1` 应用补丁。配置这些项目时，把安装该库的前缀加入 `CMAKE_PREFIX_PATH`。构建 Fcitx5 GTK 时，另传入 `-DPRELUDE_SCALE_SOURCE=/绝对路径/platforms/linux/desktop`，并安装 GDK Wayland、Wayland 协议文件和 `wayland-scanner`，以便 GTK 3 复用独立服务的分数缩放绘制。

| 上游源码 | 补丁 | 使用场景 |
| --- | --- | --- |
| Fcitx 5.1.23 | `fcitx5-core.patch` | 兼容版私有运行时的 ClassicUI，含 XIM 和 X11 服务端窗口 |
| Fcitx5 Qt 5.1.16 | `fcitx5-qt.patch` | Qt 5 和 Qt 6 应用直连窗口 |
| Fcitx5 GTK 5.1.7 | `fcitx5-gtk.patch` | GTK 3 和 GTK 4 应用直连窗口 |

保留系统框架与用户配置。把私有运行时的前缀用作 `PRELUDE_COMPAT_PREFIX`，将配套输入模块放入应用可发现的插件路径。服务端和客户端仍由框架选择窗口位置与按键通路，外观由闻弦控制。关闭「闻弦候选窗」后恢复各自的兼容绘制。

跨进程换表测试使用独立的配置、显示和会话总线。将 `PRELUDE_TEST_PREDICTIONS` 设为已准备好的资源目录，再执行 `bash platforms/tests/gtk-test.sh desktop`。测试会在临时目录建立一个五笔词表，检查输入中切换、下一次组合、拒绝损坏文件和恢复内置数据，原目录保持不变。

验证配套模块时加上 `PRELUDE_TEST_BRIDGE=1`，X11 测试会检查弹窗是否落在屏幕内，并在真实窗口里点击翻页、返回和选词。仅验证框架插件时无须此参数。

安装 PlasmaWaylandProtocols 开发文件后，集成构建还会生成专用测试键盘。以下测试只在新建的虚拟 KWin 里输入固定内容，检查空白用户的默认启动、个人设置优先级、快速输入和取消、上屏后的数字及空格直通、焦点切换和密码框。直连测试需要 Qt 6 的 Fcitx 输入模块。测试程序不会被安装。

```sh
for panel in 0 1; do
  for route in native fcitx; do
    PRELUDE_TEST_PANEL="$panel" PRELUDE_TEST_ROUTE="$route" bash platforms/tests/wayland-test.sh \
      "$prefix/share/applications/org.wenxian.Prelude.InputMethod.desktop" \
      build/prelude/linux/desktop/prelude-qt-test \
      build/prelude/linux/desktop/prelude-kwin-keys
  done
done
```

已安装 Konsole 时，给上述脚本加上 `PRELUDE_TEST_KONSOLE=1` 即可改用真实终端检查字节流。测试会开启「仅在候选栏显示原始输入」，确认按回车时只写入拼音，没有额外的回车或换行。终端中只运行读取测试字节的 `cat`。

#### Fcitx 5 与 IBus 插件

Ubuntu 上需要 `build-essential`、`cmake`、`pkg-config`、`libfcitx5core-dev` 和 `libibus-1.0-dev`。框架集成测试还需要 `ibus-daemon`、`dbus-run-session` 和 Bash。Fcitx 5 最低版本 5.0.20，IBus 最低版本 1.5.26。以下操作全部在单独前缀下进行。

图形设置需要 Qt 6.4 或更新版本。Ubuntu 24.04 另安装 `qt6-base-dev qt6-declarative-dev libpango1.0-dev libxkbcommon-dev nlohmann-json3-dev`。运行需要 Qt Quick、Controls、Templates、Window、Layouts、Shapes、Dialogs 和 QtQml WorkerScript，DEB 的工具包声明了对应依赖。手动指定 `-DPRELUDE_SETTINGS_GUI=ON` 可在缺依赖时提前报错。

```sh
cmake -S platforms -B build/linux -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$PWD/build/stage" -DPRELUDE_INTEGRATION=ON \
  -DPRELUDE_FCITX5=ON -DPRELUDE_IBUS=ON
cmake --build build/linux --parallel 4
cmake --install build/linux
ctest --test-dir build/linux --output-on-failure
```

- 只构建一种框架时保留对应的 `-DPRELUDE_FCITX5=ON` 或 `-DPRELUDE_IBUS=ON`。测试宿主从上面配置的前缀加载插件，务必先安装到该测试前缀。Nix 上如果编译器没有自动设置运行时库路径，可加 `-DCMAKE_INSTALL_RPATH_USE_LINK_PATH=ON`。
- 单选框架插件时直接使用内嵌引擎，不构建本地服务或桌面登录项。还要 TUI 时指定 `-DPRELUDE_LOCAL=ON`。若要同时提供独立桌面，请加 `-DPRELUDE_SESSION=ON`。可用 `-DPRELUDE_SETTINGS_GUI=OFF` 省去图形设置。
- Debian 系发行版安装 `dpkg-dev` 后可用 `PRELUDE_FCITX5=ON bash platforms/linux/package-deb.sh dist/fcitx-deb` 单独打包 Fcitx 5，换成 `PRELUDE_IBUS=ON` 即为 IBus。两者同时指定可生成双插件包。DEB 入口保留旧简写，单独用 `PRELUDE_GLOBAL=OFF` 选择双插件。只想关闭桌面会话请用 `PRELUDE_SESSION=OFF`。参见[选择 Linux 组件](portability.md#选择-linux-组件)。
- 需要通过 IBus 连接本地服务，可选 `PRELUDE_IBUS_CLIENT=ON`，对应 `ibus-prelude-local` 和 `prelude-local.xml`。它与内嵌引擎的 `ibus-prelude`、`prelude.xml` 可分别安装，独立桌面不依赖这两个包。
- 安装系统包后，按框架运行 `bash platforms/tests/gtk-test.sh fcitx` 或 `bash platforms/tests/gtk-test.sh ibus`。脚本在独立的 Xvfb、D-Bus 和临时用户目录里向 GTK 3 输入框发送测试按键。Ubuntu 另需 `python3-gi gir1.2-gtk-3.0 xvfb xauth xdotool dbus-x11` 和对应的 `fcitx5-frontend-gtk3` 或 `ibus-gtk3`。
- `-DPRELUDE_LIGHT=ON` 只打包 WX01 和轻量补充表。此时电脑仍使用 24 路搜索，对应评测中的 `wide`。`-DPRELUDE_SPELLING=OFF` 只关闭按键模型。缺少 `data/desktop.bin` 会退回 WX01。切换配置请使用空的安装目录，避免旧资源残留。

### Windows 编译和测试

可在装有 Windows SDK 和 Visual Studio C++ 工具的开发者终端按以下方式分别生成两个目标。命令使用 PowerShell。当前分发 DLL 用 MinGW-w64 交叉编译和 Wine 测试，未在 Visual Studio 实机验证。

```powershell
rustup target add x86_64-pc-windows-msvc i686-pc-windows-msvc
cmake -S platforms -B build/win64 -A x64 -DPRELUDE_RUST_TARGET=x86_64-pc-windows-msvc
cmake -S platforms -B build/win32 -A Win32 -DPRELUDE_RUST_TARGET=i686-pc-windows-msvc
foreach ($arch in @("win64", "win32")) {
    cmake --build build/$arch --config Release
    ctest --test-dir build/$arch -C Release --output-on-failure
    cmake --install build/$arch --config Release --prefix "$PWD/build/$arch-stage"
}
Copy-Item build/win32-stage/Prelude32.dll build/win64-stage/
# 仅供 32 位 Windows 使用，64 位系统中的 32 位程序连接 PreludeServer.exe
Copy-Item build/win32-stage/PreludeServer32.exe build/win64-stage/
# 让合并包的设置工具也能在 32 位 Windows 以及 64 位系统的 WoW64 环境中运行
Copy-Item build/win32-stage/prelude-settings.exe build/win64-stage/ -Force
Copy-Item build/win32-stage/PreludeSettings.exe build/win64-stage/ -Force
python platforms/package.py --windows build/win64-stage
```

### Apple 工程

从完整源码重建全部静态库并装配资源时运行以下命令。日常试用 `Prelude-Xcode.zip` 可跳过这步。

```sh
rustup target add aarch64-apple-darwin x86_64-apple-darwin \
  aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios
python3 platforms/apple/prepare.py
mkdir -p build
clang -fobjc-arc -fblocks -framework Foundation platforms/tests/english-edit.m -o build/english-edit
./build/english-edit
```

可在准备脚本后加 `macos`、`ios` 或 `simulator` 只构建需要的目标。打开 `platforms/apple/Prelude.xcodeproj`，按本文前面的说明操作。完整增强版的五个目标库备好后，用 `python3 platforms/package.py --apple --source` 生成工程和源码压缩包。

### 九键整句预测（本地开发版）

iOS 键盘的资源准备脚本启用 `platforms/prepare.py --nine`。无上文时可试九键 `6767445`，查找「你什么时候回来」。原生引擎按需加载数字模型（P9N1）和排序表（P9R3，兼容 P9R2）。没有词语模型时，已有上文、手动分词、重复按键和可按完整拼音解读的数字串沿用原路径。桌面端的数字键用于选词或输入数字，桌面包省去九键专用模型和排序表。见[历史数据](nine-key-initials.md)、[原生引擎对照](nine-native.tsv)和[新版无上文测试](initials-ranking-2026-12-26.md)。这些结果来自 Linux 上的 Rust 引擎回放，未在 iOS 实机上测量。

### 词语重排与 iOS 语言模型（本地开发版）

- 有 PWW1 时，整句搜索、整句简拼和九键首字母的前几个完整读法会再按词语概率排一次。各读法共用相同开头的计算，桌面每次最多算 56 个不同开头，手机最多 36 个。只调整顺序，不增加新的联网或学习数据。
- 连续输入时，同一会话保留最近两次重排的前缀。词典路径与简拼整句交替打分时，只要模型看到的上文和前缀词元序列完全相同，就能复用各层注意力的键值以及已算出的词语分布。缓存不跨会话共享。完整拼写和逐字首字母的前五项保留原有完整候选，首屏后半段提供可单独选取的词或单字。`xian` 一类有多种切分的输入会提前展示其他完整读音的常用字。
- iOS 改用 `prediction/phone.bin`。它和桌面 WX05 使用同样的训练文本，删去对预测影响小的记录后约 3.9 MiB，由 `python3 training/desktop/train.py --phone` 生成。`platforms/prepare.py --nine --phone` 同时打包 PWW1，提供 `--spelling` 时加入 PSP1。网络权重在内存中保持 int8。
- 九键已有上文时也会尝试首字母词和首字母整句，例如「日程安排是」后输入 `76` 查找「什么」。
- 上面的表格是加入这些改动之前的测量结果。新版的实测范围和对照数据见[模型和键盘整合测试](model-keyboard-integration-2026-12-25.md)。

### 模型与测试复现

```sh
cargo test --manifest-path engine/Cargo.toml --locked --no-default-features
cargo build --manifest-path engine/Cargo.toml --locked --release --no-default-features --bin native-eval
python3 platforms/prepare.py build/assets --desktop data/desktop.bin --spelling data/spelling.bin
PRELUDE_TEST_ASSETS="$PWD/build/assets" cargo test --manifest-path platforms/Cargo.toml --locked --release
engine/target/release/native-eval build/assets 24 --check-dictionary data
printf 'nihao\nlvyou\nhj\t我想\nz\t人工\n' | engine/target/release/native-eval build/assets
python3 training/desktop/evaluate.py --source typos --profiles desktop
```

上面可在源码包内直接运行。Windows 上将程序名换成 `native-eval.exe`。`--check-dictionary` 遍历主词表的全部单字拼音、对应的九键码及五笔记录，要求存在完整消费编码的候选。纠错诊断用固定种子在常用词表内生成，不依赖额外语料。

在带有 `data/daily/{valid,test}/` 和 `data/daily/out/zh/` 的完整训练工作区还可运行以下命令。推理对照需要 NumPy 和 ONNX Runtime，按键训练需要 NumPy 和支持 `scaled_dot_product_attention` 的 PyTorch 2.x。训练命令将更新 `data/` 下的模型，可用 `--output` 另存。

```sh
python3 training/desktop/check_words.py build/assets
python3 training/desktop/evaluate.py --split test --source all --profiles light wide five words desktop
python3 training/desktop/evaluate.py --split test --source lccc --keystrokes
python3 training/desktop/train.py
python3 training/desktop/train.py --phone
python3 training/desktop/spelling.py --device cuda
```

五元索引与拼写模型的训练脚本核对 `docs/daily-prediction/streams.sha256` 并使用相同的四个中文训练流，分别为 `train.lines`、`general.train.lines`、`daily.train.lines`、`travel.train.lines`。五元索引重复构建的 SHA-256 一致。拼写模型本次训练打乱一次，共 61,494 步，使用 PyTorch 2.13 和 CUDA。可用 `--device cpu` 训练，或用 `--steps 10 --output build/smoke.bin` 做小规模检查。不同设备重训的权重可能不同。三阶段简拼训练、导出和聊天词频的复现步骤见[长简拼回放](cold-initials.md#在完整训练工作区复测)。

## 接口与参考

- `engine/include/prelude.h` 定义共享只读资源和每个输入上下文独立的会话。按键探测不改变状态。处理成功后只投递一次提交串，点击候选时带上显示时的版本号。光标位置按 Unicode 标量计，Linux 和 Apple 前端分别转换为框架需要的字节或 UTF-16 下标。
- Linux 接口参考 [Fcitx 5 输入法开发](https://www.fcitx-im.org/wiki/Develop_an_simple_input_method) 和 [IBusEngine](https://ibus.github.io/docs/ibus-1.5/IBusEngine.html)。集成测试在隔离环境里创建输入上下文，IBus 测试使用专用 D-Bus 会话。
- Windows 通过 [ITfKeyEventSink](https://learn.microsoft.com/en-us/windows/win32/api/msctf/nn-msctf-itfkeyeventsink) 探测和处理按键，经 [RequestEditSession](https://learn.microsoft.com/en-us/windows/win32/api/msctf/nf-msctf-itfcontext-requesteditsession) 写入。注册方式参考 [TSF 文本服务注册](https://learn.microsoft.com/en-us/windows/win32/tsf/text-service-registration) 与 [64 位平台注意事项](https://learn.microsoft.com/en-us/windows/win32/tsf/64-bit-platform-considerations)。
- macOS 的 [IMKServer](https://developer.apple.com/documentation/inputmethodkit/imkserver/init%28name%3Abundleidentifier%3A%29?language=objc) 使用输入源标识和连接名。iOS 参考 [自定义键盘扩展](https://developer.apple.com/documentation/uikit/creating-a-custom-keyboard) 和 [键盘界面配置](https://developer.apple.com/documentation/uikit/configuring-a-custom-keyboard-interface)。系统或应用限制第三方键盘的输入框可能切回系统键盘。
