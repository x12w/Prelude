import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    required property var host
    width: parent.width
    Form.Note { text: host.ui("单按 Shift 临时直通英文。Ctrl + Shift + G 仅轮换下方选中的输入法。"); leftPadding: 6 }
    Form.Title { text: host.ui("快捷切换") }
    Flow {
        width: parent.width-12; x: 6; spacing: 8
        Repeater {
            model: host.availableMethods
            delegate: Form.NavAction {
                id: cycleItem
                required property int modelData
                readonly property var row: host.methods[modelData]
                readonly property string key: "cycle."+row[0]
                filled: Boolean(host.settings[key])
                text: row[1]
                reserveGlyph: true
                glyph: filled ? "ok" : ""
                Accessible.role: Accessible.CheckBox
                Accessible.checked: filled
                Accessible.name: host.ui("快捷切换 ")+text
                onClicked: appModel.setOption(key,filled?0:1)
            }
        }
    }
    Form.Note { text: host.ui("未选中的输入法仍可在菜单里使用。上下移动输入法即可调整切换顺序。"); topPadding: 10; leftPadding: 6 }
    Form.Title { text: host.ui("启用与排序") }
    Form.Group {
        Repeater {
            model: host.order
            delegate: Column {
                id: methodItem
                required property int modelData
                required property int index
                readonly property var row: host.methods[modelData]
                readonly property bool installed: Boolean(host.settings["installed."+row[0]])
                readonly property bool active: Boolean(host.settings["enable."+row[0]])
                readonly property bool primary: host.settings.default === modelData
                width: parent.width
                Form.Divider { visible: methodItem.index>0 }
                Form.Setting {
                    glyph: methodItem.primary ? "ok" : "keyboard"
                    title: methodItem.row[1]
                    description: methodItem.row[3] + (methodItem.installed ? "" : host.ui(" · 未下载"))
                    Form.NavAction {
                        text: host.ui("获取语言包"); visible: !methodItem.installed
                        onClicked: host.openPacks("languages",methodItem.row[0])
                    }
                    Form.NavAction {
                        visible: methodItem.active && methodItem.installed
                        text: methodItem.primary ? host.ui("默认") : host.ui("设默认")
                        enabled: !methodItem.primary
                        subtle: !methodItem.primary
                        onClicked: appModel.setOption("default",methodItem.modelData)
                    }
                    Form.IconAction {
                        visible: methodItem.installed
                        text: methodItem.row[1]+host.ui("的预测设置"); glyph: "tune"
                        onClicked: host.restrictMode(methodItem.modelData)
                    }
                    Form.IconAction {
                        visible: methodItem.active && methodItem.installed
                        text: host.ui("试打 ")+methodItem.row[1]; glyph: "edit"
                        onClicked: host.tryMode(methodItem.modelData)
                    }
                    Form.IconAction {
                        visible: methodItem.active; rotation: -90
                        enabled: methodItem.index>0
                        text: host.ui("上移"); glyph: "arrow"
                        onClicked: host.library.edit("move",methodItem.row[0],"up","")
                    }
                    Form.IconAction {
                        visible: methodItem.active; rotation: 90
                        enabled: methodItem.index+1<host.order.length && Boolean(host.settings["enable."+host.methods[host.order[methodItem.index+1]][0]])
                        text: host.ui("下移"); glyph: "arrow"
                        onClicked: host.library.edit("move",methodItem.row[0],"down","")
                    }
                    Form.Toggle {
                        visible: methodItem.installed || methodItem.active
                        text: host.ui("启用")+methodItem.row[1]; option: "enable."+methodItem.row[0]
                    }
                }
            }
        }
    }
    Form.Note { topPadding: 15; leftPadding: 6; text: host.ui("停用后保留该语言的词库和选词记录。停用默认输入法时，会自动选择列表中的第一项。") }
}
