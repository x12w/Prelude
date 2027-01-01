import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtQuick.Dialogs
import Prelude 1.0

Column {
    required property var host
    signal showPack(string key, string title)
    id: personal
    width: parent.width; spacing: 12
    property int tab: SettingsPages.Phrases
    readonly property bool history: tab === SettingsPages.History
    readonly property bool vocabulary: tab === SettingsPages.Vocabulary
    // Changing the display order must not retarget an unfinished phrase.
    property int phraseMode: -1
    Component.onCompleted: phraseMode = host.order[0]
    readonly property string table: vocabulary?"words":history?"history":"phrases"
    // A commit in an editor replaces the history on disk without touching
    // this process's library. Refresh only this view, keeping filters and page.
    property int historyRevision: 0
    Connections {
        target: personal.host
        enabled: personal.visible && personal.history
        function onActiveChanged() {
            if (personal.host.active) ++personal.historyRevision
        }
    }
    readonly property var catalog: {
        const rev = host.library.revision
        const external = historyRevision
        return visible ? host.library.entryCatalog(table, "") : {count:0, approved:0, readable:true}
    }
    readonly property bool loaded: vocabulary && catalog.version > 0
    readonly property bool learning: Boolean(host.settings.learn) && !host.settings.privateMode
    readonly property string historySummary: !history || !visible ? "" : catalog.readable ?
        host.ui("选词记录")+"  "+catalog.count+"    ·    "+
        host.ui("待训练")+"  "+(catalog.approved-catalog.trained)+"    ·    "+
        host.ui("已训练")+"  "+catalog.trained+(catalog.trainedAt ?
            "    ·    "+host.ui("上次训练")+"  "+Qt.formatDateTime(new Date(Number(catalog.trainedAt)*1000),"yyyy-MM-dd HH:mm") : "") :
        host.ui("请检查选词记录、学习开关和文件权限。")
    readonly property var matches: {
        if (!visible || vocabulary) return []
        const mode = pick.currentIndex > 0 ? host.methods[host.order[pick.currentIndex - 1]][0] : ""
        return host.library.filterEntries(catalog.snapshot, filter.text, mode, 0)
    }
    function chooseFile(writing) {
        files.exporting=writing
        files.open()
    }
    function add() {
        const method = host.methods[phraseMode][0]
        if (host.library.edit("phrases.save", method, code.text, word.text.trim())) {
            host.flash(host.ui("已保存个人短语"))
            code.clear(); word.clear(); code.forceActiveFocus()
        }
    }
    function change(next) {
        tab=next
        filter.text=""
        pick.currentIndex=0
        pages.page=0
        host.library.reload()
    }
    FileDialog {
        id: files
        property bool exporting: false
        title: (exporting?host.ui("导出"):host.ui("导入"))+(personal.vocabulary?host.ui("个人词库"):personal.history?host.ui("选词记录"):host.ui("个人短语"))
        fileMode: exporting ? FileDialog.SaveFile : FileDialog.OpenFile
        defaultSuffix: "tsv"
        nameFilters: [host.ui("UTF-8 表格 (*.tsv *.txt)"), host.ui("所有文件 (*)")]
        onAccepted: {
            if (personal.vocabulary && !exporting) personal.confirmVocabulary(selectedFile)
            else host.library.transfer(personal.table, exporting, selectedFile, "")
        }
    }
    function confirmVocabulary(path: url) {
        const preview=host.library.previewWords(path)
        if (!preview.approval) return
        host.confirm(host.ui("导入个人词库 v")+preview.version+"？",
                preview.count+host.ui(" 个词条，例如 ")+preview.sample+host.ui("。\n\n此操作会替换已导入的个人词库，保留内置词库和选词记录。请只导入可信文件。校验值 ")+preview.digest.slice(0,12)+"…",
                ()=>host.library.transfer("words",false,path,preview.approval))
    }
    RowLayout {
        width: parent.width
        Form.Tabs {
            objectName: "personalTabs"
            items: [host.ui("个人短语"), host.ui("选词记录"), host.ui("个人词库")]
            current: personal.tab
            onPicked: index => personal.change(index)
        }
        Item { Layout.fillWidth: true }
        Form.NavAction { text: host.ui("导入"); onClicked: personal.chooseFile(false) }
        Form.NavAction { text: host.ui("导出"); enabled: personal.vocabulary ? personal.loaded : personal.catalog.count>0; onClicked: personal.chooseFile(true) }
    }
    Column {
        visible: personal.vocabulary
        width: parent.width; spacing: 12
        Form.Note { text: host.ui("可导入与 Android 通用的 PreludeWords1 文件。支持全拼和简拼。最多 5,000 词、512 KB。") }
        Form.Group {
            Form.Setting {
                glyph: "book"
                title: personal.loaded ? host.ui("个人词库 v")+personal.catalog.version+" · "+personal.catalog.count+host.ui(" 词") :
                    !personal.catalog.readable ? host.ui("词库文件损坏") : host.ui("还没有导入词库")
                description: personal.loaded ? personal.catalog.sample : !personal.catalog.readable ?
                    host.ui("请移除损坏的副本并重新导入。") : host.ui("点「导入」选择文件，确认后才会保存本机副本。")
                Form.NavAction { text: host.ui("词条"); visible: personal.loaded; onClicked: showPack("",host.ui("个人词库")) }
                Form.IconAction {
                    glyph: "delete"; text: host.ui("移除个人词库"); visible: personal.loaded || !personal.catalog.readable
                    onClicked: host.confirm(host.ui("移除个人词库？"),host.ui("原始文件、个人短语和记录会保留。"),
                        ()=>host.library.edit("words.clear","","",""))
                }
            }
            Form.Divider { visible: personal.loaded }
            Form.SwitchRow { visible: personal.loaded; title: host.ui("参与拼音预测"); name: "wordPack"; glyph: "keyboard"; available: personal.loaded && !host.settings.privateMode; description: host.ui("停用会保留已导入的词条，隐私模式下暂停使用。") }
        }
        Form.Note { visible: personal.loaded; text: host.ui("再次导入更高版本即可更新。导出会保留完整词条、读音和权重。") }
    }
    Column {
        visible: !personal.vocabulary
        width: parent.width; spacing: 12
        Form.Note {
            text: personal.history ? host.ui("只保存已确认的简码和选词，不保存整段对话。试打区不记录。导出的 TSV 是明文，请妥善保管。") :
                host.ui("按输入方式保存简码和短语。UTF-8 表格每行依次为输入方式、简码、短语，列间用制表符隔开。两列时按全键拼音导入。")
        }
        Form.Group {
            visible: personal.history
            Form.Setting {
                glyph: "history"; title: host.ui("用选词记录优化预测")
                description: host.historyNotice || host.ui("只在本机按输入方式调序，最多保留 2048 条")
                Form.NavAction { text: host.ui("预测引擎"); subtle: true; onClicked: host.navigate(SettingsPages.Prediction) }
                Form.Toggle { text: host.ui("用选词记录优化预测"); option: "learn"; enabled: !host.settings.privateMode }
            }
            Form.Divider { visible: Boolean(host.settings.learn) }
            Form.SwitchRow {
                objectName: "reviewOnly"
                visible: Boolean(host.settings.learn)
                name: "reviewOnly"; glyph: "shield"; title: host.ui("仅使用已训练的记录")
                description: host.ui("新选词仍会记录，加入训练并完成训练后才影响排序。")
                available: personal.learning
            }
            Form.Divider { visible: Boolean(host.settings.learn) }
            Form.Setting {
                visible: Boolean(host.settings.learn)
                glyph: "history"; title: host.ui("自动训练")
                description: host.ui("周期到期后，下次确认选词时更新。")
                Form.Picker {
                    objectName: "trainDays"
                    width: 130; enabled: personal.learning
                    model: [host.ui("仅手动"), host.ui("1 天"), host.ui("7 天"), host.ui("30 天")]
                    currentIndex: [0,1,7,30].indexOf(host.settings.trainDays)
                    onActivated: i=>appModel.setOption("trainDays",[0,1,7,30][i])
                }
            }
        }
        Form.Group {
            visible: personal.history && (Boolean(host.settings.learn) || personal.catalog.approved>0 || !personal.catalog.readable)
            Form.Setting {
                glyph: "spark"; title: host.ui("个人预测模型")
                description: personal.historySummary
                Form.NavAction {
                    objectName: "resetTraining"
                    text: host.ui("重置训练"); subtle: true
                    visible: personal.catalog.approved>0 || !personal.catalog.readable
                    onClicked: host.confirm(host.ui("重置训练"),host.ui("清除训练授权和权重，保留选词记录？"),()=>host.library.edit("history.reset","","",""))
                }
                Form.NavAction {
                    objectName: "trainNow"
                    text: host.ui("立即训练"); filled: true
                    enabled: personal.learning && personal.catalog.approved>0
                    onClicked: { if (host.library.edit("history.train","","","")) host.flash(host.ui("已更新个人预测模型")) }
                }
            }
        }
        Form.Note {
            visible: personal.history && Boolean(host.settings.learn)
            text: host.ui("只在本机训练已勾选的记录。移出训练后，相关权重立即失效。")
        }
        Rectangle {
            visible: !personal.history
            width: parent.width; radius: SettingsStyle.radiusCard; color: SettingsStyle.surface; height: form.height+32
            border.width: 1; border.color: SettingsStyle.outline
            Column {
                id: form; x: 16; y: 16; width: parent.width-32; spacing: 10
                RowLayout {
                    width: parent.width
                    Form.Picker {
                        model: host.order.map(i=>host.methods[i][1])
                        currentIndex: host.order.indexOf(personal.phraseMode)
                        Layout.preferredWidth: 150
                        onActivated: index => {
                            personal.phraseMode = host.order[index]
                            code.clear()
                        }
                    }
                    Form.Field {
                        id: code; objectName: "phraseCode"
                        Layout.fillWidth: true; maximumLength: 64
                        placeholderText: host.ui("简码，如 ") + host.methodAt(personal.phraseMode)[2]
                        inputMethodHints: Qt.ImhLatinOnly|Qt.ImhNoPredictiveText
                        onAccepted: word.forceActiveFocus()
                    }
                }
                RowLayout {
                    width: parent.width
                    Form.Field {
                        id: word
                        objectName: "phraseDraft"
                        Layout.fillWidth: true
                        maximumLength: 128
                        placeholderText: host.ui("要上屏的短语")
                        onAccepted: personal.add()
                    }
                    Form.NavAction { text:host.ui("添加"); glyph:"plus"; enabled: code.text.trim().length && word.text.trim().length; filled:true; onClicked: personal.add() }
                }
            }
        }
        RowLayout {
            width: parent.width
            Form.Field { id: filter; objectName: "recordSearch"; Layout.fillWidth: true; placeholderText:host.ui("搜索简码和文字"); onTextChanged: pages.page=0 }
            Form.Picker { id: pick; model: [host.ui("全部输入方式")].concat(host.order.map(i=>host.methods[i][1])); Layout.preferredWidth: 158; onActivated: pages.page=0 }
            Form.IconAction {
                objectName: "refreshEntries"
                glyph: "refresh"; text: host.ui("刷新")
                onClicked: {
                    if (personal.history) {
                        ++personal.historyRevision
                        if (host.viewingHistory) appModel.system.checkHistoryEngine()
                    } else host.library.reload()
                }
            }
        }
        RowLayout {
            objectName: "entryCounts"
            width: parent.width
            visible: !personal.history || personal.catalog.readable
            Form.Copy { Layout.fillWidth:true; text: personal.matches.length+host.ui(" 条"); color: SettingsStyle.muted; leftPadding:6; font.pixelSize: 14 }
            Form.Pager { id:pages; total: personal.matches.length }
            Form.NavAction {
                text:host.ui("清空记录"); subtle:true; visible: personal.history && personal.catalog.count>0
                onClicked: host.confirm(host.ui("清空所有输入方式的记录？"),host.ui("会永久删除本机的选词次数和时间，个人短语保持不变。"),()=>host.library.edit("history.clear","","",""))
            }
        }
        Form.Note {
            objectName: "emptyEntries"
            visible: personal.matches.length === 0 && (!personal.history || personal.catalog.readable)
            topPadding: 10
            text: personal.catalog.count ? host.ui("没有找到符合条件的条目。") :
                personal.history ? host.ui("暂无记录。开启学习后，在应用中选择候选词并上屏，记录将显示在这里。") :
                host.ui("还没有个人短语。可以试试输入 wx，添加「闻弦输入法」。")
        }
        Form.Group {
            Repeater {
                model: personal.matches.slice(pages.start, pages.start+pages.length)
                delegate: Column {
                    id: entry; required property int index; required property var modelData
                    readonly property var row: host.library.entry(modelData)
                    width: parent.width
                    Form.Divider { visible: entry.index>0 }
                    Form.Setting {
                        title: entry.row.text; glyph:personal.history?"history":"text"
                        description: host.methodName(entry.row.mode)+"   ·   "+entry.row.code+(personal.history ?
                            "   ·   "+entry.row.count+host.ui(" 次   ·   ")+Qt.formatDateTime(new Date(Number(entry.row.last)*1000),"yyyy-MM-dd HH:mm")+
                            (entry.row.label ? "   ·   "+host.ui(entry.row.label) : "") : "")
                        Form.NavAction {
                            objectName: "reviewEntry"+entry.index
                            readonly property bool approved: entry.row.approved
                            visible: personal.history && (Boolean(host.settings.learn) || approved)
                            enabled: approved || (personal.learning && !host.settings["skip."+entry.row.mode+".learn"])
                            text: approved ? "✓  "+host.ui("移出训练") : host.ui("加入训练")
                            Accessible.role: Accessible.CheckBox
                            Accessible.checked: approved
                            onClicked: {
                                const r=entry.row
                                host.library.edit(approved ? "history.revoke" : "history.approve",r.mode,r.code,r.text)
                            }
                        }
                        Form.IconAction {
                            glyph: "delete"; text: host.ui("删除这条记录")
                            onClicked: {
                                const r=entry.row, op=personal.table+".remove"
                                host.confirm(host.ui("删除这一项？"),host.methodName(r.mode)+" · "+r.code+" → "+r.text,()=>host.library.edit(op,r.mode,r.code,r.text))
                            }
                        }
                    }
                }
            }
        }
        Form.Title { visible: !personal.history && appModel.shortcuts.length>0; text: host.ui("旧版全键拼音简码") }
        Loader {
            width: parent.width
            active: appModel.shortcuts.length > 0
            visible: active && !personal.history
            sourceComponent: PhrasesPage { host: personal.host }
        }
    }
}
