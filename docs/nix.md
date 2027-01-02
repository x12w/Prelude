# 闻弦的 Nix 与 NixOS 配置

默认包和 NixOS 模块使用[独立会话服务](#独立会话服务)。升级时仍需 Fcitx 插件、快捷短语或旧配置的用户，请显式设置 `i18n.inputMethod.prelude.backend = "compat";`。也可只在已有的 Fcitx 5 或 IBus 中加载闻弦插件。

## 本地开发与完整模型

在有训练数据、构建产物或没有 Git 元数据的工作目录中，优先从项目根目录运行下面的命令。需要支持 `nix-command` 和 `flakes` 的 Nix。

```sh
nix develop -f nix/local.nix devShell
# 或在普通终端直接构建
nix build -f nix/local.nix default --no-link --print-out-paths
```

`-f` 直接读取本地表达式，使用 `flake.lock` 固定的 nixpkgs。源码只选取构建文件。完整的 `data/` 只会提供五份词表、`desktop.bin` 和 `spelling.bin`。可用 `bash nix/check-local.sh` 在无 Git 的临时目录里检查模拟签名文件、构建目录和符号链接不会改变输入。

**不要把混合工作目录作为 `path:` 输入。** 没有 Git 元数据时，直接执行 `nix develop`、`nix build .` 或 `nix flake check` 也可能把整个目录传给 Nix。此时 `.gitignore` 不生效，包内的文件过滤发生得太晚。普通 Git 检出使用 Git 索引，执行前可用 `git ls-files` 检查。签名材料应放在项目外，避免进入[本机用户可读的 Nix store](https://nix.dev/manual/nix/stable/store/secrets)。

## 独立会话服务

在仓库根目录执行下面的命令。构建本身不会改动桌面。激活前请保留输出链接，配置文件需要它指向的安装路径。

```sh
nix build --impure -f nix/local.nix default -o result-prelude-global
./result-prelude-global/bin/prelude service enable
# 注销并重新登录后
./result-prelude-global/bin/prelude status --json
./result-prelude-global/bin/prelude status --input
```

停用时执行 `./result-prelude-global/bin/prelude service disable`，再重新登录。切换 Nix 存储路径后，用新的 `prelude service enable` 更新本工具创建的链接。只用服务和终端时可以选 `prelude-local`。

### 由 NixOS 统一管理

在[导入闻弦模块](#接入-nixos)后，可由系统提供登录项、Qt 5.15 / Qt 6 / GTK 3 / GTK 4 插件环境和 KWin 默认值。此时无需个人 `--enable`。个人虚拟键盘选择优先，KDE 中可在「系统设置 → 虚拟键盘」选择「闻弦输入法（独立服务）」。

```nix
i18n.inputMethod = {
  enable = true;
  type = "prelude";
  prelude.backend = "global";
};
```

`global` 是默认值。系统默认字体包已包含 Noto Sans CJK。未开启 `fonts.enableDefaultPackages` 时，独立服务模块会补上这款中文字体，保留首选字体配置。已有中文字体时可设置 `i18n.inputMethod.prelude.cjkFont = null;`，也可指定其他字体包。模块在 Plasma 6 和 Sway 上优先让 GTK 走 Wayland，避免私有模块索引遮住沙盒中的 GTK 输入模块。Qt 选择 `prelude-local`，支持多个输入模块的版本可回退到 `wayland`。XIM 使用 `@im=prelude`。自定义的 Qt 选择优先。

- 只需原生输入和 XIM 时设 `i18n.inputMethod.prelude.toolkitModules = false;`。独立版的默认包会省去 Qt 和 GTK 直连模块。显式指定 `prelude.package` 时保留所选包的构建选项。
- 缺少原生 Wayland 接口的桌面可设 `i18n.inputMethod.prelude.gtkDirect = true;`。如果使用 GNOME 扩展并已接通原生输入，设为 `false`，避免向沙盒传入宿主的 GTK 3 索引。参见[各桌面接入](portability.md#在各桌面启用)。
- `addons`、`quickPhrase`、`settings.inputMethod` 等只在 `compat` 下生效。`settings.desktop` 在两个后端都可用。

### 切换系统后自动更新

`i18n.inputMethod.prelude.autoReload` 默认为 `true`。安装桌面服务并开启 `autoStart` 后，NixOS 每次激活都会让用户级 `prelude-refresh.service` 在后台核对会话。单独执行 `nix build` 不触发更新。将 `autoReload` 设为 `false` 可以保留登录启动并关闭自动重载。

含本地引擎的版本会给 Bash、Zsh、Fish 安装[终端接入脚本](portability.md#自动接入新终端和窗格)。每位用户可以在图形设置的「终端输入」页或用 `prelude tui enable` 自行开启，默认关闭。脚本不写入用户的启动文件。

开启 `autoReload` 时，模块提供 `/etc/prelude/tui-runtime`，指向当前系统的 `libexec/prelude-local`。已接入的 TUI 会在空闲时检查兼容性，并在同一个进程内换用新程序，保留 shell、当前命令和终端焦点。正在选词、粘贴或运行全屏程序时会推迟。程序不兼容时继续使用旧版。首次从不支持热重载的版本升级时，现有 TUI 需要在工作保存后退出并重新启动一次。用 `prelude tui status` 查看当前窗格的状态。

独立版分别检查显示适配进程和预测进程的 Nix 存储路径。同一版本号下重新构建或更换模型也能识别。服务路径一致时，保留原进程。更新时先加载新模型，再交接本地套接字。KWin 仍选中系统提供的闻弦时才通知它重读配置。检查不会改写个人 `kwinrc`，也会保留手动指定的私有服务。

如果预测服务也在升级，旧服务最多再等 90 秒，让终端完成正在输入的词。这个期限只影响未上屏的输入，正在运行的 shell 和命令不受影响。超过期限后如看到断开提示，按回车重连，再输入这个词。

新启动的应用从用户 systemd 和 D-Bus 激活环境获取模块配置。Qt 和 GTK 直连路径经由 `/run/current-system/sw/lib/prelude` 指向当前系统。已运行的应用无法直接更换载入的插件，保留旧环境的终端和启动器也可能继续传递旧值。遇到不一致时，先重新打开相应程序。若本次交接检测到 KWin 原先运行的是闻弦兼容版，会为已打开的旧客户端保留一个临时兼容服务，注销时退出。

```sh
prelude --version
prelude status --json
prelude status --input
prelude tui status --json
prelude doctor --connect
prelude service reload
journalctl --user -b -u prelude-refresh.service
```

`prelude service reload` 与自动更新运行同一项检查，适用于启用了上述功能的 NixOS 用户。`service stop` 只停止普通启动的适配器。KWin 管理的虚拟键盘请在系统设置中切换。

## 先试用，不切换系统

Nix 需要 `nix-command` 和 `flakes`。在已经支持 flakes 的 NixOS 配置里可以持久启用它们。

```nix
nix.settings.experimental-features = [ "nix-command" "flakes" ];
```

在干净的 Git 检出目录或解压后的 `Prelude-Native-Source` 目录执行以下命令。若机器尚未启用 flakes，给每条命令的 `nix` 加上 `--extra-experimental-features 'nix-command flakes'`。

```sh
nix flake show
nix flake check
nix build --no-link --print-out-paths
nix run .
nix run . -- settings undo-pick
nix run . -- tui settings
nix run . -- tui
nix run . -- run --temporary -- kate --block -n --startanon
```

`nix run .` 按环境打开图形或终端设置，强制图形界面用 `nix run . -- gui`。所有安装变体都只公开 `prelude` 一个命令，表中的不同包名用于选择构建内容。只试用时无需启用输入服务。`nix build` 只生成包，`nix flake check` 检查模块和安装布局。支持 `x86_64-linux` 和 `aarch64-linux`，检查会在本机架构上构建。

| 输出 | 用途 |
| --- | --- |
| `packages.<system>.default`、`prelude`、`prelude-global` | 独立服务、图形设置、Qt 5/6、GTK 3/4、共享服务和 TUI |
| `prelude-compat` | 兼容版的基础包，使用私有 Fcitx 运行时 |
| `prelude-with-addons` | 兼容版、配套 GTK 和 Qt 5/6 桥接模块、`prelude service remote` |
| `prelude-session` | 与 `prelude-global` 相同的输入路径，省去图形设置程序 |
| `prelude-local` | 独立服务、`stdio`、终端和资源，运行输入服务无需桌面库 |
| `prelude-direct` | 在独立服务基础上增加 `prelude run` 和私有 Qt 6、GTK 3 / 4 模块 |
| `fcitx5-prelude`、`ibus-prelude` | 由框架加载的单一插件和设置程序 |
| `nixosModules.install` | 选用独立版，配置客户端、登录启动和 Plasma 6 输入服务 |
| `nixosModules.default`、`nixosModules.prelude` | 为系统的 `i18n.inputMethod` 增加闻弦 |
| `overlays.default` | 在 `pkgs` 中提供以上具名包，无需安装即可引用 |

自行调用 `pkgs.callPackage ./platforms/linux` 时，空参数选择独立桌面。单设 `withSession = false;` 或 `withGlobal = false;` 只构建本地服务和终端，单设 `withDirect = true;` 会加上 Qt 6 和 GTK 3/4 直连客户端。只需要 Qt 5.15 客户端时单设 `withQt5 = true;`。单选 `withFcitx5` 或 `withIBus` 时默认只提供对应插件和设置。需要同时构建独立桌面再设 `withSession = true;`。NixOS 模块遇到没有全局服务的独立版包，会跳过自动启动、KWin 虚拟键盘和输入模块环境配置。

## 开发环境

默认开发环境提供独立服务、设置和工具包客户端所需的依赖与 `PRELUDE_DATA`。直接运行 Cargo 的首次构建还需要访问依赖源或已有本机缓存。要构建旧框架插件或兼容版，改用 `nix develop -f nix/local.nix compatShell` 或 `nix develop .#compat`。兼容开发环境提供 Fcitx 5、IBus 和 `FCITX_SOURCE`。

```sh
nix develop -f nix/local.nix devShell
cmake -S platforms -B build/prelude -DCMAKE_BUILD_TYPE=Release \
  -DPRELUDE_DATA="$PRELUDE_DATA"
cmake --build build/prelude --parallel 4
ctest --test-dir build/prelude --output-on-failure
```

## 接入 NixOS

在系统的 `flake.nix` 中引用 [GitHub 主分支](https://github.com/x12w/Prelude/tree/main)，并让闻弦与主机共用 nixpkgs。`flake.lock` 会固定通过验证的提交。使用本地完整模型时，另见[单独锁定桌面模型](#单独锁定桌面模型)。

```nix
inputs.prelude = {
  url = "github:x12w/Prelude/main";
  inputs.nixpkgs.follows = "nixpkgs";
};
```

将 `inputs.prelude.nixosModules.install` 加入目标主机的 `nixosSystem.modules` 即可。已通过 `specialArgs` 传入 `inputs` 的主机可以直接写这一行。

```nix
imports = [ inputs.prelude.nixosModules.install ];
```

系统配置生效并重新登录后，打开文本框输入 `nihao`，按空格即可得到「你好」。无需额外安装 Fcitx 服务、手写环境变量或创建启动项。新用户默认激活闻弦，已有的输入法配置和个人开关优先。只把包放进 `environment.systemPackages` 适合手动管理接入的用户。

如果系统已明确选择其他输入法，安装模块会尊重该选择。要主动切换，改用下面的写法。两种导入方式任选其一。使用 `default` 模块时，选中 `type = "prelude"` 会自动启用服务，显式设置 `enable = false` 可以停用。

```nix
{ inputs, pkgs, ... }:
{
  imports = [ inputs.prelude.nixosModules.default ];

  i18n.inputMethod = {
    type = "prelude";
    # 以下两项仅在需要旧版兼容插件时加入。
    prelude.backend = "compat";
    prelude.addons = with pkgs; [
      qt6Packages.fcitx5-chinese-addons
      fcitx5-rime
      fcitx5-lua
    ];
  };
}
```

在兼容版中，Qt 默认使用 `QT_IM_MODULE=fcitx`。若未另行指定，模块设置 `QT_IM_MODULES='prelude;fcitx'`，支持多模块的 Qt 先查找闻弦配套客户端。其他原生 Wayland 应用继续走合成器，X11 保留 XIM。兼容版使用自己的运行时，请勿额外自启第二个 Fcitx 服务。

若只是部分应用的候选框和切换提示与预览不同，先运行 `prelude status --input`，再通过 `prelude run --qt6 -- kate --block -n --startanon` 启动新进程对照。更新系统配置后重新登录。`prelude run --qt5` 和 `prelude run --qt6` 连接已有桌面服务，`prelude run --temporary` 启动一份私有服务，两者的依赖和适用范围见[平台接入](portability.md#kde-应用显示了另一套候选框)。

### KDE Plasma 6 与 Wayland

启用 Plasma 6 后，`waylandFrontend` 默认开启。模块通过 `/etc/xdg/kwinrc` 提供闻弦的系统默认入口，KWin 负责启动并交付 Wayland 套接字。个人 `kwinrc`、已有的系统设置和 Home Manager 声明优先。曾经手选过其他输入法的用户，可以在「系统设置 → 虚拟键盘」里改选「闻弦输入法」。如需由 plasma-manager 固定个人选择，可使用下列配置。

```nix
programs.plasma.configFile."kwinrc"."Wayland" = {
  InputMethod = "/run/current-system/sw/share/applications/org.wenxian.Prelude.Wayland.desktop";
  VirtualKeyboardEnabled = true;
};
```

`autoStart` 默认开启。KDE Wayland 由 KWin 接管时，XDG 启动项会跳过启动。X11 和其他使用 XDG 自动启动的桌面仍走登录项。完全自行管理启动时可设 `i18n.inputMethod.prelude.autoStart = false`，这也会移除模块提供的 KWin 默认入口。

默认的独立服务让 Kate、Konsole、系统设置等直连应用与 KWin 原生输入、XIM 终端共用闻弦候选栏排版。直连窗口使用实色背景，KWin 原生窗口可用背景模糊。升级模块后需要重启应用。兼容版通过 `prelude-with-addons` 提供配套的 Qt、GTK 输入模块和私有 ClassicUI，KWin 文件名为 `org.wenxian.Prelude.InputMethod.desktop`。

兼容版的直连模块从 `$XDG_RUNTIME_DIR/prelude-panel-v1` 读取服务发布的 8 字节基础外观参数。启用[样式扩展](extensions.md)时，服务另行发布 `$XDG_RUNTIME_DIR/prelude-panel-v1-palette` 的 64 字节配色记录，旧客户端仍可使用原参数。文件由当前用户私有，服务退出后锁自动释放，残留文件不会让普通 Fcitx 进程套用闻弦样式。模块不需要读取个人短语、记录或模型，也不会改写 `~/.config/fcitx5`。自行打包的应用和沙盒可能使用自带的输入模块。

若需要改用原生 Wayland 输入路径，可设 `i18n.inputMethod.prelude.toolkitModules = false`，并检查用户环境里是否另行指定了 `QT_IM_MODULE` 和 `GTK_IM_MODULE`。重新登录后生效。仅重载服务无法改变已运行应用的环境。

### 从手动安装迁移到系统包

如果启动菜单和终端打开了不同版本，先比较实际路径。两份包可能显示相同的版本号。

```bash
type -a prelude
readlink -f /run/current-system/sw/bin/prelude
prelude --version
for dir in "${XDG_DATA_HOME:-$HOME/.local/share}" /run/current-system/sw/share; do
  for entry in "$dir"/applications/org.wenxian.Prelude*.desktop; do
    if test -f "$entry"; then
      printf '%s\n' "$entry"
      grep '^Exec=' "$entry"
    fi
  done
done
```

Plasma 优先使用用户目录中的同名启动项。确认旧的 `org.wenxian.Prelude.desktop` 和 `org.wenxian.Prelude.InputMethod.desktop` 来自手动安装后，将它们备份到 `applications` 目录之外。同时检查 `~/.local/bin/prelude` 是否仍链接旧包。保留个人配置、词库和模型目录。运行 `kbuildsycoca6 --noincremental` 刷新菜单缓存。

重新登录后，用 `prelude status --json` 和 `prelude status --input` 核对独立服务的接入情况。仅使用兼容版时，可通过下面的总线查询查看运行中的旧服务。

```bash
pid=$(qdbus org.freedesktop.DBus /org/freedesktop/DBus \
  org.freedesktop.DBus.GetConnectionUnixProcessID org.wenxian.Prelude.Service)
if test -n "$pid"; then readlink -f "/proc/$pid/exe"; fi
```

在 Plasma 6.8 Wayland 会话中，先确认 `kwinrc` 的 `Wayland/InputMethod` 指向上面的系统入口。下次登录会使用新服务。若需要立即生效，先完成尚未上屏的输入，再通知 KWin 重读这一项。服务切换期间输入会短暂中断。

```bash
# KConfig 用字节数组传递变更的键名。
key=$(printf %s InputMethod | od -An -tu1 | xargs | tr ' ' ',')
gdbus emit --session --object-path /kwinrc \
  --signal org.kde.kconfig.notify.ConfigChanged \
  "{'Wayland': [[byte $key]]}"
```

### 可选设置

下面的片段放入 `i18n.inputMethod.prelude`。只配置独立版外观时保留 `settings.desktop` 即可。完整示例使用兼容版和 Fcitx 的 Quick Phrase 模块。

```nix
{
  backend = "compat";
  quickPhrase.wx = "闻弦";
  # quickPhraseFiles.team = ./team.mb;
  settings = {
    desktop = {
      theme = "system"; # system、light、dark
      style = "frosted";
      accent = "ocean";
      fontSize = 14; # 10 到 22
      vertical = false;
    };
    globalOptions.Behavior.ShareInputState = "No";
    addons.pinyin.globalSection.EmojiEnabled = true;
    inputMethod = {
      "Groups/0" = { Name = "Default"; "Default Layout" = "us"; DefaultIM = "prelude"; };
      "Groups/0/Items/0".Name = "keyboard-us";
      "Groups/0/Items/1".Name = "prelude";
      "GroupOrder"."0" = "Default";
    };
  };
}
```

- `settings.desktop` 写入 `/etc/xdg/prelude/desktop.json`。已有的 `~/.config/prelude/desktop.json` 优先，图形设置只写用户文件。
- `settings.globalOptions`、`settings.inputMethod`、`settings.addons` 分别生成 `/etc/xdg/prelude/compat/` 中的 `config`、`profile` 和 `conf/<名称>.conf`。插件支持 `globalSection` 和 `sections`。每份文件依次查找用户的闻弦配置、系统的闻弦配置和原 Fcitx 5 配置。当前组里缺少闻弦时会自动补到末尾，保留已声明的默认项。
- `ignoreUserConfig = true` 仅限制兼容运行时。它会跳过用户 Fcitx 配置和用户词典，无法保存对应的学习结果。默认关闭。闻弦本身的隐私、学习和历史设置仍由用户管理。
- `quickPhrase` 和 `quickPhraseFiles` 的内容以及系统配置会进入其他本机用户可读的 Nix store。个人短语、密钥、聊天和输入记录请留在用户目录。

## 保留原框架

可以仅使用 overlay，无需导入闻弦模块。下面是 Fcitx 5 的写法。

```nix
{ inputs, pkgs, ... }:
{
  nixpkgs.overlays = [ inputs.prelude.overlays.default ];
  i18n.inputMethod = {
    enable = true;
    type = "fcitx5";
    fcitx5.addons = [ pkgs.fcitx5-prelude ];
  };
}
```

换用 IBus 时改为 `type = "ibus";` 和 `ibus.engines = [ pkgs.ibus-prelude ];`。安装后在所选框架里添加闻弦。直接引用包也支持 `pkgs.prelude-with-addons.override { addons = [ pkgs.fcitx5-rime ]; }`。

## 单独锁定桌面模型

可以从 GitHub 更新代码并保留本机的 WX05 五元模型、拼写模型和五份词表。从完整源码包的根目录执行以下命令，把七个文件放到单独的目录里。请使用空目录，确保 Nix 只导入指定资源。

```sh
dest="$HOME/.local/share/prelude/desktop-data"
mkdir -p "$dest"
cp data/desktop.bin data/spelling.bin data/lexicon.tsv data/bigram.tsv \
  data/wubi.tsv data/en_words.tsv data/en_bigram.tsv "$dest/"
```

在系统的 `flake.nix` 中保留 `inputs.prelude`，并添加资源输入。把 `USER` 换成实际用户名。其他需要重建这份系统配置的主机也需要能访问相同资源。

```nix
inputs.preludeData = {
  url = "path:/home/USER/.local/share/prelude/desktop-data";
  flake = false;
};
```

在上面的主机模块中添加这一项。该模块需要通过 `specialArgs` 接收 `inputs`。

```nix
i18n.inputMethod.prelude.desktopData = inputs.preludeData.outPath;
```

指定 `desktopData` 后会要求两份模型和五份词表齐全。缺文件时构建会失败，避免意外退回 WX01。只更新代码时运行 `nix flake update prelude`。有意替换资源后再执行 `nix flake update preludeData`，检查锁文件和构建结果。此配置只影响所选主机，在项目目录中直接执行 `nix build` 仍使用项目自身的资源。

## 资源、更新与验证

- Git 仓库不跟踪 `data/`。干净检出默认使用 WX01 轻量模型。Nix 按 SHA-256 固定闻弦 0.2.0 稳定包，仅提取五份中英文词表，构建不会运行 APK。首次下载需要网络或已有的固定输出缓存。
- 要用完整桌面模型，在具备资源的开发目录执行 `python3 platforms/package.py --source`，把生成的 `dist/native/Prelude-Native-Source.zip` 解压到独立目录。源码包提供本地词表、`desktop.bin` 和 `spelling.bin`，无需下载 APK。Nix 依赖仍需预先缓存或联网获取。
- 本地编译使用上面的 `-f nix/local.nix` 入口即可。若要把工作区提供给另一个 flake，请导出上述源码包并解压到单独的空目录。
- 也可把 `inputs.prelude.url` 设为解压后的 `path:/home/USER/Prelude-Native-Source`。源码包自带完整资源，此时可省略 `preludeData` 和 `desktopData`。

在系统配置目录中先锁定，再构建整台主机。将 `HOST` 替换为 `nixosConfigurations` 中的主机名。以下命令不会切换当前系统。

```sh
nix flake lock
# 后续只更新闻弦源码时执行
nix flake update prelude
nix build --no-link --no-write-lock-file --print-out-paths .#nixosConfigurations.HOST.config.system.build.toplevel
```

旧的 `pkgs.callPackage ./platforms/linux { ... }` 仍然可用。参见[各平台构建说明](native-input.md#nixos)。
