# 闻弦 · 英文词库和模型更新

Android 0.2.5 Beta（60）开始支持单独更新英文资源。首次安装和升级都保留内置 v1。测试频道的 v2 增加 122 个单词和 37 组搭配，共 50,122 个词、131,616 组搭配，沿用原有的候选与按键模型。0.2.4 及更早版本继续使用内置英语。

[测试目录第 6 版](https://apps.x12w.com/prelude/languages/v1/beta/manifest.json)中的英文包为 3,937,928 字节，SHA-256 为 `48f824317a7c953ac335865749427615094ad44392fdd52a0d804def1d5e90f6`。稳定频道仍使用内置资源。

## Android

英文按键即时写入当前输入框。输入 `teh`，空格、回车、切换语言或收起键盘都会保留这三个字母。点选 `the` 才改成 `the` 并补一个空格。点选表情或符号会替换本次拼写，末尾不加空格。自动补的空格在紧接着输入逗号、句号等标点时会让位，手动输入的空格保留。

在「预测引擎 → English」里，「纠错建议优先」决定建议的排序。应用试打区也采用相同的点选规则。

1. 首次设置时选择 English。英文键盘、词典、候选和按键模型都能离线启用，各自的开关保持独立。
2. 在「输入法」或「预测引擎」打开 English，点资源卡中的「检查更新」。有兼容的新版本时，先核对版本号和大小，再选择下载。检查本身不会替用户启用英语。
3. 下载完成后，应用会验证整个包，在后台换上用户已启用的组件。只开词典时不会运行下一词模型。英文更新不会改动中文键盘的按键模型。
4. 要撤销更新，点「恢复内置版本」。版型、切换列表、选词记录和学习开关都保留。恢复后无需再次下载即可输入。下载中断或验签失败时仍可使用上一版，已安装文件损坏或被撤回时回到随包资源。

语言包的周期检查、网络限制和频道选择沿用[语言资源设置](language-packs.md#语言资源更新)。更新包不含用户输入记录。关闭网络的本地预览包只能使用随包资源。

## 桌面和 iOS

桌面单按 Shift 切换英文直通。按 `Ctrl + Shift + E` 进入英文预测，再按一次返回中文。字母直接写到输入框。输入 `good mor` 后点选 `morning` 或按 Tab 补全为 `good morning`，词尾自动加空格。空格、数字、标点和回车均保留原拼写。

iOS 点选单词也会补一个空格。需要改写已有字母的纠错仅用于键盘刚刚输入且能核对的单词。光标前原有的英文只提供后缀补全。各端在无法确认待替换范围时保留原文，切换键盘或更新资源都不会自动接受候选。

- Linux 安装 `prelude-ime-cli` 或使用 Nix 构建里的 `bin/prelude`。Windows 打开解压目录，在 PowerShell 中把下列命令中的 `prelude settings` 换成 `.\prelude-settings.exe`。以平时输入的用户运行。
- Linux、Windows、macOS 都可以在[图形设置](desktop.md)的「语言包与词库」检查英文资源，选择稳定或测试频道。macOS 在输入法菜单中选择「闻弦设置…」。iOS 在闻弦宿主应用管理英文资源，按需检查稳定目录。宿主和键盘扩展需签入同一个 App Group。扩展只读取共享文件，不要求开启「允许完全访问」。未配置共享目录时保持离线内置版。参见 Apple 的[键盘扩展访问权限说明](https://developer.apple.com/documentation/uikit/configuring-open-access-for-a-custom-keyboard)。

| 命令 | 用途 |
| --- | --- |
| `prelude settings english status` | 离线查看已安装版本 |
| `prelude settings english check` | 获取目录，显示可用版本、大小及兼容性，同时处理签名撤回 |
| `prelude settings english install` | 重新获取和验证目录，下载并安装符合条件的英文包 |
| `prelude settings english restore` | 离线移除下载的英文版本，回到内置 v1 |

命令行检查和安装默认使用稳定频道。临时切换用 `--channel beta`。已复制到本地的官方目录可以用 `--catalog 目录` 指定。联网使用系统 `curl`，本地目录同样校验官方签名。旧目录没有英文条目时不会替换内置版本。

桌面和 iOS 均通过 [prelude-platform](../platforms/src/store.rs) 验证相同的资源。输入法进程不发起下载，已在输入的单词保留当前快照。更新文件 `english.update` 与用于恢复的版本和撤回信息 `english.policy` 存在各自用户目录。Linux 使用 `$XDG_DATA_HOME/prelude`，缺省为 `~/.local/share/prelude`。Windows 使用 `%LOCALAPPDATA%\Prelude`，macOS 使用 `~/Library/Application Support/Prelude`。恢复内置不会重置已知版本下限。

## 资源边界

英语保留语言代码 `en` 和键盘 ID `english`。内置词库、搭配表、候选模型、按键模型组成 v1。下载版从 v2 开始，四项一起校验、切换和恢复，未改动的部分可沿用原文件。用户不需要在更新后重新添加键盘。

- [目录打包器](../training/languages/package.py)在既有签名载荷中增加可选的 `english` 对象，与 `packs` 同级。两者使用相同的 `code`、`sha256`、`version`、`size`、`minApp` 字段。旧版客户端会跳过此字段，原七种语言可继续单独更新。原来不含 `english` 的目录依然有效。
- 文件仍以 SHA-256 命名，扩展名为 `.plp`，压缩后不超过 5 MiB。发布程序按 `packs` 的原顺序传输，再传英文文件。目录版本、单语言最高版、签名回执、撤回清单和跨频道规则沿用 [LanguagePacks](../android/src/com/shurufa/ime/LanguagePacks.java)。
- [PLE1 读取器](../android/src/com/shurufa/ime/EnglishArchive.java)只接收表格、标签和数值权重。模型结构和可替换区间由 APK 中的 `en-slots.bin` 确定。客户端校验模板摘要、区间、形状、有限数值和本地计算图摘要，执行候选和按键探测后才安装。超出该模板的模型结构变更需随新应用提供。
- 英文键位布局仍由应用管理。下载的按键权重只在英文布局上运行。中文混输可查当前英文公共词典，不能读取个人英文学习计数。

### PLE1 数据布局

GZIP 解压后依次为 4 字节 `PLE1`、大端 32 位版本、2 字节 `en`、32 字节模板 SHA-256，再接下表的六个区段。每段前有大端 32 位字节长度。文本使用 UTF-8 和 LF，词典和搭配以 Tab 分列，文件无表头。

| 顺序 | 输入文件或字段 | 上限 | 规则 |
| --- | --- | ---: | --- |
| 1 | `en_words.tsv` | 3 MiB | 小写单词、正整数频次。允许词内单个撇号。最多 90,000 个词，按频次降序 |
| 2 | `en_bigram.tsv` | 4 MiB | 前词、后词、正整数频次。两词均须在词典内。最多 250,000 组，同一前词的后词按频次降序，运行时取前 24 个 |
| 3 | 候选标签 | 256 KiB | `daily-en.bin` 内的 12,286 个输出标签，须与权重顺序对应且在词典中 |
| 4 | 候选权重 | 3 MiB | 按本地模板规定的顺序提取定长数值，保留小端浮点数和 int8 |
| 5 | 按键权重 | 2 MiB | 从兼容的 `keys.onnx` 提取，独立于候选模型 |
| 6 | `NOTICE.txt` | 192 KiB | 该包的数据来源、授权和变更说明 |

## 在本地验证一个更新

在工程根目录执行。以下命令仅写入临时目录，签名使用一次性测试密钥。需要工作区中的中英文数据、Python 3、OpenSSL 和当前模型。预置的 v1 文件保持原样。

```bash
set -euo pipefail
work=$(mktemp -d)
src=training/languages
python3 "$src/english_pack.py" --seed "$work/input/en/pack"
python3 "$src/adapt_lexicon.py" "$work/delta" --english data
cp "$work/delta/english/"{en_words,en_bigram}.tsv "$work/input/en/pack/"
openssl ecparam -name prime256v1 -genkey -noout -out "$work/temporary.pem"
python3 "$src/package.py" "$work/input" "$work/catalog" --key "$work/temporary.pem" \
  --channel beta --code en --version 2 --serial 1 --min-app 60
python3 "$src/test_english_pack.py"
```

示例使用[英文增量的完整合并表](../training/languages/lexicon/README.md)。单独的增量文件缺少旧词和模型标签，不能直接打包。正式制作资源时应补齐 `NOTICE.txt`，并使用 `--previous` 载入上一份已验证的目录，保持其他语言的版号和内容不变。测试密钥只用于本地验证。

若同时更新模型，把训练所得兼容的 `daily-en.bin` 和 `keys.onnx` 放进同一 `en/pack` 目录再打包。仅在应用引入新计算图时才需用安装了 ONNX 的 Python 运行 `english_pack.py --write-template`，同步更新资源哈希并提高最低应用版本。不要把 `preludefixture` 等测试词或用于改变输出的测试参数放入正式包。

## 本轮验证

2026 年 12 月 17 日，Linux 上的 `prelude-settings` 通过 HTTPS 读取并验证稳定和 Beta 两份正式目录。两边都没有提供独立英文包，保留内置 v1。Android 联网预览从稳定目录下载了另外七种语言，断网重启后仍能恢复七份回执和全部 21 个版型。

- 用临时签名依次验证七种语言、加入英文、单独更新日语、将相同文件复制到隔离的稳定目录。英文和日语的升级互不覆盖。两个频道分别覆盖版本回滚、错误摘要、下载中断、损坏重装、旧回执及撤回。
- 使用有意修改的测试参数分别改变下一词和下一键输出。恢复内置版本后保留个人计数。Android 14 模拟器以测试版本号 60 在九种界面语言下完成更新和恢复检查。
- 原生端用临时签名和独立目录验证新词、下一键概率、输入中换包、恢复和损坏重装。Linux 在 GTK 3 验证 Fcitx 5 和 IBus，Windows 在 Wine 验证 32 位和 64 位。Apple 核心库完成交叉编译，应用和键盘扩展仍需在有 Apple SDK 的设备上验证。
- 用真实增量新增 122 个词和 37 组搭配。原有 50,000 个词的空格确认结果不变。新词原先有 22 个会被误改，更新后在三种大小写、两种隐私状态的 732 个组合中均保留原词。
- 对只有一个前词且跟随词集中的输入，按频次给词库搭配少量权重，避免新词因暂未进入模型标签表而消失。37 组定向样例的前三命中由内置版的 4 组升至更新词表后的 9 组，再升至融合后的 23 组。该组用于功能验证，不能代表通用命中率。
- 另以相同的内置英文资源回放 41,502 个独立下一词位置，前三从 16,384 到 16,385，新增命中 3 次、失去 2 次。长上下文集 16,740 个位置的前三均为 7,803 次。两组单独统计。
