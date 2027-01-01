import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    required property var host
    id: tools
    width: parent.width
    Form.Title { text: host.ui("随打随用") }
    Form.Group {
        Form.SwitchRow { name:"tools"; glyph: "spark"; title: host.ui("拼音扩展与表情面板"); description: host.ui("全键拼音下以 v 计算或查金额，以 u 拆字。按 Ctrl + Shift + ; 查看表情。") }
        Form.Divider {}
        Form.SwitchRow { name:"readings"; glyph: "text"; title: host.ui("生僻字读音"); description: host.ui("在手写、拆字和码位查询结果旁显示拼音") }
        Form.Divider {}
        Form.SwitchRow { name:"clock"; glyph:"history"; title:host.ui("本地日期与时间"); description: host.ui("输入 riqi、shijian 或 xingqi 查看候选") }
        Form.Divider {}
        Form.SwitchRow { name:"punctuation"; title:host.ui("默认使用中文标点"); description: host.ui("输入时可按 Ctrl + . 临时切换") }
    }
    Form.Title { text:host.ui("剪贴板") }
    Form.Group {
        Form.SwitchRow { name:"clipboard"; glyph: "shield"; title:host.ui("按需读取剪贴板"); description: host.ui("只在按 Ctrl + Shift + F11 时显示，按 Esc 取消。隐私和密码输入时不读取。"); available: !host.settings.privateMode }
        Form.Divider {}
        Form.SwitchRow { name:"otp"; glyph:"text"; title:host.ui("从已复制的消息中提取验证码"); description:host.ui("识别出唯一验证码时将它列为首选，同时保留完整原文"); available: host.settings.clipboard && !host.settings.privateMode }
    }
    Form.Title { text:host.ui("点选复制 · 表情和符号") }
    RowLayout {
        width: parent.width
        Form.Picker { id: category; Layout.preferredWidth:154; model:[host.ui("表情"),host.ui("人物"),host.ui("情感与爱心"),host.ui("动物与自然"),host.ui("食物与饮料"),host.ui("旅行与地点"),host.ui("活动"),host.ui("物品"),host.ui("符号"),host.ui("旗帜"),host.ui("颜文字"),host.ui("常用符号")]; onActivated: {query.clear();pager.page=0} }
        Form.Field { id:query; Layout.fillWidth:true; placeholderText:host.ui("搜索，例如 zhu、pig、开心"); onTextChanged: pager.page=0 }
    }
    readonly property var values: visible?appModel.trial.expressions(query.text|| (category.currentIndex===10?"ywz":category.currentIndex===11?"fh":"emoji"+(category.currentIndex+1))):[]
    Form.Pager { id:pager; total:tools.values.length; length:48; anchors.right:parent.right }
    Flow {
        width: parent.width; spacing: 5
        Repeater {
            model: tools.values.slice(pager.start,pager.start+pager.length)
            delegate: AbstractButton {
                id: literal; required property string modelData
                width: Math.max(48,label.implicitWidth+18); height: 45; hoverEnabled: true; text:modelData
                onClicked: host.library.copy(modelData)
                background: Rectangle { radius:10; color: literal.hovered||literal.visualFocus ? SettingsStyle.tint : SettingsStyle.surface; border.width: 1; border.color: SettingsStyle.outline }
                contentItem: Form.Copy { id:label; font.pixelSize: literal.modelData.length>6?15:22; text:literal.text; horizontalAlignment:Text.AlignHCenter }
            }
        }
    }
    Form.Note { text:host.ui("没有匹配的表情或符号"); visible:!tools.values.length; topPadding:12 }
}
