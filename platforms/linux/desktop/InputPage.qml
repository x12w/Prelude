import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    id: inputPage
    required property var host
    required property real viewportHeight
    width: parent.width
    function focusInput() { trialPanel.focusInput() }
    TrialPanel {
        id: trialPanel
        host: inputPage.host
        viewportHeight: inputPage.viewportHeight
    }
    Item {
        id: news
        width: parent.width; height: updatePanel.height+14; visible:false
        Component.onCompleted: Qt.callLater(function(){
            if (host.section===SettingsPages.Input && host.settings.announce && host.settings.seen<2 && host.settings.valid) {
                news.visible=true
                appModel.setOption("seen",2)
            }
        })
        Form.Group {
            id: updatePanel; y:14
            Form.Setting {
                title:host.ui("闻弦桌面版更新"); glyph:"spark"
                description:host.ui("输入时显示候选，选完自动收起")
                Form.NavAction { text:host.ui("看看怎么用"); onClicked:{ news.visible=false; host.navigate(SettingsPages.Guide) } }
                Form.IconAction { glyph:"close"; text:host.ui("收起更新提示"); onClicked:news.visible=false }
            }
        }
    }
    RowLayout {
        width: parent.width
        Form.Title { text: host.ui("智能输入"); Layout.fillWidth: true }
        Form.NavAction {
            objectName: "predictionShortcut"
            text: host.ui("预测引擎"); subtle: true; Layout.topMargin: 12
            onClicked: host.navigate(SettingsPages.Prediction)
        }
        Form.NavAction {
            objectName: "wordsShortcut"
            text: host.ui("个人词库"); subtle: true; Layout.topMargin: 12
            onClicked: host.navigate(SettingsPages.Personal, SettingsPages.Vocabulary)
        }
    }
    Form.Group {
        Form.Setting {
            glyph: "shield"; title: host.ui("隐私模式")
            description: host.ui("不读取光标前的文字，不使用个人短语")
            Form.Toggle { text: host.ui("隐私模式"); option: "privateMode" }
        }
    }
    Form.Title { text: host.ui("未完成的输入") }
    Form.Group {
        Form.Setting {
            glyph: "keyboard"; title: host.ui("仅在候选栏显示原始输入")
            description: host.ui("拼音、五笔、日语和韩语输入时，回车输入原文，空格选词")
            Form.Toggle { text: host.ui("仅在候选栏显示原始输入"); option: "panelPreedit" }
        }
        Form.Divider {}
        Form.Setting {
            glyph: "backspace"; title: host.ui("退格撤销选词")
            description: host.ui("分段选词时，先还原上一次选择的拼音")
            Form.Toggle { text: host.ui("退格撤销选词"); option: "undoPick" }
        }
        Form.Divider {}
        Form.Setting {
            glyph: "switch_ime"; title: host.ui("切换输入模式时")
            Form.Segments { option: "onSwitch"; items: [host.ui("选首项"), host.ui("留原文"), host.ui("舍弃")] }
        }
        Form.Divider {}
        Form.Setting {
            glyph: "keyboard"; title: host.ui("关闭输入法时")
            Form.Segments { option: "onClose"; items: [host.ui("选首项"), host.ui("留原文"), host.ui("舍弃")] }
        }
    }
}
