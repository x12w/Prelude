import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    required property var host
    width: parent.width
    Form.Tabs {
        objectName: "predictionTabs"
        items: [host.ui("通用设置"), host.ui("个性化"), host.ui("按输入方式")]
        current: host.predictionMode >= 0 ? 2 : host.personalPrediction ? 1 : 0
        onPicked: index => {
            host.restrictMode(index === 2 ? (host.settings.default || 0) : -1)
            host.personalPrediction = index === 1
        }
    }
    Column {
        width: parent.width
        visible: host.predictionMode >= 0
        readonly property string code: host.methodAt(host.predictionMode)[0]
        readonly property string prefix: "skip."+code+"."
        id: restrictions
        Form.Title { text: host.ui("选择输入方式") }
        Row {
            spacing: 12
            Form.Picker {
                width: 190; model: host.order.map(i=>host.methods[i][1])
                currentIndex: host.order.indexOf(host.predictionMode)
                onActivated: i=>host.predictionMode=host.order[i]
            }
            Form.NavAction {
                text: host.ui("恢复通用设置"); subtle: true
                onClicked: host.confirm(host.ui("恢复")+host.methodName(restrictions.code)+host.ui("的预测设置？"),
                    host.ui("只清除此输入方式的限制，已保存的短语和选词记录不会删除。"),
                    ()=>appModel.setOption("inherit."+restrictions.code,1))
            }
        }
        Form.Note {
            topPadding: 13; leftPadding: 6
            text: host.ui("默认沿用通用设置。打开下方开关可单独停用功能，不影响其他输入方式。")
        }
        Form.Title { text: host.ui("在「")+host.methodName(restrictions.code)+host.ui("」中停用") }
        Form.Group {
            Repeater {
                model: restrictions.visible ? appModel.methodLimits(host.predictionMode,host.displayLanguage) : []
                delegate: Column {
                    required property var modelData
                    required property int index
                    width: parent.width
                    Form.Divider { visible: index>0 }
                    Form.SwitchRow {
                        name: restrictions.prefix+modelData[0]
                        glyph: modelData[0]==="context" ? "text" : modelData[0]==="learn" ? "history" : ""
                        title: modelData[1]
                    }
                }
            }
        }
    }
    Column {
        width: parent.width
        visible: host.personalPrediction
        RowLayout {
            width: parent.width
            Form.Title { text: host.ui("个性化预测"); Layout.fillWidth: true }
            Form.NavAction {
                objectName: "historyShortcut"
                text: host.ui("选词记录与训练"); subtle: true; Layout.topMargin: 12
                onClicked: host.navigate(SettingsPages.Personal, SettingsPages.History)
            }
        }
        Form.Group {
            Form.SwitchRow {
                name: "learn"; glyph: "history"; title: host.ui("用选词记录优化预测")
                description: (host.historyNotice ? host.historyNotice + "\n" : "") +
                    host.ui("启用后仅在本机保存输入方式、编码、选词、改选标记、次数和时间。关闭后停止记录和使用，可在「短语与记录」删除已有数据。")
                available: !host.settings.privateMode
            }
            Form.Divider { visible: Boolean(host.settings.learn) }
            Form.SwitchRow {
                objectName: "historyVariants"
                name: "adaptive"; glyph: "spark"; title: host.ui("跨拼法与前缀匹配")
                description: host.ui("用 jiagou 选过「加购」后，输入 jg 或 jiag 也能找到。关闭后只匹配相同输入码。")
                visible: Boolean(host.settings.learn); available: !host.settings.privateMode
            }
            Form.Divider { visible: Boolean(host.settings.learn) }
            Form.Setting {
                visible: Boolean(host.settings.learn)
                glyph: "history"; title: host.ui("近期选择优先")
                description: host.ui("时间范围以外的选词按使用次数和时间衰减")
                Form.Picker {
                    width: 130; enabled: !host.settings.privateMode
                    model: [host.ui("仅频率"), host.ui("1 小时"), host.ui("6 小时"), host.ui("24 小时"), host.ui("7 天")]
                    currentIndex: [0,1,6,24,168].indexOf(host.settings.suggestHours)
                    onActivated: i=>appModel.setOption("suggestHours",[0,1,6,24,168][i])
                }
            }
        }
        RowLayout {
            width: parent.width
            Form.Title { text: host.ui("短语与记录"); Layout.fillWidth: true }
            Form.NavAction {
                objectName: "interestsShortcut"
                text: host.ui("兴趣词库"); subtle: true; Layout.topMargin: 12
                onClicked: host.openPacks("interests","")
            }
            Form.NavAction {
                objectName: "phrasesShortcut"
                text: host.ui("个人短语"); subtle: true; Layout.topMargin: 12
                onClicked: host.navigate(SettingsPages.Personal, SettingsPages.Phrases)
            }
        }
        Form.Group {
            Form.SwitchRow { name: "interests"; glyph: "book"; title: host.ui("启用兴趣词库"); description: host.ui("可在资源页分别启停词库"); available: !host.settings.privateMode }
            Form.Divider {}
            Form.SwitchRow { name: "phrases"; glyph: "edit"; title: host.ui("使用个人短语"); available: !host.settings.privateMode }
        }
    }
    Column {
        width: parent.width
        visible: host.predictionMode < 0 && !host.personalPrediction
        RowLayout {
            width: parent.width
            Form.Title { text: host.ui("候选与上下文"); Layout.fillWidth: true }
            Form.NavAction {
                objectName: "modelShortcut"
                text: host.ui("中文预测资源"); subtle: true; Layout.topMargin: 12
                onClicked: host.openPacks("models","")
            }
        }
        Form.Group {
            Form.SwitchRow { glyph: "text"; name: "context"; title: host.ui("使用光标前的文字"); available: !host.settings.privateMode; description: host.ui("仅在本机使用当前编辑框的上文") }
            Form.Divider {}
            Form.SwitchRow { name: "chat"; title: host.ui("中文对话预测"); description: host.ui("用本地模型补全口语、简拼和接续短句") }
            Form.Divider {}
            Form.SwitchRow { name: "english"; title: host.ui("中文输入时推荐英语"); description: host.ui("全键拼音下显示匹配的英文词") }
            Form.Divider {}
            Form.SwitchRow { glyph: "spark"; name: "emoji"; title: host.ui("表情候选"); description: host.ui("输入 zhu 或 pig 时穿插少量相关表情") }
            Form.Divider {}
            Form.SwitchRow { name: "symbols"; title: host.ui("符号候选"); description: host.ui("输入 jia、dengyu 等读音，直接选择 +、= 等符号") }
            Form.Divider {}
            Form.Setting {
                glyph: "keyboard"; title: host.ui("每页候选数")
                Form.IconAction { text: host.ui("减少"); glyph: "minus"; enabled: host.settings.pageSize>3; onClicked: appModel.setOption("pageSize",host.settings.pageSize-1) }
                Form.Copy { text: host.settings.pageSize + host.ui(" 个"); height: 36; width: 48; horizontalAlignment: Text.AlignHCenter }
                Form.IconAction { text: host.ui("增加"); glyph: "plus"; enabled: host.settings.pageSize<9; onClicked: appModel.setOption("pageSize",host.settings.pageSize+1) }
            }
        }
    }
}
