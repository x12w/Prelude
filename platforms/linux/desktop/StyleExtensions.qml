import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Dialogs
import Prelude 1.0

Form.Setting {
    id: control
    required property var host
    readonly property var shelf: {
        const revision = host.library.revision
        return host.library.styleCatalog()
    }
    readonly property var activeStyle: shelf.items[shelf.index] || null
    readonly property bool custom: activeStyle !== null
    glyph: "palette"
    title: host.ui("样式扩展")
    description: shelf.damaged ? host.ui("无法读取本地配置。请检查文件权限和格式。") :
                 custom ? "v" + activeStyle.version + "  ·  " + activeStyle.key : "PreludeStyle1  ·  TSV"
    function change(action, key) {
        host.library.edit("style." + action, key, "", "")
    }
    FileDialog {
        id: picker
        title: control.host.ui("导入样式")
        currentFolder: control.shelf.examples
        onAccepted: control.host.library.installStyle(selectedFile)
    }
    Form.CatalogPicker {
        objectName: "stylePicker"
        visible: control.shelf.items.length > 0
        width: Math.min(200, control.width * .34)
        enabled: !control.host.library.busy
        readonly property string builtIn: control.host.ui("内置样式")
        model: [builtIn].concat(control.shelf.items.map(item => item.title + " · v" + item.version + " · " + item.key))
        displayText: control.custom ? control.activeStyle.title : builtIn
        selectedIndex: control.shelf.index + 1
        onActivated: index => control.change(index ? "activate" : "pause", index ? control.shelf.items[index-1].key : "")
    }
    Form.IconAction {
        objectName: "removeStyle"
        visible: control.custom || control.shelf.damaged
        text: control.host.ui(control.shelf.damaged ? "清空" : "删除")
        glyph: "delete"
        enabled: !control.host.library.busy
        onClicked: {
            const key = control.custom ? control.activeStyle.key : ""
            const damaged = control.shelf.damaged
            control.host.confirm(control.host.ui(damaged ? "清空损坏的扩展库？" : "移除样式？"),
                                 control.host.ui("只删除应用内的副本。"),
                                 () => control.change(damaged ? "reset" : "remove", key))
        }
    }
    Form.NavAction {
        objectName: "importStyle"
        text: control.host.ui("导入")
        visible: !control.shelf.damaged
        enabled: !control.host.library.busy
        onClicked: picker.open()
    }
}
