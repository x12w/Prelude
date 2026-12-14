# 闻弦的验证码辅助输入可行性

调研时间为 2026 年 12 月 14 日至 15 日。范围是 Android 版 Prelude（闻弦）作为用户选定的输入法，为其他应用的当前输入框提供帮助。

**建议先支持系统提供的填充建议，再考虑用户主动复制后的一次性填入。** 可以让用户少切换一次应用。能否在收到短信的瞬间出现验证码，取决于系统、当前应用和自动填充服务的配合，普通第三方键盘无法保证全覆盖。

## 当前边界

应用的 [清单](../android/AndroidManifest.xml) 指定最低 API 26、目标 API 34。已有下载进度通知权限，没有短信读取、通知监听或自动填充服务。当前的 [输入法声明](../android/res/xml/method.xml) 尚未声明行内填充。[输入服务](../android/src/com/shurufa/ime/ShurufaIME.java) 把密码、验证码提示以及要求禁用个性化学习的输入框当成隐私场景。应保留这层保护。

0.1.51 Beta 提供普通文本的「快捷粘贴」。下表里的验证码专用功能均为技术评估。闻弦未接入短信、通知或验证码读取，测试组件也未打入应用。

## 方案比较

| 路径 | 能拿到什么 | 前提及建议 |
| --- | --- | --- |
| 系统行内自动填充 | 在键盘上展示提供方绘制的建议，用户点选后由系统填入 | Android 11 起可用。需要宿主、用户选定的自动填充服务和键盘支持。键盘无须读取短信，建议内容在选择前对键盘不可见。优先验证。[Android 行内填充](https://developer.android.com/identity/autofill/ime-autofill) |
| 用户主动复制 | 复制到系统剪贴板的当前文字 | 默认输入法可在系统允许的情况下获取当前条目。可只在前台、用户明确允许时处理。不依赖 Google 服务，也无法覆盖从未复制过的消息。[ClipboardManager](https://developer.android.com/reference/android/content/ClipboardManager) |
| SMS Retriever | 指定应用的校验短信 | 依赖 Google Play 服务和包含应用哈希的短信模板。适用于发送方与登录应用的协作，闻弦无法代替任意目标应用声明哈希。[SMS Retriever](https://developers.google.com/identity/sms-retriever/overview) |
| SMS User Consent | 用户同意交给请求应用的一条符合条件的消息 | 针对主动发起的验证流程，需要逐次系统确认。键盘并不知道哪个应用发起了哪一次验证。无需为通用键盘加入这条路径。[官方选择指南](https://developers.google.com/identity/sms-retriever/choose-an-api) 和 [单条确认机制](https://developers.google.com/identity/sms-retriever/user-consent/request) |
| Google 短信验证码自动填充 | 自动填充服务在用户授权下获取验证码 | 面向用户指定的自动填充服务。默认输入法身份不会自动取得该角色。另建一个服务还会与用户常用密码管理器竞争，不建议。[SmsCodeAutofillClient](https://developers.google.com/android/reference/com/google/android/gms/auth/api/phone/SmsCodeAutofillClient) |
| 读取通知或短信 | 权限范围远大于本需求，且可能拿不到验证码 | Android 15 起向不受信任的通知监听器遮蔽检测到的验证码。Google Play 对短信权限有默认处理程序及例外资格限制。排除这两条路径。[Android 15 通知变化](https://developer.android.com/about/versions/15/behavior-changes-all#otp-redaction) 和 [Google Play 短信权限要求](https://support.google.com/googleplay/android-developer/answer/10208820) |

## 实验结果

### 系统原生行内建议

在一台全新 Android 14（API 34）模拟器上单独安装临时测试 APK，内含单字段示例页面、测试输入法和只响应该示例页面的测试填充服务。该系统没有安装 Google Play 服务。输入框声明 `smsOTPCode`，服务返回固定的六位测试数字，不接收短信、不查看编辑框内容、不联网。系统渲染使用 AndroidX Autofill 1.3.0 的行内建议样式。

| 关闭填充服务 | 服务提供一条合成建议 | 点选一次后 |
| --- | --- | --- |
| ![关闭服务后测试框为空](images/inline-disabled.png) | ![系统将测试建议放入预留栏](images/inline-before.png) | ![六位数字已填入并且建议消失](images/inline-after.png) |

测试输入法在 `onCreateInlineSuggestionsRequest` 中声明一个可用位置。服务收到请求后，输入法在 `onInlineSuggestionsResponse` 收到 1 条建议并成功挂载 `InlineContentView`。点选后，UI 自动化核对了输入框中的六位测试数字，建议数量回到 0。关闭填充服务并重新进入示例页，输入框保持为空。实验结束后已恢复测试设备设置并卸载测试组件。

### 在闻弦数字键盘上复测

另用当前源码制作了一个独立包名的临时离线构建。仅在上述示例应用中请求一个行内建议，用容器把系统视图叠放在现有 48 dp 顶栏。没有向示例服务传递任何真实消息。这次临时构建只覆盖普通停靠状态，未将实验代码、测试服务、依赖或行内填充声明合入产品。

| 顶栏出现系统提供的测试建议 | 点选后回到原有顶栏 | 关闭服务，再手动按 1 |
| --- | --- | --- |
| ![闻弦数字键盘的顶栏显示合成建议](images/ime-proof-before.png) | ![示例输入框完成填入，恢复原有顶栏](images/ime-proof-after.png) | ![没有服务时，数字键可以正常输入](images/ime-proof-manual.png) |

在 720 × 1560 的屏幕上，点选后自动化断言示例输入框内容为 `123456`，行内建议随后清空。关闭服务重开页面，确认输入框为空，手动按 `1` 得到 `1`。比较四张截图中从 y = 1020 到 1463 的整个按键区，319,680 个像素均相同。这验证了展示前后按键没有位移。未测量过渡帧或闪烁。临时构建已卸载，设备恢复原输入法和填充设置。

这些结果只证明 Android 原生行内显示和填入链路可行。**测试服务直接提供了合成建议，实验没有验证真实短信的自动识别、厂商服务的覆盖率或其他应用的兼容性。** 系统行内建议也可能是账号、密码等其他内容，输入法不能把它们全部标成“验证码”。[Android 行内建议接口](https://developer.android.com/identity/autofill/ime-autofill)说明了输入法与填充服务各自的职责。

## 国内设备与交互参考

[百度输入法华为版的说明](https://consumer.huawei.com/cn/support/content/zh-cn15877952/)介绍了候选区的一键填入开关。[小艺输入法的说明](https://consumer.huawei.com/cn/support/content/zh-cn16082544/)限定了 HarmonyOS 版本和应用服务模式。两者可参考的地方是让用户控制开关、在候选区点选以及操作后立即收起。这些厂商说明没有给第三方 Android 输入法提供跨应用、跨机型通用的短信接口。普通 Android、没有 Google Play 服务的 Android 设备、原生鸿蒙应分别评估。

## 推荐实现顺序

1. **系统建议。** 在 API 30 以上为输入法提供行内建议请求和响应处理。由现有键盘容器承载系统提供的视图，保留原有点选行为。异步返回时先核对编辑会话和当前容器，标记变更后丢弃旧回调。只在系统确实返回建议时占用顶栏，清空后恢复原内容。目前的 [KeyboardView](../android/src/com/shurufa/ime/KeyboardView.java) 自绘按键和候选，系统提供的视图需要放到 [FullHand](../android/src/com/shurufa/ime/FullHand.java) 的停靠与悬浮容器里，并在切换容器时同步移除。限制高度和条数，避免更改键盘总高度。系统无建议、服务关闭或视图创建失败时，保留宿主原有的填充入口。优先实测普通验证码框与多格验证码框，宿主可以通过 [短信验证码自动填充提示](https://developer.android.com/identity/autofill/autofill-optimize) 标明字段用途。不能假定所有宿主都提供这些提示。
2. **复制后辅助。** 单独征得用户同意。仅在当前输入框可信、允许处理且用户主动请求时提供一次性入口。系统标记敏感的剪贴内容始终跳过。不能仅凭四到八位数字判断用途，日期、单价、快递尾号和银行卡片段都可能误判。出现多个可能的值时保留手动选择，不默认填入，也不自动提交表单。密码框、无痕窗口和本机隐私开关保持原保护，不能为方便识别而整体放开隐私限制。
3. **生命周期。** 不将验证码交给候选、按键、学习或历史模块，不落日志、磁盘或网络。切换输入框、剪贴板变化、键盘隐藏和超时，均应作废当前建议。点按时重新核对输入会话，防止把内容填到另一应用。系统建议和本地粘贴分开，绝不读取或解析提供方渲染的内容。

## 真机验证清单

| 场景 | 验收结果 |
| --- | --- |
| Android 8–10 | 不调用行内 API，仍能手动粘贴 |
| Android 11–14，启用或禁用自动填充服务 | 有建议时能点选一次，无建议时仍可打字，普通键盘高度不跳动 |
| Android 15 及以上 | 无须授权通知读取。密码管理器和宿主自带的验证码填入仍然可用 |
| 无 Google 服务的国产系统 | 使用系统已有的填充提供方或手动复制。按具体机型记录是否收到系统建议，不能假设各厂商都支持 |
| 多格验证码、WebView、快速切应用、短信已过期、剪贴板已变动 | 不重复填入，不使用过期内容，跨会话失效 |
| 隐私检查 | 只用合成消息。检查历史、学习文件、按键统计和日志中没有测试内容，敏感剪贴条目不出现在快捷栏或历史中 |

以上为待执行的产品兼容性验证计划。模拟器的合成建议实验和普通文本粘贴测试，均不能替代短信和厂商系统的真机测试。
