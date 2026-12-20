# 闻弦键盘与候选窗外观

桌面候选窗与 Android 共用 12 种样式。第二辑的 8 种样式也可用于 iOS。各设备独立保存外观偏好。可直接使用推荐色，也可选 16 种强调色之一。

**按样式记住颜色**默认关闭，换样式时沿用现有配色选择。开启后，首次使用其他样式时优先使用推荐色，再次使用时恢复自己选过的颜色。关闭开关会保留当前选色。Android 的自定义图片方案仍保留自己的颜色。桌面版与 Android 从「外观」切换，iOS 可在应用内或键盘的外观菜单中选择。

## 第二辑

| 样式 | 推荐色 | 识别特征 |
| --- | --- | --- |
| 青花瓷 | 钴蓝 | 细瓷边、蓝白纹饰 |
| 朱印信笺 | 朱砂 | 纸色底、红印和细线 |
| 极简无框 | 深青 | 用留白区分内容 |
| 几何拼色 | 橘红 | 直角分区、对比色块 |
| 奶油软糖 | 覆盆子 | 大圆角、柔和分层 |
| 复古打字机 | 黄铜 | 等宽字、圆形序号或键帽 |
| 像素终端 | 荧光绿 | 点阵装饰、方角和终端色 |
| 日落霓虹 | 兰紫 | 渐变边缘、深浅双色 |

| 青花瓷 | 复古打字机 | 日落霓虹 |
| --- | --- | --- |
| ![青花瓷](images/edition-porcelain.png) | ![复古打字机](images/edition-typewriter.png) | ![日落霓虹](images/edition-neon.png) |

以上是 Android 14 模拟器上的试打预览。简化装饰可收起纹样。圆形键帽沿用原来的触摸矩形，外观不改变分体中缝、按键顺序和符号手势。

## 桌面预览

三个桌面版都可以在「晚霞」这组示例里点词、翻页、切换配套背景和纯色背景。竖排预览每页展示三个词，真实试打使用已配置的候选数量。背景不改变系统桌面。

![Linux 日落霓虹样式与配套背景](images/desktop-linux-looks.png)

## Windows 和 macOS

在「外观」选择样式、推荐色或独立强调色，调整明暗、字号和排列。设置页和输入服务共用候选排版与命中区域。Windows 用系统字体和 DirectWrite 绘制候选内容，macOS 用 AppKit。系统字体不同，长词换行位置可能不同。

![Windows 像素终端样式预览，在 Wine 中运行](images/desktop-win-looks.png)

选大字号时，候选窗根据光标上下的可用空间排列。高度有限时自动分列，竖排按先上后下、再从左到右的顺序阅读。补全项带有读音提示，例如「你好运 · yun」点选后只写入「你好运」。

![Windows 试打区内 22 pt 的九个候选](images/desktop-win-large.png)

## iOS 和 iPadOS

保留原生键盘样式。第二辑单独设置样式、明暗、强调色和装饰。可以使用 App Group 时从宿主修改，扩展只读。没有共享目录时，可在键盘的输入方式菜单中调整并保存在扩展自己的目录。不需要为外观开启完全访问。

## Linux 独立版

