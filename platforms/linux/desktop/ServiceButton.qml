import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Form.NavAction {
    required property var host
    filled: host.status.independent ? !host.status.enabled : !host.status.active
    enabled: !host.status.pending && (host.status.independent ? !host.status.managed : host.status.kwin ?
        (!host.status.selected || host.status.restorable) :
        !host.status.wayland && !host.status.other)
    text: host.status.pending ? host.ui("切换中…") :
        host.status.independent ? (host.status.enabled ? host.ui("停用") :
            host.status.active ? host.ui("登录时启动") : host.ui("启用")) :
        host.status.kwin ? (host.status.selected ? host.ui("恢复原输入法") : host.ui("启用兼容版")) :
        (host.status.active ? host.ui("停止服务") : host.ui("启动服务"))
    onClicked: appModel.system.switchService()
}
