import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtQuick.Dialogs
import Prelude 1.0

Column {
    required property var host
    signal showPack(string key, string title)
    signal scrollToTop()
    id: resource
    width: parent.width; spacing: 12
    readonly property bool languages: host.packView==="languages"
    readonly property bool models: host.packView==="models"
    readonly property var packs: {
        const revision=host.library.revision
        return visible && !models ? host.library.packCatalog(host.packView, host.ui("语言包")) : null
    }
    readonly property int packCount: packs ? packs.count : 0
    readonly property var english: {
        const revision=host.library.revision
        return visible && models ? host.library.english() : ({})
    }
    readonly property var categories: {
        const names = [host.ui("全部分类")]
        if (packs) for (const group of packs.groups) names.push(group)
        return names
    }
    readonly property var results: {
        if (!packCount) return []
        const language = languages ? 0 : Math.max(0, filterLanguage.currentIndex)
        const group = !languages && category.currentIndex > 0 ? category.currentText : ""
        return host.library.filterPacks(packs.snapshot, search.text, language, group, Math.max(0, scope.currentIndex))
    }
    function resetFilter() {
        search.text=host.packFilter
        scope.currentIndex=0
        filterLanguage.currentIndex=0
        category.currentIndex=0
        pager.page=0
    }
    onVisibleChanged: if (visible) resetFilter()
    FolderDialog {
        id: predictionFolder
        title: host.ui("中文预测资源")
        onAccepted: {
            const folder = selectedFolder
            host.confirm(host.ui("导入中文预测资源？"), host.ui("请只导入含 prediction.sha256 的可信文件夹。验证通过后会替换整包并重置所有单项选择，保留个人数据。"),
                        () => host.library.installPrediction(folder))
        }
    }
    Form.Tabs {
        objectName: "resourceTabs"
        items: [host.ui("语言包"), host.ui("兴趣词库"), host.ui("预测模型")]
        current: resource.models ? 2 : resource.languages ? 0 : 1
        locked: host.library.busy
        onPicked: index => {
            host.packView=["languages","interests","models"][index]
            host.packFilter=""
            resource.resetFilter()
            scrollToTop()
        }
    }
    Form.Note {
        visible: text!==""
        leftPadding: 6; color: SettingsStyle.accentInk
        text: host.ui(host.library.status)
    }
    Form.Group {
        visible: resource.models
        Form.Setting {
            glyph: "spark"; title: host.ui("中文预测资源")
            description: !components.catalog.readable ? host.ui("无法读取本地配置。请检查文件权限和格式。") :
                         components.bundled ? host.ui("随应用提供") : "SHA-256  " + components.selectionDigest.slice(0,12) + "…"
            Form.NavAction {
                objectName: "restorePrediction"; text: host.ui("恢复内置"); subtle: true
                visible: !components.bundled; enabled: !host.library.busy
                onClicked: host.confirm(host.ui("恢复内置中文资源？"),host.ui("将移除导入的中文资源包和所有单项替换，保留个人数据。"),
                                      () => host.library.restorePrediction())
            }
            Form.NavAction {
                objectName: "importPrediction"; text: host.ui("导入"); enabled: !host.library.busy
                onClicked: predictionFolder.open()
            }
        }
        Form.Divider {}
        PredictionComponents { id: components; host: resource.host }
    }
    Form.Note {
        visible: resource.models; leftPadding: 6
        text: host.ui("选择含 prediction.sha256 的文件夹。切换后，正在输入的内容仍使用原资源。")
    }
    Form.Group {
        Form.Setting {
            glyph: "device"; title: host.ui("资源频道")
            description: host.ui("中英文离线可用。其他语言选中后再下载。")
            Form.Segments { option: "beta"; items: [host.ui("稳定"), host.ui("测试")]; enabled: !host.library.busy }
        }
        Form.Divider {}
        Form.Setting {
            visible: !resource.models; title: resource.languages ? host.ui("语言包") : host.ui("兴趣词库")
            glyph: "book"
            Form.NavAction {
                text: host.library.busy ? host.ui("处理中…") : resource.packCount ? host.ui("检查更新") : host.ui("获取目录")
                glyph: "refresh"; enabled: !host.library.busy
                onClicked: host.library.update(host.packView,"",false)
            }
        }
        Form.Setting {
            visible: resource.models; glyph: "text"; title: host.ui("英文模型与词库")
            description: host.ui("当前 v")+(resource.english.current||"1") + (resource.english.downloaded ? host.ui(" · 已更新") : host.ui(" · 随应用提供")) + (resource.english.damaged ? host.ui(" · 更新损坏，已回退") : "")
            Form.NavAction { text: host.ui("恢复内置"); visible: Boolean(resource.english.downloaded || resource.english.damaged); subtle: true; enabled: !host.library.busy
                onClicked: host.confirm(host.ui("恢复内置英文资源？"),host.ui("将删除已下载的英文更新。仍可再次下载安装。"),()=>host.library.edit("english.restore","","","")) }
            Form.NavAction { text: host.ui("检查"); enabled: !host.library.busy; onClicked: host.library.update("english","",false) }
            Form.NavAction { text: host.ui("更新"); enabled: !host.library.busy; onClicked: host.library.update("english","",true) }
        }
    }
    RowLayout {
        width: parent.width
        visible: !resource.models
        Form.Field {
            id: search; objectName: "packSearch"; Layout.fillWidth: true; maximumLength: 60
            placeholderText: resource.languages ? host.ui("查找语言") : host.ui("搜索主题、词库或示例词")
            onTextChanged: pager.page=0
        }
        Form.Picker {
            id: scope; objectName: "packScope"; Layout.preferredWidth: 130; model: [host.ui("全部资源"),host.ui("已下载"),host.ui("可更新")]
            onActivated: pager.page=0
        }
    }
    RowLayout {
        visible: !resource.languages && resource.packCount>0
        width: parent.width
        Form.Picker { id: filterLanguage; model: [host.ui("全部语言"),host.ui("中文"),host.ui("英语"),host.ui("日语"),host.ui("韩语"),host.ui("西班牙语"),host.ui("法语"),host.ui("德语"),host.ui("葡萄牙语"),host.ui("俄语")]; Layout.preferredWidth: 145; onActivated: pager.page=0 }
        Form.Picker { id: category; model: resource.categories; Layout.fillWidth: true; onActivated: pager.page=0 }
    }
    RowLayout {
        visible: resource.packCount>0
        width: parent.width
        Form.Copy { Layout.fillWidth: true; text: host.ui("共 ")+resource.results.length+host.ui(" 项"); color: SettingsStyle.muted; font.pixelSize: 14; leftPadding: 6 }
        Form.Pager { id: pager; length: 6; total: resource.results.length }
    }
    Form.Note {
        leftPadding: 6; visible: !resource.models && !resource.results.length
        text: resource.packs && !resource.packs.readable ? host.ui("无法读取目录，请重新检查更新。") :
            resource.packCount ? host.ui("没有匹配结果，请调整搜索词或筛选条件。") : host.library.busy ? host.ui("正在连接资源服务…") :
            host.ui("点「获取目录」查看本频道提供的资源。只有选中的项目才会下载，下载后可随时停用或移除。")
    }
    Form.Group {
        visible: resource.results.length>0
        Repeater {
            model: resource.results.slice(pager.start, pager.start+pager.length)
            delegate: Column {
                id: pack
                required property var modelData
                required property int index
                objectName: "resourcePack-" + key
                readonly property string key: modelData.key
                readonly property bool installed: modelData.version > 0
                width: parent.width
                Form.Divider { visible: pack.index>0 }
                RowLayout {
                    anchors.horizontalCenter: parent.horizontalCenter; width: parent.width-36
                    height: Math.max(70, packCaption.height+20)
                    Column {
                        id: packCaption; Layout.fillWidth: true; spacing: 3
                        Form.Copy { text: pack.modelData.title; font.weight: Font.Medium; width: parent.width }
                        Form.Note {
                            text: (resource.languages ? pack.modelData.description : pack.modelData.locale+" · "+pack.modelData.group+" · "+pack.modelData.count+host.ui(" 词"))+
                                "   "+(pack.installed ? "v"+pack.modelData.version : pack.modelData.kib+" KB")+
                                (pack.installed && pack.modelData.newer ? " → v"+pack.modelData.remote : "")
                        }
                    }
                    Form.NavAction {
                        text: host.ui("词条")
                        visible: !resource.languages && pack.installed
                        onClicked: showPack(pack.key,pack.modelData.title)
                    }
                    Form.NavAction {
                        text: !pack.installed ? host.ui("下载") : pack.modelData.newer ? host.ui("更新") : host.ui("重装")
                        visible: !pack.installed || pack.modelData.newer
                        enabled: pack.modelData.available && !host.library.busy
                        onClicked: host.library.update(host.packView,pack.key,true)
                    }
                    Form.Toggle {
                        visible: resource.languages && pack.installed
                        text: host.ui("启用")+pack.modelData.title; option: "enable."+pack.key
                        enabled: !host.library.busy
                    }
                    Form.NavAction {
                        visible: !resource.languages && pack.installed; text: pack.modelData.enabled ? host.ui("停用") : host.ui("启用")
                        enabled: !host.library.busy
                        onClicked: host.library.edit(pack.modelData.enabled?"packs.disable":"packs.enable",host.packView,pack.key,"")
                    }
                    Form.IconAction {
                        visible: pack.installed; text: host.ui("删除"); glyph: "delete"
                        enabled: !host.library.busy
                        onClicked: {
                            const key=pack.key, kind=host.packView
                            host.confirm(host.ui("删除下载的资源？"),host.ui("将从本机移除「")+pack.modelData.title+host.ui("」，个人短语和记录会保留。"),()=>host.library.edit("packs.delete",kind,key,""))
                        }
                    }
                }
                Form.Note { visible: !resource.languages; x: 18; width: parent.width-36; bottomPadding: 14; text: pack.modelData.description; maximumLineCount: 3; elide: Text.ElideRight }
            }
        }
    }
}
