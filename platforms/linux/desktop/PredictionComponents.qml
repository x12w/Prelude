import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Dialogs
import Prelude 1.0

Form.Setting {
    id: control
    required property var host
    objectName: "predictionComponents"
    property string selectedKey: ""
    readonly property var catalog: {
        const revision = host.library.revision
        return visible ? host.library.componentCatalog(selectedKey)
                       : {parts: [], index: -1, readable: false, selectionDigest: ""}
    }
    readonly property string selectionDigest: catalog.selectionDigest
    readonly property bool bundled: catalog.readable && !selectionDigest
    readonly property var parts: catalog.parts
    readonly property int index: catalog.index
    readonly property var part: parts[index] || {key: "", title: "", format: "", digest: "", active: false}
    readonly property bool active: part.active
    glyph: "tune"
    title: host.ui("单项替换")
    description: part.format + (active ? "  ·  " + part.digest.slice(0, 12) + "…" : "")
    enabled: parts.length > 0 && !host.library.busy
    FileDialog {
        id: picker
        title: control.host.ui(control.part.title) + "  ·  " + control.part.format
        onAccepted: {
            const key = control.part.key, url = selectedFile
            control.host.confirm(control.host.ui(control.part.title) + "  ·  " + control.part.format,
                control.host.ui("仅保存所选文件的本机副本。请只使用可信来源的文件。"),
                () => control.host.library.installComponent(key, url))
        }
    }
    Form.CatalogPicker {
        objectName: "componentPicker"
        width: Math.min(215, control.width * .36)
        model: control.parts.map(p => (p.active ? "✓  " : "") + control.host.ui(p.title))
        selectedIndex: control.index
        onActivated: index => control.selectedKey = control.parts[index].key
    }
    Form.IconAction {
        objectName: "revertComponent"
        visible: control.active
        text: control.host.ui("恢复此项")
        glyph: "layout_undo"
        onClicked: {
            const key = control.part.key
            control.host.confirm(control.host.ui("恢复此项？"),
                control.host.ui("使用当前资源包中的版本，保留其他单项设置。"),
                () => control.host.library.revertComponent(key))
        }
    }
    Form.NavAction {
        objectName: "importComponent"
        text: control.host.ui("导入")
        onClicked: picker.open()
    }
}
