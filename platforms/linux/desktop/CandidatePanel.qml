import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

RibbonView {
    property bool plain: false
    id: panel
    required property var view
    property bool landscape: false
    signal activate(int index, double revision)
    sceneData: ({ options: SettingsStyle.settings, dark: SettingsStyle.dark, view: view, landscape: landscape, plain: landscape && panel.plain })
    Repeater {
        model: panel.targets
        delegate: AbstractButton {
            required property var modelData
            readonly property int target: modelData.index
            property double revision
            x: modelData.x; y: modelData.y
            width: modelData.w; height: modelData.h
            text: modelData.name
            objectName: (panel.landscape ? "sample" : "trial") + target
            Accessible.name: (panel.view.numbered && target >= 0 ? (target + 1) + " " : "") + text
            Accessible.selected: panel.view.selected === target
            hoverEnabled: true
            focusPolicy: panel.landscape ? Qt.TabFocus : Qt.NoFocus
            background: Rectangle {
                radius: 6; color: "transparent"
                border.width: parent.visualFocus ? 2 : 0
                border.color: SettingsStyle.ink
            }
            onHoveredChanged: panel.feedback(target, hovered, down)
            onDownChanged: panel.feedback(target, hovered, down)
            onPressed: revision = panel.view.revision || 0
            onClicked: panel.activate(target, revision)
        }
    }
}
