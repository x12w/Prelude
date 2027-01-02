import QtQuick
import QtQuick.Controls.Basic
import Prelude 1.0

Column {
    id: terminal
    required property var host
    width: parent.width
    readonly property var catalog: appModel.terminalCatalog
    readonly property bool valid: !!host.settings["tui.valid"]

    Form.Title { text: "TUI" }
    Form.Group {
        Form.SwitchRow {
            name: "tui.enabled"; glyph: "terminal"
            title: host.ui("自动启用终端输入")
            description: host.ui("新开的本地终端和窗格自动使用 TUI")
            available: terminal.valid
        }
        Form.Divider {}
        Form.Setting {
            title: host.ui("在新窗口中试用")
            description: host.ui("Ctrl + 空格 切换中文，Ctrl + ] 备用。")
            glyph: "keyboard"
            Form.NavAction {
                objectName: "openTerminal"
                text: host.ui("打开终端")
                glyph: "link"; filled: true
                onClicked: appModel.openTerminal()
            }
        }
    }
    Form.Note {
        visible: !terminal.valid
        topPadding: 8
        text: host.ui("无法保存终端设置，请检查 tui.json")
    }

    component Choice: Form.Setting {
        id: row
        required property string key
        readonly property var entries: terminal.catalog[key] || []
        Form.CatalogPicker {
            id: choice
            objectName: "tui." + row.key
            width: Math.min(254, Math.round(row.width * 0.48))
            enabled: terminal.valid && count > 0
            Accessible.name: row.title
            model: row.entries.map(entry => terminal.host.ui(entry[1]))
            selectedIndex: row.entries.findIndex(entry => entry[0] === terminal.host.settings["tui." + row.key])
            displayText: selectedIndex < 0 ? terminal.host.ui("自定义") : currentText
            onActivated: index => {
                if (!appModel.setTerminal(row.key, row.entries[index][0])) syncSelection()
            }
        }
    }

    Form.Title { text: host.ui("终端外观") }
    Form.Group {
        Choice { key: "preset"; title: host.ui("风格预设"); glyph: "spark" }
        Form.Divider {}
        Choice { key: "style"; title: host.ui("外形"); glyph: "keyboard" }
        Form.Divider {}
        Choice { key: "colors"; title: host.ui("配色"); glyph: "palette" }
        Form.Divider {}
        Choice { key: "layout"; title: host.ui("排列方式"); glyph: "tune" }
    }
    Form.Note {
        topPadding: 12; leftPadding: 6
        text: host.ui("只影响终端里的候选框，已打开的终端会立即更新。")
    }
    Form.Title { text: host.ui("常用命令") }
    Form.Group {
        Repeater {
            model: [[host.ui("当前终端"), "prelude tui start"],
                    [host.ui("打开闻弦设置"), "prelude tui settings"],
                    [host.ui("查看状态"), "prelude tui status"]]
            delegate: Form.Setting {
                required property var modelData
                title: modelData[0]; glyph: "terminal"
                Form.Copy {
                    anchors.verticalCenter: parent.verticalCenter
                    font.family: "monospace"
                    font.pixelSize: SettingsStyle.textLabel
                    text: modelData[1]
                }
                Form.IconAction {
                    objectName: "copy." + modelData[1]
                    text: terminal.host.ui("复制")
                    Accessible.name: text + " " + modelData[1]
                    glyph: "copy"
                    onClicked: terminal.host.library.copy(modelData[1])
                }
            }
        }
    }
}