在「键盘外观」里点选示例词或翻页，调整字号和排列方式时预览会跟着变化。回到「试打与输入」试打，输入中途也可以在这两页之间往返。[查看使用范围与兼容说明](native-input.md#候选窗外观)

![Linux 液态玻璃、紫藤和深色模式](images/appearance-linux.png)

## Android 键盘

打开 **外观 → 配色与按键样式**，点选键帽小样即可应用。上方显示当前键盘的完整预览。点圆点换色时保留键形，默认在点其他键形时保留配色。首次设置也能使用同一组小样。[查看外观页](images/appearance-picker.png)

点颜色名称旁的还原图标可恢复当前内置样式的推荐色。已使用推荐色时，图标会隐藏。「外观 → 显示 → 减少透明度」让两种玻璃样式改用实色底，关闭窗口模糊。自选背景与手动调整的键面透明度会保留。[查看模拟器界面](images/appearance-android-liquid.png)

原有的标准、扁平、圆润、小圆角和经典仍可选。加上第一辑四款、第二辑八款，共有 17 种键形、16 种配色和 272 种组合。显示模式可以跟随系统，也可以固定为浅色或深色。切换外观不会改变键位、尺寸、符号或手势。

## 第一辑

下图由 Android 14 模拟器上的键盘预览生成。点图可查看细节。

| 样式和示例配色 | 浅色 | 深色 |
| --- | --- | --- |
| **磨砂透明 · 海洋蓝**<br>柔化背景，保留半透明键面和纤细边缘。 | ![浅色磨砂透明](images/appearance-frosted-light.png) | ![深色磨砂透明](images/appearance-frosted-dark.png) |
| **液态玻璃 · 紫藤**<br>圆弧键帽局部放大底图波纹，上下边缘带有高光。 | ![浅色液态玻璃](images/appearance-liquid-light.png) | ![深色液态玻璃](images/appearance-liquid-dark.png) |
| **机械键帽 · 青竹绿**<br>键帽有侧壁，按下时下沿变浅。用配色区分功能键。 | ![浅色机械键帽](images/appearance-mechanical-light.png) | ![深色机械键帽](images/appearance-mechanical-dark.png) |
| **高对比 · 石墨灰**<br>黑白键面和清晰的轮廓突出字母、数字及辅助符号。 | ![浅色高对比](images/appearance-contrast-light.png) | ![深色高对比](images/appearance-contrast-dark.png) |

## 玻璃效果

- **普通停靠**　Android 12 及以上的设备在支持并启用[系统窗口模糊](https://source.android.com/docs/core/display/window-blurs?hl=zh-cn)时，可在半透明底图下看到柔化的应用背景。实际效果也取决于应用在键盘下方显示的内容。输入法不截屏。
- **本地底图**　系统不支持或临时关闭模糊时，两种玻璃样式使用键盘自身的渐变。外观预览、悬浮、分体、全屏手写、密码框和隐私模式也使用本地效果，避免模糊键盘以外的应用区域。
- **自己的照片**　先选好内置样式和颜色，在「我的方案」下点「新建方案」，选择「键盘背景」。磨砂透明会更明显地柔化图片，液态玻璃保留更多细节。可单独调整按键透明度和文字颜色。原图不变，切换到标准样式即可查看清晰背景。单独指定的按键图片优先显示。

## 选用这些样式的依据

[Gboard](https://support.google.com/gboard/answer/6102154?hl=zh-Hans)提供颜色和照片背景。[百度输入法的 iOS 版](https://apps.apple.com/cn/app/id916139408)提供透明磨砂的液态玻璃效果。[SwiftKey 的 Android 版](https://support.microsoft.com/en-gb/swiftkey-keyboard/accessibility-in-microsoft-swiftkey-keyboard)内置可手动选择的高对比主题。闻弦将柔焦和带高光的玻璃分开，另提供有明显下压反馈的机械键帽，以及强调键位边界的高对比样式。所有键面和底图均由闻弦绘制。

## 验证

用同一把测试密钥构建 [Android 预览包](../android/build-preview.sh)和[设备测试包](../android/devicetest/languages/build.sh)，后者可用 `--builtin`。在独立模拟器安装两个包后执行以下命令。

```sh
adb shell am instrument -w com.shurufa.preview.languages/com.shurufa.ime.LookUiTest
```

[外观测试](../android/devicetest/languages/LookUiTest.java)使用隔离的偏好和图片目录，检查新旧方案编号、切回默认配色、样式与配色选择、按样式记色、自定义方案隔离、深浅色渲染、分体中缝、图片模糊以及减少透明度时的自选图片。实时窗口模糊另在支持该功能的设备上试打，切换系统模糊开关、隐私模式和悬浮窗口，确认底图可以自动切换。
