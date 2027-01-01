import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    required property var host
    id: phrasePage
    width: parent.width
    readonly property var entries: appModel.shortcuts
    readonly property bool editing: entries.some(item => item.key === code.text.toLowerCase().trim())
    property string pendingRemoval: ""
    function add() {
        if (!appModel.setShortcut(code.text, phrase.text)) return
        code.clear()
        phrase.clear()
        pendingRemoval = ""
        code.forceActiveFocus()
        host.flash(host.ui("已保存短语"))
    }
    Rectangle {
        width: parent.width; height: phraseEditor.height + 44; radius: SettingsStyle.radiusCard; color: SettingsStyle.surface
        border.width: 1; border.color: SettingsStyle.outline
        Column {
            id: phraseEditor
            width: parent.width - 44; x: 22; y: 20
            spacing: 10
            Form.Copy { text: host.ui("添加常用短语"); font.pixelSize: 18; font.weight: Font.DemiBold }
            Form.Note { text: host.ui("在全键拼音中输入简码，短语会排在第一位。") }
            RowLayout {
                width: parent.width; spacing: 10
                Form.Field {
                    id: code
                    Layout.preferredWidth: 126
                    maximumLength: 32
                    placeholderText: host.ui("简码，如 wx")
                    Accessible.name: host.ui("简码")
                    inputMethodHints: Qt.ImhLatinOnly | Qt.ImhNoPredictiveText | Qt.ImhPreferLowercase
                    validator: RegularExpressionValidator { regularExpression: /[a-zA-Z]{0,32}/ }
                    onAccepted: phrase.forceActiveFocus()
                }
                Form.Field {
                    id: phrase
                    Layout.fillWidth: true
                    placeholderText: host.ui("短语，如 闻弦输入法")
                    Accessible.name: host.ui("短语")
                    onAccepted: phrasePage.add()
                }
                Form.NavAction {
                    filled: true
                    text: phrasePage.editing ? host.ui("更新") : host.ui("添加")
                    glyph: phrasePage.editing ? "ok" : "plus"
                    enabled: code.text.length > 0 && phrase.text.trim().length > 0
                    onClicked: phrasePage.add()
                }
            }
        }
    }
    Form.Title { text: host.ui("我的短语  ·  ") + phrasePage.entries.length }
    Form.Group {
        visible: phrasePage.entries.length === 0
        Column {
            width: parent.width; topPadding: 32; bottomPadding: 32; spacing: 9
            Glyph { anchors.horizontalCenter: parent.horizontalCenter; name: "book"; width: 37; height: 37; ink: SettingsStyle.muted }
            Form.Copy { anchors.horizontalCenter: parent.horizontalCenter; text: host.ui("还没有保存短语"); font.pixelSize: 17; font.weight: Font.Medium }
            Form.Note { text: host.ui("这里只显示你主动添加的内容，保存在本机。"); horizontalAlignment: Text.AlignHCenter }
        }
    }
    // Only instantiate visible rows in a large dictionary.
    ListView {
        width: parent.width
        visible: count > 0
        height: Math.min(count * 62, Math.max(184, host.height - 355))
        clip: true
        model: phrasePage.entries
        boundsBehavior: Flickable.StopAtBounds
        ScrollBar.vertical: ScrollBar {}
        delegate: Rectangle {
            id: phraseLine
            required property var modelData
            width: ListView.view.width
            height: 56; radius: 12
            color: SettingsStyle.surface
            border.width: 1; border.color: SettingsStyle.outline
            RowLayout {
                anchors.fill: parent; anchors.leftMargin: 18; anchors.rightMargin: 16; spacing: 8
                Form.Copy { text: phraseLine.modelData.key; color: SettingsStyle.accentInk; font.weight: Font.Medium; Layout.preferredWidth: 100 }
                Form.Copy { text: phraseLine.modelData.word; Layout.fillWidth: true }
                Form.IconAction {
                    text: host.ui("编辑短语"); glyph: "edit"
                    onClicked: {
                        code.text = phraseLine.modelData.key
                        phrase.text = phraseLine.modelData.word
                        phrasePage.pendingRemoval = ""
                        phrase.forceActiveFocus()
                    }
                }
                Form.IconAction {
                    visible: phrasePage.pendingRemoval !== phraseLine.modelData.key
                    text: host.ui("删除短语"); glyph: "delete"
                    onClicked: phrasePage.pendingRemoval = phraseLine.modelData.key
                }
                Form.NavAction {
                    visible: phrasePage.pendingRemoval === phraseLine.modelData.key
                    text: host.ui("确认删除")
                    onClicked: {
                        const key = phraseLine.modelData.key
                        phrasePage.pendingRemoval = ""
                        appModel.removeShortcut(key)
                    }
                }
                Form.IconAction {
                    visible: phrasePage.pendingRemoval === phraseLine.modelData.key
                    text: host.ui("取消"); glyph: "close"
                    onClicked: phrasePage.pendingRemoval = ""
                }
            }
        }
    }
    Form.Note {
        topPadding: 14; leftPadding: 6
        text: host.settings.privateMode ? host.ui("已开启隐私模式，个人短语暂时不会出现在候选中。") :
              host.ui("简码由 1 至 32 个字母组成，每条短语最多 64 个字符。")
    }
}
