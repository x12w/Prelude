import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Rectangle {
    required property var host
    required property real viewportHeight
    component KeyboardArt: Item {
        width: 160; height: 94
        readonly property color keyCap: SettingsStyle.accentText
        Glyph { x: 2; y: 4; width: 23; height: 23; name: "spark"; ink: SettingsStyle.accent; opacity: .7 }
        Glyph { x: 138; y: 58; width: 17; height: 17; name: "spark"; ink: SettingsStyle.accent; opacity: .7 }
        Rectangle { x: 147; y: 20; width: 5; height: 5; radius: 3; color: SettingsStyle.accent; opacity: .55 }
        Rectangle { x: 10; y: 51; width: 5; height: 5; radius: 3; color: SettingsStyle.accent; opacity: .55 }
        Item {
            x: 26; y: 11; width: 110; height: 66; rotation: -11
            Rectangle { x: 0; y: 6; width: parent.width; height: parent.height; radius: 13; color: SettingsStyle.accent; opacity: .24 }
            Rectangle {
                anchors.fill: parent; radius: 13; color: SettingsStyle.accent
                Column {
                    anchors.centerIn: parent; spacing: 3
                    Repeater {
                        model: 3
                        Row {
                            spacing: 3
                            Repeater {
                                model: 8
                                Rectangle { width: 9; height: 10; radius: 2.5; color: keyCap }
                            }
                        }
                    }
                    Row {
                        spacing: 3
                        Repeater {
                            model: [18,51,18]
                            Rectangle {
                                required property int index
                                required property int modelData
                                width: modelData; height: 10; radius: 3
                                color: keyCap; opacity: index === 1 ? 1 : .55
                            }
                        }
                    }
                }
            }
        }
    }

    id: preview
    function focusInput() { input.forceActiveFocus() }
    width: parent.width
    implicitHeight: hasChoices ? trialViewport.y + trialViewport.height + 16 : 172
    color: SettingsStyle.surface; radius: SettingsStyle.radiusCard
    border.width: 1; border.color: SettingsStyle.outline
    readonly property bool hasChoices: host.trial.ready && (host.trial.words.length > 0 || host.trial.panelOnly)
    readonly property bool empty: !host.trial.text && !host.trial.composing

    KeyboardArt { anchors.right: parent.right; anchors.rightMargin: 23; y: 2 }
    Row {
        x: 24; y: 14; spacing: 8
        Form.Copy {
            text: host.methodAt(host.trial.mode)[1]
            font.pixelSize: 22
            font.weight: Font.DemiBold
            color: SettingsStyle.ink
        }
        Form.IconAction {
            glyph: "switch_ime"
            glyphColor: SettingsStyle.muted
            text: host.ui("试打下一种输入方式")
            onClicked: { appModel.trial.mode(-1); input.forceActiveFocus() }
        }
    }
    Row {
        x: 25; y: 57; spacing: 6
        Glyph {
            name: host.settings.privateMode ? "shield" : "active"
            ink: SettingsStyle.muted; width: 16; height: 16; anchors.verticalCenter: parent.verticalCenter
        }
        Form.Copy {
            color: SettingsStyle.muted; font.pixelSize: 13
            text: !host.trial.ready ? host.ui("无法加载本地模型") :
                  host.settings.privateMode ? host.ui("隐私模式已开启") :
                  host.trial.methods ? host.ui("方向键移动，空格切换输入法，Esc 返回") :
                  host.trial.mode === 1 ? host.ui("单按 Shift 返回原输入法") :
                  host.trial.mode === 4 ? host.ui("按 Tab 接受英文补全") :
                  host.trial.panelOnly ? host.ui("空格选词 · 回车输入原文 · Esc 取消") :
                  host.trial.composing ? host.ui("空格确认首选，数字键选词") :
                  host.ui("试试 ") + host.methodAt(host.trial.mode)[2] + host.ui("，按空格确认 · 试打不记录")
        }
    }
    Rectangle {
        id: trialBox
        x: 16; y: 96; width: parent.width - 32; height: 56
        color: SettingsStyle.paper; radius: 12
        border.width: input.activeFocus ? 2 : 1; border.color: input.activeFocus ? SettingsStyle.accent : SettingsStyle.outline
        Glyph { x: 18; anchors.verticalCenter: parent.verticalCenter; name: "edit"; ink: SettingsStyle.muted }
        Item {
            id: input
            objectName: "trialInput"
            x: 53; width: parent.width - 104; height: parent.height
            clip: true
            activeFocusOnTab: true
            Accessible.role: Accessible.EditableText
            Accessible.name: host.ui("试打")
            Accessible.description: host.trial.text || ""
            Keys.onPressed: event => {
                event.accepted = appModel.trial.key(event.key, event.text, event.modifiers, false, event.isAutoRepeat)
            }
            Keys.onReleased: event => {
                event.accepted = appModel.trial.key(event.key, event.text, event.modifiers, true, event.isAutoRepeat)
            }
            Form.Copy {
                anchors.verticalCenter: parent.verticalCenter
                x: 2; color: SettingsStyle.muted; font.pixelSize: 16; text: host.ui("点此试打")
                visible: preview.empty
            }
            Row {
                id: typed
                anchors.verticalCenter: parent.verticalCenter
                x: Math.min(0, parent.width - cursor.x - 6)
                Form.Copy { text: host.trial.text || ""; font.pixelSize: 19 }
                Form.Copy { text: host.trial.left || ""; font.pixelSize: 19; color: SettingsStyle.accentInk; font.underline: true }
                Rectangle {
                    id: cursor
                    anchors.verticalCenter: parent.verticalCenter
                    color: SettingsStyle.accent; width: 2; height: 23; opacity: input.activeFocus ? 1 : 0
                }
                Form.Copy { text: host.trial.right || ""; font.pixelSize: 19; color: SettingsStyle.accentInk; font.underline: true }
            }
        }
        MouseArea {
            anchors.fill: parent
            cursorShape: Qt.IBeamCursor
            onPressed: input.forceActiveFocus()
        }
        Form.IconAction {
            anchors.right: parent.right; anchors.rightMargin: 10; anchors.verticalCenter: parent.verticalCenter
            glyph: "close"; text: host.ui("清空试打")
            visible: !preview.empty || preview.hasChoices
            onClicked: { appModel.trial.clear(); input.forceActiveFocus() }
        }
    }
    Flickable {
        id: trialViewport
        visible: preview.hasChoices
        x: 16; y: 166
        width: Math.min(preview.width - 32, trialRibbon.implicitWidth + 14)
        height: Math.min(trialRibbon.height, Math.max(144, preview.viewportHeight - y - 20))
        contentWidth: width
        contentHeight: trialRibbon.height
        interactive: contentHeight > height
        clip: interactive
        boundsBehavior: Flickable.StopAtBounds
        flickableDirection: Flickable.VerticalFlick
        ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

        function revealSelection() {
            const target = trialRibbon.targets[host.trial.selected]
            if (!interactive || !target || target.index <= 0) {
                contentY = 0
            } else if (target.y < contentY) {
                contentY = Math.max(0, target.y - 8)
            } else if (target.y + target.h > contentY + height) {
                contentY = Math.min(contentHeight - height, target.y + target.h + 8 - height)
            }
        }
        onHeightChanged: Qt.callLater(revealSelection)
        CandidatePanel {
            id: trialRibbon
            width: preview.width - 32
            view: host.trial
            onSceneChanged: Qt.callLater(trialViewport.revealSelection)
            onActivate: (index, revision) => {
                if (revision !== host.trial.revision) return
                if (index < 0) appModel.trial.page(index === RibbonView.Next)
                else appModel.trial.choose(revision, index)
                input.forceActiveFocus()
            }
        }
    }
}
