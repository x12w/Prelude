import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    required property var host
    id: systemPage
    width: parent.width
    Rectangle {
        width: parent.width; height: systemGroup.height + 42
        radius: SettingsStyle.radiusCard; color: SettingsStyle.surface
        border.width: 1; border.color: SettingsStyle.outline
        Column {
            id: systemGroup
            x: 22; y: 20; width: parent.width - 44; spacing: 10
            RowLayout {
                width: parent.width
                Column {
                    Layout.fillWidth: true; spacing: 4
                    Form.Copy { text: host.serviceTitle; font.pixelSize: 20; font.weight: Font.DemiBold }
                    Form.Copy { text: [host.status.platform, host.status.routes].filter(Boolean).join(" · "); color: SettingsStyle.muted; font.pixelSize: 13 }
                }
                ServiceButton { host: systemPage.host; visible: host.status.standalone && (host.status.independent || host.status.kwin || !host.status.wayland) }
            }
            Form.Note {
                text: !host.status.standalone ? host.ui("请在 Fcitx 5 或 IBus 的输入法列表中添加「闻弦」。可按 Ctrl + Shift + F10 打开设置。") :
                    host.status.managed ? host.ui("登录时由系统启动闻弦。请在系统配置中更改。") :
                    host.status.independent ? host.ui("启用后随桌面登录启动。重新登录让所有应用加载新的输入设置。") :
                    host.status.kwin ?
                    (host.status.selected ? (host.status.restorable ?
                        host.ui("KWin 已选择闻弦。恢复时，会切回上次备份的输入法。") :
                        host.ui("可在「系统设置 → 虚拟键盘」中切换输入法。")) :
                        host.ui("启用后，KWin 会切换到闻弦。原输入法的选择会先备份，之后可在这里恢复。")) :
                    host.status.wayland ? host.ui("请在桌面环境的输入法设置里选择「闻弦输入法」。") :
                    host.status.other ? host.ui("当前服务占用了输入接口。请先退出 Fcitx 5，再启动闻弦。") :
                    host.ui("关闭设置窗口后，已启动的输入服务会继续运行。")
            }
            Form.Note {
                visible: host.status.independent && host.status.wayland && !host.status.pending &&
                         (host.status.enabled || !!host.status.canEnableGnome)
                text: host.status.nativeWayland ?
                    (host.status.privateGtk && host.status.gtkProfile === "wayland" ?
                        host.ui("已选择 GTK 原生输入。请重新登录使设置生效。") :
                     host.status.privateGtk ?
                        host.ui("GTK 3 使用私有模块索引，沙盒中的 GTK 3 应用可能无法输入。") :
                        host.ui("原生输入已接通。支持 Wayland 文本输入的沙盒应用可使用闻弦。")) :
                    host.status.canEnableGnome ?
                        host.ui("启用扩展后，闻弦可在支持 Wayland 文本输入的应用和沙盒中显示候选。") :
                    host.status.gnome ?
                        host.ui("请在 GNOME 扩展中启用「Prelude Input Method」，再重新启用闻弦。") :
                    host.status.kwin && !host.status.selected ?
                        host.ui("可在「系统设置 → 虚拟键盘」中切换输入法。") :
                        host.ui("Wayland 原生输入尚未接通，沙盒应用可能无法使用闻弦。")
            }
            Form.NavAction {
                objectName: "enableGnome"
                visible: !!host.status.canEnableGnome && !host.status.pending
                text: host.ui("启用 GNOME 扩展与原生输入")
                onClicked: appModel.system.enableGnome()
            }
            Form.NavAction {
                objectName: "useNativeGtk"
                visible: !!host.status.canUseNativeGtk && !host.status.pending
                text: host.ui("改用 GTK 原生输入")
                onClicked: appModel.system.useNativeGtk()
            }
            Form.Note {
                visible: !!host.status.manual
                text: host.ui("此窗口管理器不读取自动启动目录，请在它的配置中加入 prelude service start。")
            }
            Form.Note {
                // Report only the Qt module loaded by this process. Other
                // applications can have a different plugin search order.
                visible: host.status.module !== "other" && (!host.status.independent || host.status.module === "prelude-local")
                color: host.status.module === "fcitx" && host.status.standalone &&
                       host.settings.nativePanel ? SettingsStyle.accentInk : SettingsStyle.muted
                text: host.status.module === "prelude-local" ? host.ui("本窗口使用闻弦直连模块。") :
                    host.status.module === "prelude" ? host.ui("本窗口已加载闻弦 Qt 模块。") :
                    host.status.standalone && host.settings.nativePanel ?
                    host.ui("本窗口加载了系统 Qt 模块。若样式不同，请安装闻弦 Qt 模块，重新登录后再打开应用。") : ""
            }
            // A real Qt text client. No trial engine or synthetic keys.
            Form.Field {
                id: systemTest
                width: parent.width
                placeholderText: host.ui("在这里测试当前系统输入法")
                Accessible.name: host.ui("测试当前系统输入法")
                rightPadding: 48
                maximumLength: 2048
                enabled: !host.status.pending
                onVisibleChanged: if (!visible) clear()
                Form.IconAction {
                    anchors.right: parent.right; anchors.rightMargin: 6
                    anchors.verticalCenter: parent.verticalCenter
                    glyph: "close"; text: host.ui("清空系统试打")
                    visible: systemTest.text.length > 0 || systemTest.inputMethodComposing
                    onClicked: {
                        if (systemTest.activeFocus) Qt.inputMethod.reset()
                        systemTest.clear()
                        systemTest.forceActiveFocus()
                    }
                }
            }
        }
    }
    Form.Title { text: host.ui("终端输入"); visible: !!appModel.terminalCatalog.style }
    Form.Group {
        visible: !!appModel.terminalCatalog.style
        Form.SwitchRow {
            name: "tui.enabled"; glyph: "terminal"
            title: host.ui("自动启用终端输入")
            description: host.ui("新开的本地终端和窗格自动使用 TUI")
            available: !!host.settings["tui.valid"]
        }
        Form.Divider {}
        Form.Setting {
            title: host.ui("终端外观"); glyph: "palette"
            Form.NavAction { text: host.ui("打开"); glyph: "next"; onClicked: host.navigate(SettingsPages.Terminal) }
        }
    }
    Form.Title { text: host.ui("常用快捷键") }
    Form.Group {
        Repeater {
            model: [
                [host.ui("启用或关闭输入法"), host.ui("Ctrl + 空格")],
                [host.ui("打开闻弦设置"), "Ctrl + Shift + F10"],
                [host.ui("切换快捷列表中的输入方式"), "Ctrl + Shift + G"],
                [host.ui("全部输入法"), "Ctrl + Shift + F9"],
                [host.ui("表情面板"), "Ctrl + Shift + ;"],
                [host.ui("剪贴板候选（需启用）"), "Ctrl + Shift + F11"],
                [host.ui("切换英文直通"), "Shift"],
                [host.ui("切换拼音和五笔"), "Ctrl + Shift + F12"],
                [host.ui("切换英文预测"), "Ctrl + Shift + E"],
                [host.ui("接受英文补全"), "Tab"],
                [host.ui("切换中英文标点"), "Ctrl + ."],
                [host.ui("候选翻页"), "PgUp / PgDn"]
            ]
            delegate: Item {
                required property int index
                required property var modelData
                width: parent.width; height: 47
                Rectangle { x: 18; width: parent.width - 36; height: 1; visible: index !== 0; color: SettingsStyle.outline }
                Form.Copy { x: 20; height: parent.height; text: modelData[0]; font.pixelSize: 14 }
                Rectangle {
                    width: kbd.width + 20; height: 29
                    anchors.right: parent.right; anchors.rightMargin: 18; anchors.verticalCenter: parent.verticalCenter
                    color: SettingsStyle.control; radius: 7
                    border.width: 1; border.color: SettingsStyle.outline
                    Form.Copy { id: kbd; anchors.centerIn: parent; text: modelData[1]; font.pixelSize: 13; color: SettingsStyle.ink }
                }
            }
        }
    }
    Form.Note {
        topPadding: 14; leftPadding: 6
        text: host.ui("这里列出默认按键。系统里修改过的切换键会优先使用。")
    }
}
