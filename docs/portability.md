# 闻弦的桌面、独立服务与终端接入

Linux 默认使用闻弦独立服务。使用 NixOS 安装模块或安装桌面 DEB 后，在没有其他输入法配置的 Plasma 上重新登录即可。在个人目录安装或主动切换时，按[全桌面启用步骤](#不经过-fcitx-的全桌面输入)操作一次。临时试用可运行 `prelude run --temporary -- kate --block -n --startanon`。没有桌面时使用[终端输入](#用终端输入)。

## 选择接入方式

| 场景 | 入口 | 输入逻辑运行在哪里 | 谁画候选窗 |
| --- | --- | --- | --- |
| 全桌面独立输入 | 系统包重新登录，个人安装先运行 `prelude service enable` | `prelude-global` 接入桌面，`prelude serve` 负责输入 | Wayland、XIM、GNOME、Qt 和 GTK 共用 Ribbon |
| 兼容版修正某个旧 Qt 应用 | `prelude run --qt6 -- 程序` | 已运行的兼容服务 | 配套 Qt 模块 |
| 不启动输入框架，给某个图形程序输入中文 | `prelude run --temporary -- 程序` | 随前台程序退出的 `prelude serve` | 私有 Qt 6、GTK 3、GTK 4 模块共用 Ribbon |
| 多个应用共享资源 | 前台运行 `prelude serve`，在其他终端执行 `prelude run -- 程序` 或 `prelude tui --connect` | 当前用户的独立进程 | 每个客户端按自己的显示能力绘制 |
| 已有桌面兼容版 | [保留 Fcitx 插件的用法](native-input.md#fcitx-兼容版) | `prelude-service` 内嵌引擎和 Fcitx 核心库 | 配套模块和原生面板 |
| 没有图形界面或会话总线 | `prelude tui` 或 `prelude tui -- 程序` | 默认复用同一用户的服务，可选进程内引擎 | 终端字符、真彩色或 VGA 点阵 |
| 为新编辑器接入 | `prelude stdio` 或 [本地协议](#接入新的编辑器) | 子进程或 Unix 套接字 | 编辑器自己绘制，也可复用 Linux 客户端 |
| Windows 全桌面 | 注册后在系统里选择闻弦，见 [Windows 安装](native-input.md#windows) | 自动启动的 `PreludeServer.exe`，所有程序共用一份 | 各程序内的输入 DLL |
| 已有 Fcitx 或 IBus 环境 | 安装一种对应的[引擎插件](native-input.md#ubuntu-2404) | 所选框架内 | 该框架或客户端 |

终端包的 `prelude tui` 和 `prelude serve` 不需要 Qt、GTK、Fcitx、IBus、D-Bus、systemd 或桌面会话。桌面和 TUI 先启动哪一个都可以，它们连接同一个用户套接字。模型、词典和按个人设置允许的学习数据由服务管理。每个输入框单独保存草稿、光标和候选。桌面之间可共享当前输入方式、标点与系统明暗选择，终端仍可独立切换、选择外观。

## Linux 命令速查

运行 `prelude --help` 查看当前包支持的命令，`prelude help tui`、`prelude help service` 和 `prelude help settings` 分别列出终端、服务和设置操作。Bash、Zsh 和 Fish 可用 Tab 补全。直接运行 `prelude` 时，已接入 TUI 的窗格和无图形界面的交互终端会打开终端设置。图形桌面默认打开图形设置。无图形会话且输入或输出已重定向时，显示命令帮助。

| 要做的事 | 命令 |
| --- | --- |
| 打开图形设置或终端设置 | `prelude gui`、`prelude tui settings` |
| 在当前终端启动，或另开一个终端 | `prelude tui start`、`prelude tui open` |
| 查看终端状态和外观列表 | `prelude tui status`、`prelude tui --styles` |
| 开关新终端自动接入 | `prelude tui enable`、`prelude tui disable` |
| 查询配置和修改单项 | `prelude config list`、`prelude config get pageSize`、`prelude config set tui.layout row` |
| 查看版本和 Nix 构建标识 | `prelude --version` |
| 查看服务接口，检查当前环境的 Qt 模块 | `prelude status`、`prelude status --input` |
| 分别测试内置模型和运行中的引擎 | `prelude doctor --isolated`、`prelude doctor --connect` |
| 查看学习开关和离线模型状态 | `prelude settings learn`、`prelude settings prediction status` |
| 临时在单个应用中试用 | `prelude run --temporary -- kate --block -n --startanon` |
| 管理个人登录项 | `prelude service enable`、`prelude service disable` |
| 手动检查 NixOS 当前版本并按需重载 | [`prelude service reload`](nix.md#切换系统后自动更新) |

Linux 安装包只在命令目录提供 `prelude`。升级时将原来直接调用 `prelude-local` 的脚本改用 `prelude`，其中交互设置改为 `prelude tui settings`。资源管理用 `prelude settings`，登录管理用 `prelude service`，应用启动用 `prelude run`。脚本读取状态请用 `prelude status --json` 或 `prelude tui status --json`。`libexec` 内的程序由启动器和桌面会话调用。Qt 和 GTK 仍使用 `prelude-local` 作为输入模块标识。

命令帮助、终端设置、候选栏及切换提示与图形设置共用界面语言。可用 `prelude config get uiLanguage` 查看当前值，用 `prelude config set uiLanguage 9` 跟随系统。设置为 `0` 到 `8` 时依次选择中文、英语、日语、韩语、西班牙语、法语、德语、葡萄牙语和俄语。切换界面语言不改变输入方式、候选词、命令名或 JSON 字段。`--ascii` 使用英文提示。

### 快速构建

在含完整改动的工作目录，包括未提交的新文件，可以用 Nix 的本地入口。指定新的输出链接，便于和已安装的版本区分。

```sh
nix build --impure -f nix/local.nix default -o result-prelude
./result-prelude/bin/prelude doctor
./result-prelude/bin/prelude run --temporary -- kate --block -n --startanon
./result-prelude/bin/prelude run --temporary -- konsole --separate
```

`default`、`prelude` 和 `prelude-global` 是同一份独立桌面包。省去图形设置可换成 `prelude-session`，仅终端用 `prelude-local`，只需要单应用 Qt 6 / GTK 直连用 `prelude-direct`。内嵌 Fcitx 运行时的兼容版改用 `prelude-with-addons`。完整的 NixOS 接入见[独立会话服务](nix.md#独立会话服务)。

常规 Linux 发行版可在准备好[源文件与资源](native-input.md#从源码构建)后用 CMake。只构建本地服务和终端需要 CMake、C++20、Python 3、当前稳定版 Rust 和 Cargo 锁定依赖。以下设置不安装到系统目录。

```sh
prefix="$PWD/install-local"
cmake -S platforms -B build/local -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$prefix" -DPRELUDE_SESSION=OFF
cmake --build build/local --parallel 4
ctest --test-dir build/local --output-on-failure
cmake --install build/local
"$prefix/bin/prelude" doctor --isolated
"$prefix/bin/prelude" tui
```

需要图形直连时单独加 `-DPRELUDE_DIRECT_QT=ON`、`-DPRELUDE_DIRECT_QT5=ON`、`-DPRELUDE_DIRECT_GTK3=ON` 或 `-DPRELUDE_DIRECT_GTK4=ON`。它们需要 Pango/Cairo、xkbcommon、pkg-config 和所选工具包的开发文件。Qt 6 需要与应用相匹配的 GUI 私有头文件。Ubuntu 24.04 上的相应包包括 `qt6-base-private-dev`、`qt6-base-dev`、`libgtk-3-dev`、`libgtk-4-dev`、`libpango1.0-dev` 和 `libxkbcommon-dev`。私有模块装在安装前缀的库目录下，启动器按配置时的路径加载。换安装前缀时重新配置和安装。

### 免安装的 Linux 终端版本

在开发机上安装与 Rust 工具链匹配的 `x86_64-unknown-linux-musl` 或 `aarch64-unknown-linux-musl` 标准库。可以只用本机的 C++ 编译器配置 CMake。关闭图形客户端和 C++ 测试，Rust 通过自带的 `rust-lld` 交叉链接。以 ARM64 为例，x86_64 只需改第一行。

```sh
target=aarch64-unknown-linux-musl
build="build/$target"
dest="$PWD/out/$target"
cmake -S platforms -B "$build" -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$dest" -DPRELUDE_RUST_TARGET="$target" \
  -DPRELUDE_LOCAL_ONLY=ON -DBUILD_TESTING=OFF
CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_LINKER=rust-lld \
CARGO_TARGET_X86_64_UNKNOWN_LINUX_MUSL_LINKER=rust-lld \
CARGO_PROFILE_RELEASE_STRIP=symbols \
RUSTFLAGS="-C target-feature=+crt-static -C link-self-contained=yes" \
  cmake --build "$build" --parallel 4
cmake --install "$build"
file "$dest/libexec/prelude-local"
```

把 `bin/`、`libexec/` 和 `share/` 按原目录关系一起拷贝。换机测试时用 `./bin/prelude doctor --isolated`，再用 `./bin/prelude tui`。程序优先从可执行文件的相邻目录查找资源。用 `readelf -lW` 检查没有 `INTERP`，用 `readelf -dW` 检查没有 `NEEDED`。静态构建只针对独立服务与终端，图形插件仍然需要与目标程序匹配的工具包。分发时一并保留资源、字体、Rust 标准库及静态运行库的许可和署名。

## KDE 应用显示了另一套候选框

先运行 `prelude status --json` 和 `prelude status --input`。在独立版中，KWin 应显示 `"wayland":"input-method-v1"`。默认的 Qt 直连应用会显示 `"qtModule":"prelude-local"`。两个命令检查的范围不同，前者显示当前桌面服务的接口，后者只报告设置窗口实际加载的模块。修改登录配置后，旧进程要重新启动才会读到新的模块路径，包括已经驻留在后台的编辑器和终端。用户自己设置的 `QT_IM_MODULE`、`GTK_IM_MODULE` 和其他输入法的登录项也可能影响选择。

若使用 `prelude-service` 兼容版，Qt 程序可能先找到发行版自带的 `fcitx` 插件。它可以正常选词，但会自行绘制部分提示。下面几步用于诊断兼容版。

1. 在「键盘外观」打开「闻弦候选窗」，确认想要的样式、深浅色、字号和排列。若希望所有应用都把拼写放在候选框，打开「仅在候选栏显示原始输入」。行内文字的字体和下划线通常由应用绘制。
2. 在「系统与快捷键」查看本窗口的模块，或运行 `prelude status --input`。`qtModule` 为 `prelude` 表示这个进程加载了配套桥接模块，`fcitx` 表示检测到未配套的 Qt 模块，`prelude-local` 表示私有套接字客户端，`other` 包括原生 Wayland 等其他路径。`serviceActive` 反映桌面服务与兼容接口是否由同一个总线连接持有。`kwinSelected` 表示 KWin 的配置选择，和进程实际使用的输入模块是两个问题。诊断只查看自己的动态库，不查看别的窗口、按键和正文。
3. 已在运行桌面服务时，可以试 `prelude run --qt6 -- kate --block -n --startanon`、`prelude run --qt6 -- konsole --separate`。Qt 5 使用 `prelude run --qt5 -- 程序`。检查实际效果时请启动独立窗口进程，复用旧进程仍会沿用旧模块。也可用 `prelude run --qt6 -- prelude status --input` 检查启动器。
4. [NixOS 模块](nix.md)在启用工具包模块、有效的 `QT_IM_MODULE` 为 `fcitx`、尚未设置 `QT_IM_MODULES` 时，给新会话设置 `QT_IM_MODULES='prelude;fcitx'`。Qt 会先尝试专用名称，再用兼容模块。单独指定过的模块列表和其他输入法选择会保留。使用更新后的系统配置并重新登录，才能让桌面启动的进程继承新环境。只重启服务不能替换已加载的模块。
5. 应用仍有问题时，可以用 `prelude run --temporary -- 程序` 单独测试直连客户端。在需要完全走 KWin 原生输入的环境，可以设 `i18n.inputMethod.prelude.toolkitModules = false`，同时检查是否另行设置过 `QT_IM_MODULES`、`QT_IM_MODULE`、`GTK_IM_MODULE`。先保留原配置，以便恢复。

Qt 通过[插件搜索路径](https://doc.qt.io/qt-6/deployment-plugins.html)发现输入模块，支持多模块的版本按[输入上下文工厂的选择顺序](https://github.com/qt/qtbase/blob/dev/src/gui/kernel/qplatforminputcontextfactory.cpp)尝试名称。路径优先级会被应用包装脚本改变，专用名称可以消除与系统 `fcitx` 键的歧义。应用自带的 Qt 版本、沙盒允许加载的库和能够访问的套接字，仍然限制实际可用的客户端。

### 统一哪些外观

Linux 图形设置默认使用内置标题栏。可以拖动标题区或左上角的应用名称移动窗口，双击可最大化或还原，拖动四边或四角可调整尺寸。偏好窗口管理器提供的标题栏时，退出设置窗口后运行 `PRELUDE_SYSTEM_FRAME=1 prelude`。该选项只影响设置窗口。候选窗样式和终端设置见[键盘与候选窗外观](keyboard-appearance.md#linux-图形设置与终端)。

配套客户端和 KWin 面板都由 [Ribbon](../platforms/linux/desktop/ribbon.cpp) 排版，预览、实际候选和切换提示使用同一套材料、选中色、字号、横竖排、分页和点击区域。独立服务只返回外观值，外观协议不传输桌面配置文件中的短语和个人记录。`uiLanguage` 表示标签语言，缺失时按中文处理。直连客户端复用桌面的翻译表、简短名称和候选编号规则。更换[扩展配色](extensions.md)不重启会话。Qt 和 GTK 的客户端面板使用实色，KWin 支持合成器模糊。要减少这项差异，可以启用「减少透明度」并固定深浅色。

图形层以逻辑坐标定位光标、处理鼠标命中。原生面板在可用时按 [fractional-scale-v1](https://wayland.app/protocols/fractional-scale-v1) 选择像素密度，用 [viewporter](https://wayland.app/protocols/viewporter) 映射回逻辑尺寸。缺少协议或关闭 `PRELUDE_FRACTIONAL_SCALE` 时走整数缩放。Qt 直连单独换算本地光标位置，避免像素密度重复作用于锚点。

在 1280 × 800 的屏幕上，大字号竖排有时在光标的上方和下方都放不下。Qt 和 GTK 的两种客户端共用[弹窗定位规则](../platforms/linux/desktop/client/prelude-popup.h)。当列表高度超过剩余高度的一半（可用高度减去光标高度后再除以二），且宽度允许时，优先从光标侧面展开。其余情况仍优先放在下方。按 [Wayland 弹窗约束](https://wayland.app/protocols/xdg-shell)请求翻转、滑动，GTK 4 使用 [GtkPopover 的首选方向](https://docs.gtk.org/gtk4/method.Popover.set_position.html)。最终落点由合成器决定。[KWin 5.27](https://github.com/KDE/kwin/blob/v5.27.11/src/inputpanelv1window.cpp) 在光标上下都放不下时，可能把列表顶部移出屏幕。该版本的原生输入在可用时改用不争夺焦点的底部图层显示竖排列表，横排和切换提示仍跟随光标。屏幕比整个面板还小时，可缩小字号、减少每页数量或改用横排。

GTK 4 的配套客户端通过内容控件请求弹窗大小，避免从较短的 `en` 切到中文时继续按旧宽度裁切。GTK 3 的[设备缩放值为整数](https://docs.gtk.org/gtk3/method.Widget.get_scale_factor.html)。在支持分数缩放及 viewporter 的 Wayland 桌面上，GTK 3 直连与兼容模块通过[子表面](../platforms/linux/desktop/client/gtk3_layer.cpp)按合成器报告的像素密度绘制。子表面先挂载透明的单像素缓冲区，以便在 Sway 上接收首个缩放事件。移到整数缩放的屏幕时仍保持挂载，GTK 继续处理弹窗位置和鼠标事件。各路径共用的面板宽高向上取整到 4 个逻辑像素的倍数，避免在 125%、150%、175% 下因光标位置不同而让同一个候选框相差一个物理像素。X11、缺少协议或图层创建失败时保留 Cairo 路径。输出可用区域变化时，GTK 3 与 Qt 会重新布局当前候选。

X11 与 XWayland 的 [XIM 适配层](../platforms/linux/direct/x11.cpp)读取 `Xft.dpi`。即使屏幕像素尺寸不变，用户也可能在输入途中调整缩放。服务监听 X 资源和 RandR 显示变化，合并同一批通知后重新测量和定位当前候选框，不需要切换焦点。

### 沙盒中的候选框

在 Plasma Wayland、Sway 或已接通 GNOME 扩展的会话中，让 GTK 使用桌面的文本输入通道。宿主负责切换提示与候选，沙盒无需读取个人词库、配置或服务套接字。Qt 优先使用 `prelude-local`，支持多模块的版本可回退到 `wayland`。Flatpak 应用仍需获准[连接 Wayland](https://docs.flatpak.org/en/latest/sandbox-permissions.html)且实际使用文本输入协议。

如果旧登录环境里有 `GTK_IM_MODULE_FILE`，它可能使沙盒的 [GTK 3 模块查找](https://github.com/GNOME/gtk/blob/gtk-3-24/gtk/gtkimmodule.c)指向不可见的宿主路径。检查 `prelude status --input`。原生通道已接通且 `privateGtk` 为 `true` 时，如果 `canUseNativeGtk` 也是 `true`，可以在「系统与快捷键」里点「改用 GTK 原生输入」。个人安装也可运行 `prelude service enable --wayland`。`gtkProfile` 报告个人登录配置，`wayland` 表示下次登录时 GTK 将使用桌面通道。重新登录后，`privateGtk` 应为 `false`。NixOS 用户改用 [`gtkDirect` 选项](nix.md#由-nixos-统一管理)。另行配置的全局环境和逐应用覆盖需单独核对。请勿对整个桌面强制 `GTK_IM_MODULE=wayland`，同一会话也可能运行 X11 程序。

应用自行绘制的预编辑、系统输入源切换器、未接入原生协议的沙盒以及外部框架面板仍由各自管理。字体、系统配色和合成器效果也会影响显示。

## 不经过 Fcitx 的全桌面输入

安装一次，按登录会话启动。`prelude service` 是登录管理命令，`prelude-global` 是常驻显示适配进程，`prelude serve` 是唯一加载输入引擎的共享服务。先启动终端或桌面都可以。普通用户不需要按程序设置启动器，也无需为服务创建 systemd 单元。

### 启用、检查和恢复

系统 DEB 在 Plasma 启动 KWin 前提供低优先级默认配置。它保留个人 `kwinrc` 选择（包括明确选过「无」）、已有输入法环境、`~/.xinputrc` 和同名个人登录文件。Debian Xsession 读取默认环境，XDG 登录项启动服务。KWin 已负责启动时，登录项会让出启动权。安装不会改写用户目录。NixOS 直接使用[模块](nix.md#由-nixos-统一管理)。

个人安装、已有其他输入法或希望主动切换时，在[快速构建](#快速构建)的目录执行以下命令，或用图形设置的「系统与快捷键」启用。切换前请保存未完成的输入，并检查原框架的登录项，避免两个输入法同时工作。

```sh
./result-prelude/bin/prelude service enable
# 注销并重新登录
./result-prelude/bin/prelude status --json
./result-prelude/bin/prelude status --input
./result-prelude/bin/prelude doctor --connect
```

- `prelude service enable` 在 `XDG_CONFIG_HOME`（默认 `~/.config`）中安装登录、`environment.d` 与 Plasma 环境链接，并记录安装前缀。它保留同名手写文件。在 Plasma Wayland 上通过 KConfig 工具备份和选择虚拟键盘。[Plasma 5.27](https://github.com/KDE/kwin/blob/v5.27.11/src/main_wayland.cpp) 使用同一个 `Wayland/InputMethod` 配置键，重新登录后生效。
- 旧版升级时，工具会识别两版原样生成的自动启动项。如果旧 Plasma 环境脚本和旧键盘安装路径也匹配，升级时沿用 `previous-input-method` 里的原选择，保留原备份。旧版可能在 `~/.xprofile` 或 `~/.xsessionrc` 写过 `# >>> prelude-session >>>` 标记块。命令会提示检查，保留手写内容和登录脚本。换安装目录或停用时请一并检查这些旧标记块。
- `prelude service enable --wayland` 保留 Qt、XIM，让 GTK 选择原生模块。个人启用后，Plasma 环境脚本会清除继承的 `GTK_IM_MODULE` 和 `GTK_IM_MODULE_FILE`，不会修改原配置文件。Plasma Wayland 和 Sway 自动选用这一路径，其他桌面检测到原生服务或活动的 GNOME 扩展时也会选用。
- `prelude service enable --direct` 为缺少原生协议的桌面增加 GTK 3/4 直连和 GTK 3 私有索引。
- `prelude service enable --native` 仅启用原生协议和 XIM，不设置应用内模块。`prelude service env` 同样接受这三种选项，输出可供自定义会话使用的环境脚本。登录配置不会删除其他软件写入的环境变量。
- `prelude service enable --gnome` 在 GNOME Wayland 中显式启用随包扩展和 `--wayland` 配置。先检查 Shell 是否发现了扩展，再检查[扩展的实际运行状态](https://github.com/GNOME/gnome-shell/blob/46.0/subprojects/extensions-tool/src/command-list.c)。未发现或未能启动时保留原登录配置。不会开启所有扩展或跳过 Shell 的版本检查。图形界面的「启用 GNOME 扩展与原生输入」调用同一入口。
- `prelude status --json` 输出 JSON。`running` 表示显示适配进程存活，`nativeWayland` 表示已接通 Wayland 输入法协议或 GNOME 扩展。`wayland` 区分 `input-method-v1`、`input-method-v2` 与 `none`。`xim` 和 `shell` 对应 XIM 和 GNOME 扩展。`toolkit` 表示到本地服务的连接状态。`prelude service selected` 通过退出状态报告 KWin 是否选中了闻弦独立服务。
- `./result-prelude/bin/prelude service disable` 撤销本工具管理的链接并停用系统 DEB 的自动接入，在 KWin 仍选中闻弦且有备份时恢复先前的选择。手动选中的闻弦若没有备份，则保留个人选择，可在「虚拟键盘」中自行切回。注销后所有程序才会放弃旧环境。正在运行的 TUI 可以继续使用。在 GNOME 中停用时只撤销闻弦代为启用的扩展。手动启用的 GNOME 扩展可另外用 `gnome-extensions disable prelude@wenxian.org` 停用。
- `prelude service stop` 仅停止普通启动的适配进程，不能关闭由 KWin 管理的键盘。调试单个接口可用 `prelude service run --wayland` 或 `prelude service run --xim`。日常同时需要两个接口时使用默认 `--auto`。

### 在各桌面启用

| 环境 | 接入方式和检查 |
| --- | --- |
| KDE Plasma Wayland | [KWin](https://github.com/KDE/kwin/blob/v6.8.3/src/inputmethod.cpp) 把 [v1 输入法](https://wayland.app/protocols/input-method-unstable-v1) 连接交给「系统设置 → 虚拟键盘」中的选中项。KWin 启动服务后，XDG 登录项会跳过重复启动。同一进程可连接 XWayland。只打包 Qt 6 模块时，通过 `QT_IM_MODULES` 提供多模块选择，Qt 5 与早期 Qt 6 可走 KWin 原生协议。 |
| Sway | [v2 输入法](https://wayland.app/protocols/input-method-unstable-v2) 和虚拟键盘均可用时支持原生输入。未读取 XDG 自动启动的会话可在配置中加入 `exec prelude service start`，命令须在登录路径中。 |
| GNOME Wayland | 运行一次 `prelude service enable` 并重新登录，可使用 Qt 和 GTK 直连。要让原生应用或沙盒接入，安装后重新登录，在「系统与快捷键」选择「启用 GNOME 扩展与原生输入」，或运行 `prelude service enable --gnome`。已有进程需下次登录才能统一更新环境。扩展清单包含 Shell 46 和 51，`share/gnome-shell/extensions` 必须在 Shell 数据搜索路径内。Ubuntu 精简环境中若 `gnome-extensions list` 运行失败，检查是否安装了 `gjs`。 |
| X11 桌面 | XIM 客户端使用 `XMODIFIERS=@im=prelude`，Qt 和 GTK 使用配套客户端。若登录环境不读取 `environment.d`，可在个人登录脚本里加入 `eval "$(prelude service env)"`。工具不会改写 shell 配置。 |
| 自行启动的窗口管理器 | 例如在 `~/.xinitrc` 里写 `exec prelude run --session -- i3`，由整个桌面继承环境。其他 Wayland 合成器请按 `prelude status --json` 的实际结果选择原生协议或工具包直连。 |

在 GNOME 下，扩展把有文本焦点的按键交给本地适配进程。协议用同一用户的 Unix 套接字直连，无需另设 D-Bus 服务。扩展断开或停用时恢复 Shell 输入法，锁屏、登录界面和标记为敏感的输入框不交给闻弦。各版本的 [Clutter 46](https://github.com/GNOME/mutter/blob/46.0/clutter/clutter/clutter-input-method.h) 和 [Clutter 51](https://github.com/GNOME/mutter/blob/51.1/clutter/clutter/clutter-input-method.h) 接口差异由扩展处理。

### 从源码安装

准备[原生资源](native-input.md#从源码构建)与同版本 Rust 工具链。完整会话版使用 Pango/Cairo、GIO、xkbcommon、Wayland 1.22 及协议文件、xcb-imdkit、xcb-randr、xcb-shape、xcb-xkb、xkbcommon-x11、GTK 3 / 4 与 Qt 6 GUI 私有头文件。图形设置还需要 Qt Quick、Controls、DBus 与 nlohmann_json。

```sh
cmake -S platforms -B build/session -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$HOME/.local" -DPRELUDE_LOCAL=ON \
  -DPRELUDE_SESSION=ON -DPRELUDE_SETTINGS_GUI=ON
cmake --build build/session --parallel 4
ctest --test-dir build/session --output-on-failure
cmake --install build/session
```

#### 选择 Linux 组件

不带选项时构建独立桌面服务、本地服务与 TUI、Qt 6 和 GTK 3/4 客户端。没有 Fcitx 或 IBus 也能构建。表中每行都是独立示例，CMake 使用 `-D` 前缀。DEB 脚本接受同名环境变量，旧的双插件简写见[兼容插件](native-input.md#fcitx-5-与-ibus-插件)。

| 需要的功能 | CMake 选项 |
| --- | --- |
| 本地服务和终端，按需再加客户端 | `-DPRELUDE_SESSION=OFF` |
| 暂时只编译本地服务、终端和命令行工具 | `-DPRELUDE_LOCAL_ONLY=ON`，切回 `OFF` 后恢复原选择 |
| 只加 GTK 3 直连 | `-DPRELUDE_DIRECT_GTK3=ON`，也可单选 `DIRECT_GTK4`、`DIRECT_QT`、`DIRECT_QT5` |
| Qt 6 与 GTK 3/4 直连，无全局服务 | `-DPRELUDE_DIRECT=ON` |
| 全局服务，不带工具包客户端 | `-DPRELUDE_GLOBAL=ON` |
| 只接入 X11 | `-DPRELUDE_X11=ON`，也可单选 `PRELUDE_WAYLAND` 或 `PRELUDE_GNOME` |
| 默认桌面再加 Qt 5.15 | `-DPRELUDE_SESSION=ON -DPRELUDE_DIRECT_QT5=ON`，需对应版本的私有头文件 |
| 默认桌面再加 Fcitx 5 插件 | `-DPRELUDE_SESSION=ON -DPRELUDE_FCITX5=ON` |

`PRELUDE_SESSION` 决定整套桌面的默认组件，具体开关优先。例如，`-DPRELUDE_WAYLAND=OFF` 只去掉 Wayland 后端。指定显示后端或直连客户端时需要本地服务。全局服务和框架插件会在依赖齐全时附带图形设置，`-DPRELUDE_SETTINGS_GUI=OFF` 可省去它。内嵌 Fcitx 的私有兼容服务（`PRELUDE_DESKTOP=ON`）始终包含图形设置，只有它会安装 ClassicUI 主题。Qt 预览和自绘候选栏直接使用编译生成的配色表。

Linux 常驻客户端在图形设置程序成功启动时接管 `Ctrl + Shift + F10`，按住 F10 只启动一次。省去图形设置、未安装设置程序或启动失败时，F10 的按下和释放都会交给应用。

新构建目录会把未指定的宿主和客户端选项保存为 `AUTO`。可以重复配置同一目录。显式 `ON` 和 `OFF` 会保留，恢复自动选择可用 `-DPRELUDE_SESSION=AUTO` 等。旧版缓存里的布尔值无法区分来源，会按显式选择保留。升级时可新建构建目录，或只把要重新推导的字段改为 `AUTO`。切换组合后应使用空的安装目录或新的 `DESTDIR`，CMake 不会删除以前安装的文件。

全局服务安装在 `/usr` 时默认启用 `PRELUDE_SYSTEM_LOGIN`，提供 XDG 登录项和 Plasma 环境脚本，启用 X11 时也提供 Xsession 脚本。其他前缀默认不安装系统登录项。个人目录安装后运行 `"$HOME/.local/bin/prelude" service enable`。可在构建目录的 `linux/install-components.txt` 查看实际安装组件。

`python3 platforms/tests/linux-options.py` 用临时目录检查默认值、缓存切换和 DEB 入口，普通 CTest 已包含这项检查。加 `--native` 会逐项配置完整工程，需备齐上述开发库、Qt 5.15 私有头文件及两个框架的开发库。两种检查都不安装程序或修改登录配置。

#### 构建 DEB

Ubuntu 24.04 在准备好 Rust 1.89 以上版本、Cargo 与[构建资源](native-input.md#从源码构建)后，可以安装以下依赖并打包。输出目录请专用于本次构建。

```sh
sudo apt install build-essential cmake pkg-config python3 dpkg-dev xz-utils \
  qt6-base-dev qt6-declarative-dev nlohmann-json3-dev \
  libwayland-dev wayland-protocols libxcb-imdkit-dev libxcb-randr0-dev \
  libxcb-shape0-dev libxcb-xkb-dev libxkbcommon-x11-dev libxkbcommon-dev \
  libpango1.0-dev qt6-base-private-dev libgtk-3-dev libgtk-4-dev
bash platforms/linux/package-deb.sh dist/session-deb
sudo apt install ./dist/session-deb/prelude-ime-*.deb
```

桌面使用 `prelude-ime-desktop` 和配套的数据、工具、直连、本地服务包。仅终端可只装 `prelude-ime-cli`、`prelude-ime-local` 和 `prelude-ime-data`，无需 Qt。构建带 Qt 5 客户端的 DEB 时加装 `qtbase5-private-dev` 并给打包命令设置 `PRELUDE_SESSION=ON PRELUDE_DIRECT_QT5=ON`。只需终端包可用 `PRELUDE_LOCAL_ONLY=ON bash platforms/linux/package-deb.sh dist/terminal-deb`，无需安装桌面开发库。选择 [Fcitx 5 或 IBus 插件](native-input.md#fcitx-5-与-ibus-插件)可只装兼容方案。

### 限制

- 输入需要应用或合成器提供文本通道。仅使用 XWayland、禁用文本输入协议又无法加载配套客户端的沙盒可能无法接入。应用自行绘制的下划线、系统输入源切换器和桌面快捷键提示由各自管理。
- XIM 没有可靠的密码用途标记，XIM 路径使用不学习、不读取上文的私密会话。工具包客户端也保持私密。支持用途标记的路径会跳过敏感输入框。只有支持确认的路径在个人设置、会话和宿主均允许，并且提交已送达时才学习。
- 同一用户套接字对应一个显示适配进程。多套并行图形登录需要不同的运行目录或独立的 `PRELUDE_SOCKET`。桌面环境负责允许哪些应用获得按键，闻弦不打开输入设备或注入全局按键。TUI 只处理自己的子终端。

## Windows 的共享服务

系统要求输入 DLL 加载进每个程序。DLL 只负责按键、上屏和候选窗，词典、模型和学习记录都在 `PreludeServer.exe` 里。它是没有窗口的后台进程，和 DLL 放在同一目录。

- **启动**：第一个使用闻弦的普通程序拉起服务，加载期间按键直接交给程序。多个程序同时拉起时只留下一个。管理员权限的程序、商店应用和登录界面只连接已有的服务，不会启动它。关闭 UAC 的系统除外。
- **连接**：命名管道 `\\.\pipe\prelude-input-v1-会话编号-用户SID`，消息与 Unix 套接字相同。只授权当前用户，以及该用户运行的应用容器和低完整性进程，拒绝远程连接。DLL 先核对管道所有者，再核对服务进程是否位于自己的目录。应用容器通常看不到服务进程，此时只核对所有者。
- **中断**：一次回复最多等 500 毫秒。超时后停用 2 秒，期间按键直接交给程序。组词途中服务退出时，丢弃草稿并拦下当前这个键，避免回车误提交。下一个键会重新连接或重新拉起服务，并恢复原来的输入方式。
- **密码框**：按键不发给服务。
- **命令行**：`prelude-local.exe serve` 使用同一条管道，`prelude-local.exe doctor --connect` 检查连接。
- **回到进程内引擎**：配置时加 `-DPRELUDE_TSF_SERVICE=OFF`。此时不声明支持商店应用。

服务只保证其他账户无法接入。同一用户的任何程序都能像输入框一样查询候选，其中可能出现学过的词。

在 Wine 9 中，四个进程各自内嵌引擎时每个占约 159 MB（PSS），改用服务后共用一个约 166 MB 的进程。单次管道往返的 P50 为 0.25 毫秒。这些数字不代表真实 Windows。

## 用终端输入

```sh
prelude tui                        # 在当前终端里启动 $SHELL，带输入法
prelude tui -- bash --noprofile --norc
prelude tui > message.txt          # 只编辑一行，等同于 --line
```

### 自动接入新终端和窗格

在图形设置的「终端输入」页或 `prelude tui settings` 中打开「自动启用终端输入」。也可以运行 `prelude tui enable`。默认关闭。开关只影响之后启动的本地交互式 shell，已有的工作不会被打断。已有终端可手动运行 `prelude tui start`。在已接入的窗格内再运行 `prelude tui` 会显示状态，避免再套一层输入法。图形设置页底部列出了常用命令，点击右侧的复制按钮即可粘贴到终端。

NixOS 模块已接入 Bash、Zsh 和 Fish。其他安装方式可将对应的一行放进交互式 shell 的启动文件。命令只输出接入脚本，闻弦不会代写用户配置。

| 启动文件 | 添加内容 |
| --- | --- |
| Bash 的 `~/.bashrc` | `source <(prelude tui init bash)` |
| Zsh 的 `~/.zshrc` | `source <(prelude tui init zsh)` |
| Fish 的 `~/.config/fish/config.fish` | `prelude tui init fish \| source` |

接入脚本等到第一次显示提示符时才启动。若 Fish 先进入 Zellij，实际接入的是各个窗格。SSH、非交互脚本、管道、`TERM=dumb` 和设置了 `PRELUDE_NO_TUI=1` 的 shell 不会自动启动。运行 `prelude tui status --json` 可以查看自动启用、当前窗格、热重载和 tmux 状态。

支持[热重载](nix.md#切换系统后自动更新)的 TUI 会在空闲时跟随 NixOS 系统版本，普通安装也支持在原位置原子替换同一所有者的可执行文件。想让单个终端保持当前版本，可用 `PRELUDE_NO_RELOAD=1 prelude tui start`。前台在组词、粘贴或使用全屏程序时暂缓切换。终端画面恢复数据仅通过进程内的密封内存文件传递，子进程命令不会重放。

### 在 shell 和全屏程序里连续输入

在普通终端里照常使用桌面输入法。想用终端内的候选栏时，运行 `prelude tui`，也可以用 `prelude tui --style card --colors nord` 指定外观。桌面可以一直保持中文。

**当前窗格优先使用 TUI。** 启动后默认为直通，键入 `abc` 就会得到 `abc`。按 Ctrl+空格切到中文，输入 `nihao` 并按空格，子程序收到「你好」。再按一次 Ctrl+空格回到直通。切换窗口或窗格时，其他程序照常使用桌面输入法。回到 TUI 后可以继续刚才的拼写。手动启动的子 shell 用 `exit` 返回原来的终端，桌面输入随即恢复。自动接入时，退出 shell 也会结束该窗格。只编辑一行时，提交或取消也会交还输入。

切换时，光标旁会短暂显示当前输入方式。候选浮在光标下方，下方放不下时移到上方。切走时隐藏候选，回到原窗格后恢复未完成的拼写和候选。横竖排、每页数量和配色跟随桌面设置。

| 键 | 作用 |
| --- | --- |
| Ctrl+空格 | 切换中文和直通。全屏程序里也可用 |
| Ctrl+] | 同上，供 Ctrl+空格被桌面截走时使用。全屏程序里留给程序自己 |
| 空格、数字、↑ ↓、Page Up / Page Down、Tab | 选词、移动高亮、翻页 |
| 回车、Ctrl+R | 上屏原始拼写，不会执行命令 |
| Esc、Ctrl+C、Ctrl+U | 放弃当前拼写 |
| ← →、Home、End、Ctrl+A、Ctrl+E | 移动拼写光标 |
| Ctrl+G、Ctrl+N、Ctrl+P | 打开输入方式、切换到下一种、切换标点 |

后两类 Ctrl 组合只在有未上屏的拼写时生效，其余时候仍归 shell。终端无法单独报告 Shift 键，所以不支持按 Shift 切换。

#### 如果仍出现两套候选栏

- 桌面服务、应用加载的输入模块和 TUI 需要共同支持焦点交接。升级后若旧窗口还在使用旧模块，先保存工作再重开。早于热重载功能的 TUI 也需要在安全时重启一次。
- 自动切换依赖同一用户、同一显示会话和终端的焦点通知。Konsole、Ghostty、kitty、foot 和 VTE 都已测试。Zellij 分屏会分别交还和接管输入。分离时若没有失焦通知，闻弦会通过本机 `/proc` 检查 Zellij 的客户端连接是否仍然存在。
- 在图形桌面中，如果 tmux 没提供焦点通知，窗格会继续使用桌面输入。手动启动会先给出提示，`--` 后的命令不会执行，`prelude tui settings` 仍可打开。可在 tmux 外运行 `prelude tui start -- tmux attach`，或将 `prelude tui init tmux` 输出的 `set -s focus-events on` 加入 tmux 配置并重新加载，再重连客户端。闻弦不会修改这个全局选项。
- 在已经运行、还不支持焦点通知的旧版 TUI 里，可以先用 Shift 切到桌面直通，再按 Ctrl+] 切换 TUI 中文。
- 本机 Linux 控制台和远程 SSH 会话不会申请接管图形输入。桌面和 TUI 只用 `XDG_RUNTIME_DIR` 下的空文件锁传递焦点状态，里面不保存按键或文字。关闭 TUI 或进程异常退出时，系统会释放文件锁。

#### 服务和终端行为

切换到直通后，提示会在约 0.9 秒后消失。直接打字会立即收起提示，按键正常送到当前程序。切换提示和启动提示都不会跟着后续输出反复重画。

- **服务**：默认连接当前用户的共享服务，没有时自动启动，多个终端共用一份资源。最后一个连接断开 30 分钟后服务退出。`--connect` 只连接已有服务，`--data`、`--isolated` 使用进程内的独立引擎。没有 `XDG_RUNTIME_DIR` 时也改用进程内引擎。
- **学习**：遵循个人设置，只有文字完整送达子程序后才确认。`--private` 在这个终端里关闭学习和上文。手动运行的 `serve` 仍需 `--allow-learning`。
- **上文**：在 shell 提示符后移动过光标或运行过命令后，把光标前的正文交给引擎，提示符本身会去掉。
- **密码**：直通时按键不经过引擎。本机关闭回显的提示自动直通。SSH 里的 `sudo` 等提示按行尾的「password:」「密码：」等文字识别，识别不到时先切回直通再输入。
- **服务更新和断线**　正常更新时，旧服务为正在选择的词保留最多 90 秒，下一次组词自动连到新服务。如果组词时服务意外退出，面板会拦住后续按键。按回车重连，Esc 关闭输入法，避免剩余拼写和回车被当作命令执行。
- **屏幕**：启动时把已有内容滚入回滚区。子程序的输出原样转发，另存一份画面用来恢复被候选框盖住的整行。终端对个别字符的宽度判断不同时，被盖住的行可能错位，程序重画后恢复。候选框不支持鼠标点击。

### 外观

```sh
prelude tui settings                     # 在「终端外观」里预览并保存
prelude tui --styles                     # 在当前终端里列出全部预设、外形和配色
prelude tui --preset catppuccin          # 只对这一次生效
prelude tui --style card --colors nord
```

预设把外形、配色和排列搭配在一起，共 60 套：

| 分组 | 预设 |
| --- | --- |
| 跟随桌面设置 | `default`、`minimal`、`single`、`sidebar`、`double`、`heavy`、`dashed`、`grid`、`blocks`、`title`、`shadow`、`rules`、`quote`、`rail` |
| 开发者配色 | `catppuccin`、`nord`、`gruvbox`、`rosepine`、`tokyonight`、`everforest` |
| 平面图形 | `eink`、`blueprint`、`contrast`、`brutal`、`memphis`、`swiss`、`bento`、`sketch`、`popart`、`deco` |
| 国风 | `porcelain`、`shuimo`、`dunhuang`、`ruyao`、`qinglv`、`palace`、`zhujian`、`luodian`、`letter` |
| 怀旧数码 | `pixel`、`amber`、`cyber`、`desk95`、`vapor`、`pixgarden` |
| 材质触感 | `mechanical`、`oled`、`walnut`、`brick` |
| 城市与出行 | `metro`、`ticket`、`flap`、`hkneon` |
| 自然与场景 | `starry`、`sakura`、`aurora`、`firefly`、`ginkgo`、`lantern`、`matcha` |

选定的外观存放在 `~/.config/prelude/tui.json`，也可直接编辑。已经打开的终端随文件更新，命令行参数优先于文件。`layout` 取 `auto`（跟随桌面）、`row` 或 `list`：

```json
{"version": 1, "enabled": false, "style": "card", "colors": "nord", "layout": "auto"}
```

| `style` | 样子 |
| --- | --- |
| `flat` | 平铺色块 |
| `card` | 默认。圆角边框，拼写和页码写在上边框，不填底色 |
| `bar` | 左侧色条，高亮词用强调色文字 |
| `keys` | 每个候选一个键帽，竖排时接近 `flat` |
| `line` | 不填底色，高亮词加下划线 |
| `compact` | 拼写、候选、页码在同一行，不支持竖排 |
| `double`、`heavy` | 双线、粗线边框，填底色 |
| `dashed` | 虚线边框，不填底色 |
| `grid` | 细边框，横排的候选之间有竖线 |
| `blocks` | 半格色块拼成的厚边框，拼写单独占一行 |
| `title` | 拼写和页码在强调色的标题栏里 |
| `shadow` | 平铺色块，右侧和下方有半格投影 |
| `rules` | 只有上下两条线，不填底色 |
| `quote` | 高亮词加直角引号 |
| `rail` | 横排时候选下方、竖排时左侧有一条线，高亮处加粗 |

- `colors` 为 `auto` 时跟随桌面的风格预设和强调色，桌面用默认的磨砂透明时改用中性灰配蓝色。也可指定任一风格预设的编号。
- 桌面深浅色设为跟随系统时，启动时向终端查询背景色，决定用浅色还是深色。终端不回答时按深色处理，此时 `card`、`line`、`dashed` 和 `rules` 改用终端自己的基本色。
- 竖排时，候选的读音或编码显示在右侧。窗口过小时自动退回 `flat`。终端把制表符显示为两格宽时，边框改用 ASCII 字符。
- `--line` 只沿用配色中的选中色。

### 在终端里配置

`prelude tui settings` 提供不依赖图形环境的设置界面，可在 SSH 和虚拟控制台里使用。共九页：终端外观、输入设置、语言与切换、预测引擎、短语与记录、语言包与词库、输入工具、键盘外观、系统与快捷键。修改后立即保存。

| 键 | 作用 |
| --- | --- |
| ↑ ↓ 或 j k | 选择 |
| ← → 或 h l | 更改当前项 |
| 回车、空格 | 打开或切换 |
| Tab、1–9 | 切换页面 |
| / | 在长列表里搜索 |
| Esc、q | 返回、退出 |

也可以用鼠标点击和滚轮。输入短语时按 Ctrl+空格切换中文。

图形设置程序 `prelude gui` 与终端设置共用用户配置。默认路径 `~/.local/share/prelude/desktop-v1.json` 保存输入偏好，`~/.config/prelude/desktop.json` 保存桌面外观、隐私和简码，`~/.config/prelude/tui.json` 单独保存终端外观。设置了 XDG 目录时，文件跟随相应目录。

首次从终端保存外观，已打开的图形窗口也会更新。更换字号或配色会保留试打中的拼写和候选。两端写入 `desktop.json` 前都会锁定同目录的 `desktop.lock` 并重读配置，保留其他版本写入的未知字段。若另一端正在保存，请稍后重试。检测到配置损坏时会保留原文件。

- 终端外观可在图形界面的「终端输入」页、终端设置和命令行中修改。运行 `prelude tui set preset nord` 应用整套预设，`prelude tui set colors porcelain` 只改配色。终端候选框会随配置更新。手写识字、试打、表情面板和使用指南只在图形界面里提供。
- 语言包和词库可在「语言包与词库」页下载，也可以运行 `prelude help settings` 查看命令用法。
- 在终端里改桌面外观时，不会主动通知 Fcitx 插件重载。

### 编辑一行

输入 `nihao`，按空格确认「你好」，再按回车结束。界面写到标准错误，重定向的标准输出只含确认后的 UTF-8 文本，不附加回车或换行。Ctrl+C 取消并丢弃本行。用 `--isolated` 暂时跳过个人目录，`--data DIR` 可指定已经构建的资源目录。按键与上表相同，另有 Ctrl+T 查看帮助，Ctrl+空格切换直通，回车或 Ctrl+D 确认整行。

- 真彩色终端从与桌面相同的色表解析配色，支持自定义明暗配色。普通终端使用 256 色或基本色。设置 `NO_COLOR=1` 可改用文字标记。终端需要支持光标移动，纯文本调用方用 `stdio`。
- Linux 虚拟控制台通常没有中文字形。`TERM=linux` 时按需从 `share/prelude/console/unifont.hex.gz` 读取 [GNU Unifont](https://unifoundry.com/unifont/index.html)，用上下半块字符画当前候选和紧邻的完整词，方向键移动时跟随高亮。它不替换内核字体。屏幕过小、字体缺失、字形超出范围或使用 `--ascii` 时显示 `U+4F60 U+597D` 这样的码位。送出的仍是「你好」。其他程序收到后能否显示中文，取决于它们自己的渲染能力。
- `PRELUDE_CONSOLE_FONT` 可指定本地 `.hex` 或 `.hex.gz`，每个全宽字为四位 BMP 码位和十六行 16 位点阵。输入及解压上限各为 5 MiB。只在启动虚拟控制台客户端时读取。正常图形程序和服务无需加载这份字体。

## 接入新的编辑器

参考 [协议定义](../platforms/src/local/protocol.rs)、[套接字实现](../platforms/src/local/socket.rs) 和 [回放测试](../platforms/tests/local-input.py)。`stdio` 是一条输入连接。以下例子逐键输入并提交，查看最后一条回复中的 `commit`。

```sh
printf '%s\n' '{"v":1,"op":"key","key":110}' '{"v":1,"op":"key","key":105}' \
  '{"v":1,"op":"key","key":104}' '{"v":1,"op":"key","key":97}' \
  '{"v":1,"op":"key","key":111}' '{"v":1,"op":"key","key":32}' \
  | prelude stdio --isolated
```

运行 `prelude serve` 后，可从另一个终端运行 `prelude doctor --connect` 或 `prelude stdio --connect`。默认地址为 `$XDG_RUNTIME_DIR/prelude/input-v1.sock`。路径优先级依次为 `--socket` 参数、`PRELUDE_SOCKET`、[用户运行目录](https://specifications.freedesktop.org/basedir/latest/)。自定路径必须是绝对路径，父目录须归当前用户私有，建议模式 `0700`。没有运行目录的环境可首选内嵌模式，或用 `mktemp -d` 创建自己的目录后指定地址。

- 一行一条 UTF-8 JSON，每个请求对应一条按序回复，版本号 `v` 为 1 或 2。包括换行符，请求最多 4,096 字节，回复最多 65,536 字节。未知操作、版本和越界按键返回 `error`。超长帧或没有换行的截断帧使连接关闭。协议没有执行命令、读写任意路径和访问剪贴板的操作。
- 版本 2 与版本 1 共用事件、回复字段和端点，可在同一连接上混用。请求可带 `id` 和 `c`，回复原样带回。`hello` 返回支持的版本、每条连接的会话上限和宿主是否允许学习。旧服务对它返回 `error`，客户端据此退回版本 1。`open`、`close` 管理编号为 `c` 的会话，编号 0 始终存在，版本 1 的请求固定使用它。`context` 的 `before` 是光标前的文字，最多 256 个字符，只在已获准 `profile` 且设置允许上文时使用。发送过 `hello` 的连接不受空闲超时限制。
- `hello` 带 `"desktop": true` 的连接供没有内嵌引擎的桌面前端使用，回复多出 `desktop` 对象，请求和回复的上限放宽到 131,072 字节。它可以用 `probe` 查询某个键是否会被处理，用 `anchor` 声明能够核对并替换当前英文词，用 `clipboard` 提交明确粘贴的文字。没有这样问候过的连接不能使用这些操作，也看不到新字段。
- 可选的 v2 能力 `seat` 针对 Linux 图形会话。确认 `hello` 中有 `"seat":true` 后，发送 `{"v":2,"op":"seat"}` 加入同一桌面。切换输入方式或标点后，有草稿的输入框等到当前编辑结束才跟随。显示适配进程可附加 `"dark":true` 或 `false` 发布系统色系，用户指定的深浅色仍然优先。未加入的编辑器和终端不受影响。旧服务没有此能力时继续独立编辑。
- `view` 读取状态，`reset` 放弃当前编辑和上下文。`key` 的 `key` 使用可打印 ASCII 或 [PreludeKey](../engine/include/prelude.h)，`mods` 是 Shift、Ctrl、Alt、Meta、Caps 的位组合，位值依次为 1、2、4、8、16。Linux 统一在[按键适配层](../platforms/linux/keymap.h)把 XKB 按键和掩码转换到这个范围。
- `select` 同时传上次显示的 `revision` 和从 0 开始的当前页 `index`，过期点击不会提交。回复中的 `caret` 是 Unicode 字符偏移，Qt 需要换算为 UTF-16 位置。只在 `handled` 为真且 `commit` 非空时向仍然保持焦点的编辑器提交一次。`view` 不重复发送已提交的文字。
- 默认会话是 `private`。进入密码框时，客户端应直接透传，清掉旧面板，不发送按键。显式 `privacy` 的 `level` 可设 `secure`。要允许学习，宿主要显式使用 `--allow-learning`，连接必须成功请求 `profile`，还需个人设置允许。仅在编辑器实际接收后发送含该次 `revision` 的 `ack`。重发、错误版本或未经许可的确认均不学习。私有图形客户端保持私密模式。TUI 会请求 `profile`，`--private` 除外。
- Unix 服务最多同时接受 128 条连接，空闲读取超时 15 分钟。套接字权限 `0600`，验证对端用户，启动时通过互斥锁和文件身份区分在用端点与死套接字，关闭时只删除本次创建且身份未变的端点。私有目录无法防范同一账户下的恶意进程。参见 [Unix 域套接字](https://man7.org/linux/man-pages/man7/unix.7.html)。
- 图形客户端对一次完整回复设置 150 毫秒等待上限。已知空闲连接断开时，新输入前重连。请求途中断开时清空旧预编辑，不重放无法确认的选词。私有客户端缺少服务时放行原始按键。桌面输入协议另有焦点交接规则，不能将此超时当作按键延迟目标。

## 平台边界与技术选型

| 平台 | 已有系统边界和接入决策 |
| --- | --- |
| KDE Plasma / Wayland | 应用通过 [text-input](https://wayland.app/protocols/text-input-unstable-v3) 提交输入状态，合成器选择输入服务并掌握键盘焦点。[KWin 实现](https://github.com/KDE/kwin/blob/master/src/inputmethod.cpp)及 [Fcitx 的 Wayland 接入说明](https://fcitx-im.org/wiki/Using_Fcitx_5_on_Wayland)说明了原生路径与工具包模块的区别。保留 KWin 集成，在 Qt 应用内提供专用模块键和可选直连。 |
| GNOME / Mutter、Sway | GNOME Shell 的可选扩展接入 [Clutter 输入法](https://github.com/GNOME/gnome-shell/blob/46.0/js/misc/inputMethod.js)。Sway 通过 [text-input 与 input-method](https://github.com/swaywm/sway/blob/master/sway/input/text_input.c) 对接应用与服务。 |
| Linux 图形工具包、X11 | Qt、GTK 客户端只处理焦点、按键、布局与提交。X11 通过 [xcb-imdkit](https://github.com/fcitx/xcb-imdkit) 提供独立的 XIM 服务器。 |
| Windows | 保留 [Text Services Framework](https://learn.microsoft.com/en-us/windows/win32/tsf/text-services-framework) 的编辑会话、COM 注册和原生窗口。DLL 默认连接[共享服务](#windows-的共享服务)，也可以编译为进程内引擎。32 位和 64 位 CLI 可经标准输入输出独立集成。 |
| macOS | 保留 [InputMethodKit](https://developer.apple.com/documentation/inputmethodkit) 处理系统事件，AppKit 负责界面。可单独构建 Rust 的标准输入输出和 Unix 套接字入口。 |
| Android | 系统键盘仍由 [InputMethodService](https://developer.android.com/develop/ui/views/touch-and-input/creating-input-method) 处理输入连接、触摸与系统生命周期。共享 Rust 解码库，保留经回放验证的整句策略和 Java 回退，详见[解码器评估](decoder-unification.md)。 |
| iOS / iPadOS | 继续使用[键盘扩展](https://developer.apple.com/library/archive/documentation/General/Conceptual/ExtensibilityPG/CustomKeyboard.html)和内嵌引擎。宿主应用、扩展沙盒和安全输入框是系统边界，不能要求常驻桌面服务。 |

核心由 [Shared](../engine/src/native/host.rs) 创建独立 `Session`。C ABI、进程内终端和套接字服务读取相同的候选快照。键盘、模型和扩展词库按[已有的运行时切换机制](runtime-architecture.md)生效。桌面服务负责平台授权和兼容运行时，独立宿主负责私有连接和资源，工具包只负责按键、绘制及交付。新增客户端无需复制拼音检索、排序、学习或预测资源装载逻辑。

## 平台测试

以下记录来自隔离环境，使用测试文本。桌面协议、字体、缩放、外部工具包和沙盒策略都可能影响结果。表内先列独立会话的检查，再列原有兼容版及其他平台的记录。

| 环境 | 实际检查范围 |
| --- | --- |
| 独立会话，KDE Wayland | 一次登录内从 Kate 切到 Konsole，再到原生 foot，最后回到 Kate。验证服务 PID 不变、切换状态一致、未确认的拼音不串到其他窗口或 PTY。KWin 的同一实例还能同时接入原生 Wayland 和 XWayland 的 xterm。 |
| 独立会话，Plasma 5.27 | Ubuntu 24.04 的嵌套 KWin 读取默认 DEB 的登录环境，用 Kate、Konsole、Qt 5/6 和 GTK 3/4 验证上屏与四种外观。同一场景的六份内容区一致。另用 KConfig 5 和 6 检查原键盘、明确选「无」、从未选择三种状态在停用后能正确还原。 |
| 独立会话，外观 | KWin 150% 下比较 40 组应用与输入路径，包含系统设置、Dolphin、Kate、Konsole、GTK、各类终端和 Flatpak。Ctrl+空格、Shift、横排和大字号竖排共 160 帧，同一场景的检查区域逐像素一致。 |
| Flatpak | 在 KWin、GNOME Shell 51 和 Sway 中测试 `org.gnome.Platform//51` 的 GTK 3/4 与 `org.kde.Platform//6.11` 的 Qt 6。输入使用原生 Wayland 通道，不对沙盒开放闻弦套接字、配置目录或会话总线。 |
| 独立会话，GNOME Shell 46、51 | 嵌套会话中验证 Shell 扩展与 Qt / GTK 直连。在 Shell 51 中从禁用扩展开始，分别用命令行和图形按钮启用，经 Flatpak 上屏，再恢复扩展状态。Ubuntu 24.04 的 Qt 6.4 测试程序关闭直连后没有绑定 Mutter 提供的 text-input-v3，需保留 Qt 模块。800 × 600 下验证从横排切到大字号竖排后仍能显示末项。 |
| 独立会话，Sway 与 X11 | Sway 无头会话使用 v2 与虚拟键盘，在 100%、125%、150%、175%、200% 分别比较 GTK 3 原生、GTK 3/4 和 Qt 直连、三种 Flatpak 客户端与 foot，四种场景共 160 帧。每档的内容区一致。Xvfb 测试 XIM，另以 `--system-login` 验证安装的 Xsession 环境脚本及 XDG 登录入口。X11 断开和恢复时 Wayland 控制进程继续工作。直接接入 XIM 不需要会话总线。 |
| 独立会话，Ubuntu 24.04 | 在隔离根目录编译、打包并安装五个包，验证设置、模块加载、TTY 与套接字。GNOME 测试使用该发行版的 Shell 及工具包。 |
| KDE Plasma 6.8、KWin Wayland、Qt 6.12 | 把发行版未修改的 `fcitx` 模块放在插件搜索路径最前面，复现能选词但样式不跟随。用配套名称、KWin 原生输入、私有直连分别测试 Kate、Konsole、Dolphin 和系统设置。三条路径都响应选中色、切换提示、安装和卸载配色、字号及竖排变更。 |
| 缩放和外观 | 100%、125%、150%、175%、200% 下分别比较 Kate、Konsole 和 GTK 4 输入框，每款应用覆盖三条路径。五档都增加 kitty 和 foot 的原生路径。100% 和 200% 还覆盖 GTK 3 输入框及 VTE 的三种接法。每次拍摄 Ctrl+空格切回、Shift 直通、横排、加大字号的竖排，共 268 帧。四个场景在同一缩放下的测试内容区分别逐像素一致。固定字体、浅色外观和输入内容，不比较光标位置、阴影、背景和程序自行绘制的正文。 |
| GTK 3 分数缩放 | 在 125% KWin 会话中保持候选框打开，依次切到 175%、200%、100%、150% 和 125%。独立服务、个人配置、系统默认和沙盒共 40 种应用与输入路径组合在每档的横排内容一致。含 XWayland 下的 xterm，另在 Xvfb 中只调整 `Xft.dpi`，确认 100% → 150% → 100% 后恢复原样。另测 Kate、GTK 3 和 VTE 在兼容模块、原生和直连三条路径上的九组结果。 |
| 图形终端 | 在 KWin 中用 kitty、foot 原生输入和 GTK 3 的 VTE 终端，检查切换、横竖排、选词、原码确认以及字节流，没有泄漏预编辑和额外回车。另在 Xvfb 中用 xterm 走 XIM，单次选词只收到「你好」。 |
| GNOME Shell / Mutter、Sway | 在 [GNOME 51.1 开发会话](https://github.com/GNOME/mutter/blob/main/doc/building-and-running.md)和 Sway 1.12 无头会话中，各用配套模块与私有直连测试 Kate、Konsole、GTK 3、GTK 4 和 GNOME 文本编辑器。四个场景共 80 帧的内容与 KWin 100% 对齐。逐字节检查前四款应用，GNOME 文本编辑器只检查画面。Sway 另测 foot 真彩色终端。 |
| X11 | Xvfb 下测试 GTK 3、GTK 4、Qt 6 私有直连，覆盖断开重连、密码、拼写显示、选词和切换。另测桌面服务与兼容客户端。 |
| Ubuntu 24.04 amd64 | 在 Qt 6.4、GTK 3.24 和 4.14 下构建和运行直连客户端。在单独的 Ubuntu Base 中只安装数据和独立输入包，验证独立宿主和套接字组词。 |
| Linux ARM64 | 交叉构建 aarch64 GNU/Linux 宿主，以 QEMU 用户态运行协议与伪终端测试，包括重启服务后继续使用原来的子终端。 |
| 独立服务与终端 | 先后启动两种顺序均复用同一服务。桌面切换时 TUI 继续已有拼写，终端专用配色不改变桌面候选，终端设置的共享明暗模式对已连接的桌面生效。用 QEMU 在 `/dev/tty1` 运行 `prelude tui settings --connect`、单行输入与子终端，全程复用同一进程。 |
| Linux 虚拟控制台 | 在 QEMU 虚拟机的 `/dev/tty1` 上验证 80 × 25 字符屏、点阵候选、进程内及连接服务输入、子终端、取消后恢复终端状态。输出「你好」的 UTF-8 字节为 `e4 bd a0 e5 a5 bd`。 |
| Windows、Apple | Wine 中运行 x86 和 x64 的 TSF 测试和标准输入输出组词，包括共享服务的并发启动、中断重连和 32 位程序连接 64 位服务。Wine 不实现应用容器和完整性隔离，这部分权限未验证。交叉构建 macOS、iOS、模拟器、Mac Catalyst 的引擎，链接两个 macOS 架构的独立命令行程序。仍需在真机确认系统集成和视觉效果。 |

GNOME 最早的无头测试中，Kate 两次保存为空，加入焦点检查后连续 11 次正确，最初两次未确定原因。后续使用带虚拟屏幕的开发会话时，部分窗口只收到焦点，没有收到按键。尝试在窗口出现后发送 Esc 退出概览又会把 Esc 送进终端。最终把退出概览提前到打开应用前，在应用收到独立的 Ctrl 按键后才开始测量。Konsole 两种接法都只收到 `e4 bd a0 e5 a5 bd`。这一组测试还复现了高度为 800 的屏幕裁掉最后几个候选，改为侧向展开后九个候选全部可见。

### 复测命令

```sh
cargo test --locked --manifest-path platforms/Cargo.toml --features local --all-targets
ctest --test-dir build/local --output-on-failure
python3 platforms/tests/bench-local.py "$prefix/bin/prelude" --iterations 300
```

- [本地协议用例](../platforms/tests/local-input.py)、[终端用例](../platforms/tests/terminal.py)和[终端设置用例](../platforms/tests/config.py)由 Linux 的 CTest 运行。[图形直连测试](../platforms/tests/direct-test.sh)使用新建的 Xvfb，依次把 `gtk3`、`gtk4` 或 `prelude-qt-test` 的绝对路径作为第二个参数，第一个参数为安装好的 `bin/prelude`。
- 在带虚拟 KWin、配套客户端、`prelude-qt-test` 和 `prelude-kwin-keys` 的构建中运行 [Wayland 测试](../platforms/tests/wayland-test.sh)。第一个参数为安装的 `org.wenxian.Prelude.InputMethod.desktop`，随后是两个测试程序。`PRELUDE_TEST_ROUTE` 选 `native`、`prelude`、`fcitx` 或 `local`。`local` 模式把第一个参数改为安装好的 `bin/prelude`。`PRELUDE_TEST_KATE=1` 和 `PRELUDE_TEST_TERMINAL=konsole` 二选一。原来的 `PRELUDE_TEST_KONSOLE=1` 仍有效。还可选 `kitty`、`foot`（只用 `native`）或 `vte`（GTK 3 的 `vte-2.91`）。`PRELUDE_TEST_SCALE=1.5` 需要 `kscreen-doctor`，`PRELUDE_TEST_CAPTURE` 使用新的 PNG 绝对路径并需要 Spectacle。脚本会创建专用的运行目录、显示和会话总线。
- [往返测量](../platforms/tests/bench-local.py)在 x86_64 Linux 上每次预热 10 轮，重放 300 次 `nihao` 加空格，共 1,500 次字母输入和 300 次提交。下表为三次运行各指标的中位数。包括通信、计算和客户端 JSON 解码，不包括显示、按键设备或窗口系统。首次请求含进程启动和资源读取。只测了这一条固定输入，不能外推整句表现。

| 通信方式 | 首次请求 | 字母 P50 / P95 | 提交 P95 | 宿主 PSS |
| --- | ---: | ---: | ---: | ---: |
| 标准输入输出 | 233.06 ms | 0.1342 / 0.1853 ms | 0.0321 ms | 139,734 KiB |
| Unix 套接字 | 234.61 ms | 0.1532 / 0.2090 ms | 0.0428 ms | 1 个会话 140,346 KiB，4 个会话 140,842 KiB |

这组测试中三个额外的活动会话合计增加了 496 KiB 的宿主 PSS。多个程序同时使用时可复用同一个 `serve`，单独编写一行或只用一个终端时可直接嵌入。

### 独立会话的整合测试

构建时加 `-DBUILD_TESTING=ON -DPRELUDE_INTEGRATION=ON` 并启用设置 GUI。KWin 测试需要 plasma-wayland-protocols 的 fake-input XML、Qt Widgets、虚拟 KWin、busctl、kreadconfig6、kwriteconfig6、Spectacle 以及所列应用。系统搜索框测试还需要 wl-paste。用同一发行版的字体、渲染器、主题与缩放比较实际截图。

```sh
prefix="$HOME/.local"
build=build/session
tests="$build/linux/desktop"
entry="$prefix/share/applications/org.wenxian.Prelude.Wayland.desktop"
PRELUDE_TEST_ROUTE=session PRELUDE_TEST_HANDOFF=1 \
  bash platforms/tests/wayland-test.sh "$entry" "$tests/prelude-qt-test" "$tests/prelude-kwin-keys"
python3 platforms/tests/wayland-style.py "$prefix" "$tests" --global --system --scale 1 \
  --gtk3 --gtk4 --login --terminal foot --terminal xterm --keep frames-kwin
python3 platforms/tests/wayland-style.py "$prefix" "$tests" --global --scale 1.25 \
  --rescale --gtk3 --gtk4 --terminal xterm --keep frames-rescale
python3 platforms/tests/desktop-session.py "$prefix" sway frames-sway --build "$build"
python3 platforms/tests/desktop-session.py "$prefix" sway frames-sway-150 --client gtk3 --scale 1.5
python3 platforms/tests/desktop-session.py "$prefix" sway frames-sway-150-direct --client gtk3 \
  --scale 1.5 --toolkit --reference frames-sway-150
python3 platforms/tests/desktop-session.py "$prefix" gnome frames-gnome
python3 platforms/tests/desktop-session.py "$prefix" gnome frames-gnome-login --gnome-login --client gtk3 --flatpak
python3 platforms/tests/desktop-session.py "$prefix" x11 frames-x11
# 安装了 PRELUDE_SYSTEM_LOGIN 的测试前缀
python3 platforms/tests/desktop-session.py "$prefix" x11 frames-x11-login --system-login --rescale
```

- `PRELUDE_TEST_ROUTE=global` 走 KWin 原生输入，`session` 验证工具包直连，`login` 验证个人自动选择，`system` 验证系统安装的默认入口。`--login` 和 `--system-login` 把后两种加入截图对照。系统默认测试需要构建时启用 `PRELUDE_SYSTEM_LOGIN`，它也会为 Flatpak、kitty、foot 和 xterm 增加没有个人配置的启动测试。`--rescale` 通过 `kscreen-doctor` 在当前组合中改变虚拟输出的缩放，检查最后一项是否仍可见。
- `--flatpak-gtk` 和 `--flatpak-qt` 需要已在系统范围安装的运行时。可通过 `PRELUDE_TEST_FLATPAK_GTK` 和 `PRELUDE_TEST_FLATPAK_QT` 选择其他版本。Qt 程序的 ABI 必须适合目标运行时，必要时用 `--qt-client /绝对路径/prelude-qt-test`。Sway、GNOME 的脚本使用 `--client gtk3 --flatpak`、`--client gtk4 --flatpak` 或 `--client qt --flatpak`。[测试入口](../platforms/tests/flatpak-client.sh)只为测试进程共享临时目录和 Wayland 连接，无需永久授权。
- 跨窗口测试在隔离的个人目录内执行启用与停用，确认 KWin 恢复原选择。在一次登录中依次操作 Kate、Konsole、foot 和 Konsole 中的 TUI，验证桌面状态、草稿隔离与上屏字节。可再设 `PRELUDE_TEST_PANEL=0` 验证行内预编辑。
- [其他桌面的测试](../platforms/tests/desktop-session.py)使用 Sway 无头输出、GNOME 嵌套会话或独立 Xvfb，逐一校验实际上屏字节与四张截图。Sway 用 grim，`--scale` 可选 1、1.25、1.5、1.75、2。加 `--rescale` 会用 swaymsg 以固定的逻辑尺寸切换五档缩放并回到原档。做动态比对时，生成参照图和测试图的命令都要加 `--rescale`。`--reference` 比对同一缩放下切换提示和横竖排候选的内容区。GTK 3 在 Sway 的分数缩放直连测试还检查子表面是否收到预期的缩放事件，并设置了视口。密码直通测试会等待目标控件确认焦点。测试使用与源码相同版本的输入框程序，传给 `--qt-client` 的沙盒测试程序也需要重新编译。GNOME 需要 PyGObject、PipeWire，使用 devkit 的版本还需 WirePlumber。`--gnome-login` 在隔离的 Shell 会话中用 `gnome-extensions` 验证启用和恢复。X11 需要 xterm、xdotool，另加 `--rescale` 时需要 xrdb。GNOME 和 X11 还使用 xvfb-run、xauth、xwd。截图分析使用 ImageMagick 7。
- Sway 和 GNOME 默认打开原生 foot，`--client gtk4 --toolkit` 等选项可以验证登录模块。当前测试不启动已有桌面会话的程序，也不会向真实桌面发送按键。比较的是对齐后的提示与候选内容，透明圆角、背景、光标位置以及文字行内装饰不参与哈希比较。

### 在 KWin 中复测外观

以下命令用于仍在使用 `prelude-service` 的兼容版。独立版使用上一节的 `--global`。

[截图回归脚本](../platforms/tests/wayland-style.py)用不同进程分别验证配套模块、原生 Wayland 和私有直连。使用同一台机器的屏幕、字体和缩放。脚本先检查预期的强调色和区域大小，再比较图标、提示文字与候选内容的 RGB 摘要。以 150% 为例，横排检查 1,056 × 91 像素，竖排检查 358 × 702 像素，均覆盖到第九个候选。缺少强调色、选框被裁切或同组内容不同都会失败。检查 GTK 时需额外准备对应版本的 PyGObject，GTK 3 还需要 `gtk-query-immodules-3.0`。图像读取需要 ImageMagick 7。

```sh
# prefix 为含配套插件和 bin/prelude 的桌面安装目录
# tests 为生成 prelude-kwin-keys 和 prelude-qt-test 的构建目录
tests=build/prelude/linux/desktop
python3 platforms/tests/wayland-style.py "$prefix" "$tests" --scale 1.5 --gtk4 --keep frames-150
python3 platforms/tests/wayland-style.py "$prefix" "$tests" --scale 1 --gtk3 --gtk4 --keep frames-100
python3 platforms/tests/wayland-style.py --compare frames-150 --gtk4
# 安装对应程序后，可在同一次回归中额外检查图形终端
python3 platforms/tests/wayland-style.py "$prefix" "$tests" --scale 1 --gtk3 --gtk4 \
  --terminal kitty --terminal foot --terminal vte --keep frames-terms
```

要复现 Qt 的同名模块冲突，可把 `PRELUDE_TEST_QT_PLUGINS` 设为「发行版 Qt 插件目录、闻弦 Qt 插件目录」按此顺序用 `:` 连接的路径。测试只向私有虚拟 KWin 发送预定义的按键。`--keep` 的目标必须为新目录，`--compare` 仅重新检查已有截图。
