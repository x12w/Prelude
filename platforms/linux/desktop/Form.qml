import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

// Presentation primitives for the settings pages. No navigation or storage.
QtObject {
    component Copy: Text {
        font.family: SettingsStyle.font.family
        color: SettingsStyle.ink
        font.pixelSize: SettingsStyle.textBody
        textFormat: Text.PlainText
        verticalAlignment: Text.AlignVCenter
        elide: Text.ElideRight
    }

    component NavAction: AbstractButton {
        id: button
        property string glyph: ""
        property bool filled: false
        property bool reserveGlyph: false
        property bool subtle: false
        // Primary: filled blue. Secondary: outlined. Subtle: text only.
        readonly property color foreground: filled ? SettingsStyle.accentText : subtle ? SettingsStyle.accentInk : SettingsStyle.ink
        implicitHeight: SettingsStyle.controlHeight
        implicitWidth: buttonLabel.implicitWidth + (glyph || reserveGlyph ? 50 : 30)
        opacity: enabled ? 1 : 0.45
        hoverEnabled: true
        background: Rectangle {
            radius: SettingsStyle.radiusControl
            color: button.filled ? SettingsStyle.accent : button.subtle ? "transparent" : SettingsStyle.surface
            border.width: button.visualFocus ? 2 : button.filled || button.subtle ? 0 : 1
            border.color: button.visualFocus ? SettingsStyle.accentInk : SettingsStyle.outline
            Rectangle {
                anchors.fill: parent; radius: parent.radius
                color: button.filled ? "#000000" : SettingsStyle.ink
                opacity: button.down ? 0.12 : button.hovered ? 0.06 : 0
            }
        }
        contentItem: Item {
            Row {
                spacing: 7
                anchors.centerIn: parent
                Glyph {
                    name: button.glyph; ink: button.foreground; visible: !!button.glyph
                    width: 18; height: 18; anchors.verticalCenter: parent.verticalCenter
                }
                Copy {
                    id: buttonLabel
                    text: button.text; color: button.foreground
                    font.pixelSize: SettingsStyle.textLabel; font.weight: Font.Medium
                }
            }
        }
    }

    component IconAction: AbstractButton {
        id: iconAction
        property string glyph
        property color glyphColor: SettingsStyle.muted
        implicitWidth: SettingsStyle.controlHeight; implicitHeight: SettingsStyle.controlHeight
        hoverEnabled: true
        Accessible.name: text
        ToolTip.visible: hovered && text !== ""
        ToolTip.text: text
        ToolTip.delay: 600
        opacity: enabled ? 1 : 0.35
        background: Rectangle {
            radius: SettingsStyle.radiusControl
            color: iconAction.down ? SettingsStyle.tint : iconAction.hovered || iconAction.visualFocus ? SettingsStyle.control : "transparent"
            border.width: iconAction.visualFocus ? 1 : 0
            border.color: SettingsStyle.accentInk
        }
        contentItem: Item {
            Glyph { anchors.centerIn: parent; width: 19; height: 19; name: iconAction.glyph; ink: iconAction.glyphColor }
        }
    }

    component Title: Copy {
        width: parent.width
        leftPadding: 6
        bottomPadding: 9
        topPadding: 22
        color: SettingsStyle.muted
        font.pixelSize: SettingsStyle.textNote
        font.weight: Font.Medium
    }

    component Note: Copy {
        width: parent.width
        color: SettingsStyle.muted
        font.pixelSize: SettingsStyle.textNote
        wrapMode: Text.Wrap
        elide: Text.ElideNone
    }

    component Group: Rectangle {
        default property alias rows: groupContent.data
        width: parent.width
        implicitHeight: groupContent.height
        radius: SettingsStyle.radiusCard
        color: SettingsStyle.surface
        border.width: 1
        border.color: SettingsStyle.outline
        Column {
            id: groupContent
            width: parent.width
        }
    }

    component Divider: Rectangle {
        x: 56; width: parent.width - x - SettingsStyle.inset; height: 1; color: SettingsStyle.outline
    }

    component Setting: Item {
        id: setting
        property string title
        property string description: ""
        property string glyph
        default property alias controls: endContent.data
        width: parent.width
        implicitHeight: Math.max(SettingsStyle.rowHeight, captions.height + 22, endContent.height + 16)
        Glyph {
            x: SettingsStyle.inset; anchors.verticalCenter: parent.verticalCenter; name: setting.glyph; ink: SettingsStyle.muted
        }
        Column {
            id: captions
            x: 56; width: endContent.x - x - 12
            spacing: 2
            anchors.verticalCenter: parent.verticalCenter
            Copy { width: parent.width; text: setting.title; font.weight: Font.Medium; wrapMode: Text.Wrap; elide: Text.ElideNone }
            Note { text: setting.description; visible: text !== "" }
        }
        Row {
            id: endContent
            anchors.right: parent.right; anchors.rightMargin: SettingsStyle.inset
            anchors.verticalCenter: parent.verticalCenter
            spacing: 6
        }
    }

    component Toggle: AbstractButton {
        id: toggle
        required property string option
        objectName: "toggle." + option
        readonly property bool enabledValue: Boolean(SettingsStyle.settings[option])
        implicitHeight: 34; implicitWidth: 49
        Accessible.role: Accessible.CheckBox
        Accessible.checked: enabledValue
        Accessible.name: text
        hoverEnabled: true
        opacity: enabled ? 1 : 0.5
        onClicked: appModel.setOption(option, enabledValue ? 0 : 1)
        background: Rectangle {
            color: "transparent"; radius: 17
            border.width: toggle.visualFocus ? 2 : 0; border.color: SettingsStyle.accentInk
            Rectangle {
                anchors.centerIn: parent
                width: 44; height: 26; radius: height / 2
                color: toggle.enabledValue ? SettingsStyle.accent : SettingsStyle.track
                Behavior on color { ColorAnimation { duration: 120 } }
                Rectangle {
                    anchors.verticalCenter: parent.verticalCenter
                    x: toggle.enabledValue ? parent.width - width - 3 : 3
                    width: 20; height: 20; radius: 10
                    color: "#ffffff"
                    scale: toggle.down ? .9 : 1
                    Behavior on x { NumberAnimation { duration: 140; easing.type: Easing.OutCubic } }
                }
            }
        }
    }

    component Segments: Rectangle {
        id: segments
        required property var items
        required property string option
        property int buttonWidth: 68
        implicitWidth: choices.width + 6
        implicitHeight: SettingsStyle.controlHeight
        color: SettingsStyle.control
        radius: SettingsStyle.radiusControl
        Row {
            id: choices
            x: 3; y: 3; spacing: 2
            Repeater {
                model: segments.items
                delegate: AbstractButton {
                    id: choice
                    required property int index
                    required property string modelData
                    width: segments.buttonWidth; height: 30
                    text: modelData
                    hoverEnabled: true
                    readonly property bool selected: Number(SettingsStyle.settings[segments.option]) === index
                    Accessible.role: Accessible.RadioButton
                    Accessible.checked: selected
                    onClicked: appModel.setOption(segments.option, index)
                    background: Rectangle {
                        radius: SettingsStyle.radiusSmall
                        color: choice.selected ? SettingsStyle.raised : "transparent"
                        border.width: choice.visualFocus ? 2 : choice.selected && !SettingsStyle.dark ? 1 : 0
                        border.color: choice.visualFocus ? SettingsStyle.accentInk : SettingsStyle.outline
                    }
                    contentItem: Copy {
                        text: choice.text; font.pixelSize: SettingsStyle.textNote
                        font.weight: choice.selected ? Font.Medium : Font.Normal
                        horizontalAlignment: Text.AlignHCenter
                        color: choice.selected || choice.hovered ? SettingsStyle.ink : SettingsStyle.muted
                    }
                }
            }
        }
    }

    // Switches views within a page. Looks like the option segments, so a
    // view switch is never mistaken for an action button beside it.
    component Tabs: Rectangle {
        id: tabs
        required property var items
        property int current: 0
        property bool locked: false
        signal picked(int index)
        implicitWidth: tabRow.width + 6
        implicitHeight: 38
        color: SettingsStyle.control
        radius: SettingsStyle.radiusControl + 1
        Row {
            id: tabRow
            x: 3; y: 3; spacing: 2
            Repeater {
                model: tabs.items
                delegate: AbstractButton {
                    id: tab
                    required property int index
                    required property string modelData
                    readonly property bool selected: tabs.current === index
                    width: tabLabel.implicitWidth + 30; height: 32
                    text: modelData
                    hoverEnabled: true
                    enabled: !tabs.locked
                    Accessible.role: Accessible.PageTab
                    Accessible.selected: selected
                    onClicked: if (!selected) tabs.picked(index)
                    background: Rectangle {
                        radius: SettingsStyle.radiusSmall
                        color: tab.selected ? SettingsStyle.raised : "transparent"
                        border.width: tab.visualFocus ? 2 : tab.selected && !SettingsStyle.dark ? 1 : 0
                        border.color: tab.visualFocus ? SettingsStyle.accentInk : SettingsStyle.outline
                    }
                    contentItem: Copy {
                        id: tabLabel
                        text: tab.text; font.pixelSize: SettingsStyle.textLabel
                        font.weight: tab.selected ? Font.Medium : Font.Normal
                        horizontalAlignment: Text.AlignHCenter
                        color: tab.selected || tab.hovered ? SettingsStyle.ink : SettingsStyle.muted
                        opacity: tab.enabled ? 1 : .5
                    }
                }
            }
        }
    }

    component Field: TextField {
        id: field
        implicitHeight: SettingsStyle.fieldHeight
        leftPadding: 12; rightPadding: 12
        font: SettingsStyle.font
        color: SettingsStyle.ink
        placeholderTextColor: SettingsStyle.muted
        selectedTextColor: SettingsStyle.accentText
        selectionColor: SettingsStyle.accent
        background: Rectangle {
            color: SettingsStyle.surface; radius: SettingsStyle.radiusControl
            border.width: field.activeFocus ? 2 : 1
            border.color: field.activeFocus ? SettingsStyle.accent : SettingsStyle.outline
        }
    }

    component SwitchRow: Setting {
        id: switchRow
        required property string name
        property bool available: true
        glyph: "tune"
        Toggle { text: switchRow.title; option: switchRow.name; enabled: switchRow.available }
    }

    component Picker: ComboBox {
        id: pick
        implicitHeight: SettingsStyle.fieldHeight
        font: SettingsStyle.font
        opacity: enabled ? 1 : .55
        palette.window: SettingsStyle.surface
        palette.windowText: SettingsStyle.ink
        palette.text: SettingsStyle.ink
        palette.buttonText: SettingsStyle.ink
        palette.button: SettingsStyle.surface
        palette.base: SettingsStyle.surface
        palette.highlight: SettingsStyle.tint
        palette.highlightedText: SettingsStyle.accentInk
        // Basic's default arrow can keep the system palette when the app
        // switches independently to dark mode.
        indicator: Glyph {
            name: "next"
            width: 18; height: 18
            x: pick.mirrored ? 9 : pick.width - width - 9
            y: (pick.height - height) / 2
            rotation: pick.popup.visible ? -90 : 90
            ink: pick.visualFocus || pick.popup.visible ? SettingsStyle.accentInk : SettingsStyle.muted
        }
        background: Rectangle {
            radius: SettingsStyle.radiusControl; color: pick.hovered ? SettingsStyle.control : SettingsStyle.surface
            border.width: pick.visualFocus ? 2 : 1
            border.color: pick.visualFocus ? SettingsStyle.accentInk : SettingsStyle.outline
        }
    }

    // Replacing a ComboBox model resets its current index, including when
    // the selected ID is unchanged. Apply the resolved index after both
    // bindings have settled, before presenting the refreshed catalogue.
    component CatalogPicker: Picker {
        required property int selectedIndex
        function syncSelection() {
            currentIndex = selectedIndex >= 0 && selectedIndex < count ? selectedIndex : -1
        }
        onModelChanged: Qt.callLater(syncSelection)
        onSelectedIndexChanged: Qt.callLater(syncSelection)
    }

    component Pager: Row {
        id: pager
        property int page: 0
        required property int total
        property int length: 8
        readonly property int count: Math.max(1, Math.ceil(total/length))
        readonly property int start: page*length
        onTotalChanged: if (page>=count) page=0
        visible: total>length
        height: visible ? 40 : 0
        spacing: 6
        IconAction { glyph: "arrow"; text: SettingsStyle.ui("上一页"); rotation: 180; enabled: pager.page>0; onClicked: pager.page-- }
        Copy { text: (pager.page+1)+" / "+pager.count; height: 36; font.pixelSize: 14; color: SettingsStyle.muted }
        IconAction { glyph: "arrow"; text: SettingsStyle.ui("下一页"); enabled: pager.page+1<pager.count; onClicked: pager.page++ }
    }
}
