# 闻弦键盘与候选窗外观

Linux 独立版与 Android 共用四款新样式的名称和推荐色。两端独立保存外观偏好，切换样式时保留已选颜色。

## Linux 独立版

在「外观」里点选示例词或翻页，调整字号和排列方式时预览会跟着变化。回到「输入设置」试打，输入中途也可以在这两页之间往返。[查看使用范围与兼容说明](native-input.md#候选窗外观)

![Linux 液态玻璃、紫藤和深色模式](images/appearance-linux.png)

## Android 键盘

打开 **外观 → 配色与按键样式**，点选键帽小样即可应用。上方显示当前键盘的完整预览。点圆点换色时保留键形，点其他键形时保留配色。首次设置也能使用同一组小样。[查看外观页](images/appearance-picker.png)

点颜色名称旁的还原图标可恢复当前内置样式的推荐色。已使用推荐色时，图标会隐藏。「外观 → 显示 → 减少透明度」让两种玻璃样式改用实色底，关闭窗口模糊。自选背景与手动调整的键面透明度会保留。[查看模拟器界面](images/appearance-android-liquid.png)

原有的标准、扁平、圆润、小圆角和经典仍可选。加上以下四种样式，共有九种键形、八种配色和 72 种组合。显示模式可以跟随系统，也可以固定为浅色或深色。切换外观不会改变键位、尺寸、符号或手势。

## 四种新样式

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

[外观测试](../android/devicetest/languages/LookUiTest.java)使用隔离的偏好和图片目录，检查新旧方案编号、切回默认配色、样式与配色选择、深浅色渲染、分体中缝、图片模糊以及减少透明度时的自选图片。实时窗口模糊另在支持该功能的设备上试打，切换系统模糊开关、隐私模式和悬浮窗口，确认底图可以自动切换。
