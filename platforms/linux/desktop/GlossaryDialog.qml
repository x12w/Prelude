import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Dialog {
    required property var host
    objectName: "glossaryDialog"
    parent: host.contentItem
    id: glossary
    header: null
    property var catalog: null
    readonly property int total: catalog ? catalog.count : 0
    property string copied: ""
    function showPack(key, name, snapshot) {
        title = name
        catalog = snapshot || host.library.entryCatalog(key ? "interests" : "words", key)
        termSearch.text = ""
        termKind.currentIndex = 0
        copied = ""
        open()
    }
    anchors.centerIn: parent
    width: Math.min(host.width-80,650)
    height: Math.min(host.height-64,610)
    modal: true
    padding: 24
    onOpened: termSearch.forceActiveFocus()
    onClosed: catalog = null
    background: Rectangle { radius: SettingsStyle.radiusDialog; color: SettingsStyle.surface; border.width: 1; border.color: SettingsStyle.outline }
    contentItem: ColumnLayout {
        spacing: 12
        RowLayout {
            Layout.fillWidth: true
            Form.Copy { text: glossary.title; Layout.fillWidth: true; font.pixelSize: 20; font.bold: true }
            Form.NavAction { text: host.ui("关闭"); onClicked: glossary.close() }
        }
        RowLayout {
            Layout.fillWidth: true
            Form.Field {
                id: termSearch; objectName: "glossarySearch"; Layout.fillWidth: true; maximumLength: 80
                placeholderText: host.ui("搜索词条、读音或释义")
            }
            Form.Picker { id: termKind; objectName: "glossaryKind"; Layout.preferredWidth: 130; model: [host.ui("全部类型"),host.ui("词语"),host.ui("短语"),host.ui("特殊写法")] }
        }
        ListView {
            id: termList
            Layout.fillWidth: true; Layout.fillHeight: true
            clip: true; spacing: 4
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {}
            objectName: "glossaryResults"
            model: glossary.catalog ? host.library.filterEntries(glossary.catalog.snapshot, termSearch.text,
                                                                  "", termKind.currentIndex) : []
            delegate: Rectangle {
                id: term
                readonly property var item: host.library.entry(modelData)
                required property var modelData
                width: ListView.view.width-10; height: termRow.implicitHeight; radius: 12; color: SettingsStyle.paper
                RowLayout {
                    id: termRow
                    width: parent.width; spacing: 12
                    Column {
                        Layout.fillWidth: true; Layout.leftMargin: 16; topPadding: 14; bottomPadding: 14; spacing: 3
                        Form.Copy { text: term.item.text; width: parent.width; wrapMode: Text.Wrap; elide: Text.ElideNone; font.weight: Font.Medium }
                        Form.Note {
                            color: SettingsStyle.accentInk
                            text: [host.ui(term.item.label),
                                   term.item.code].filter(Boolean).join("   ")
                        }
                        Form.Note { text: term.item.note; visible: text.length>0 }
                    }
                    Form.NavAction {
                        Layout.rightMargin: 14; text: host.ui("复制")
                        onClicked: {
                            host.library.copy(term.item.text)
                            glossary.copied = host.ui("已复制「")+term.item.text+"」"
                            copiedTimer.restart()
                        }
                    }
                }
            }
            Form.Note {
                anchors.centerIn: parent; horizontalAlignment: Text.AlignHCenter; visible: !termList.count
                text: glossary.total ? host.ui("没有匹配的词条，请更换搜索词或类型。") : host.ui("暂时无法读取词库，请重新下载。")
            }
        }
        Form.Copy {
            Layout.fillWidth: true; color: SettingsStyle.muted; font.pixelSize: 13
            text: glossary.copied || host.ui("匹配 ")+termList.count+" / "+glossary.total+host.ui(" 条")
        }
        Timer { id: copiedTimer; interval: 2200; onTriggered: glossary.copied = "" }
    }
}
