import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    id: page
    required property var host
    width: parent.width
    // Presets follow the built-in looks and own their colors.
    readonly property var presetGroups: appModel.presetGroups
    readonly property bool preset: host.settings.style >= presetGroups[0].first
    readonly property int activeStyle: host.settings.style
    property int presetGroup: 0
    function revealActiveStyle() {
        const group = presetGroups.findIndex(g => activeStyle >= g.first && activeStyle < g.first + g.count)
        if (group >= 0) presetGroup = group
    }
    Component.onCompleted: revealActiveStyle()
    onActiveStyleChanged: revealActiveStyle()
    // A tile shows the candidate bar in the style's own colours, taken
    // from the catalogue the candidate window paints with.
    component StyleButton: AbstractButton {
        id: styleButton
        required property int look
        objectName: "style"+look
        width: Math.floor((parent.width+parent.spacing)/parent.columns)-parent.spacing
        height: 76
        readonly property bool active: host.settings.style === look
        readonly property var swatch: {
            const depends = [host.settings.accent, host.settings.style, host.settings.rememberAccent]
            return appModel.swatch(look, SettingsStyle.dark)
        }
        hoverEnabled: true
        text: host.ui(appModel.styles[look])
        Accessible.role: Accessible.RadioButton
        Accessible.checked: active
        onClicked: appModel.setOption("style",look)
        background: Rectangle {
            radius: SettingsStyle.radiusCard - 2
            color: styleButton.active ? SettingsStyle.tint : styleButton.hovered ? SettingsStyle.control : SettingsStyle.surface
            border.width: styleButton.active || styleButton.visualFocus ? 2 : 1
            border.color: styleButton.active || styleButton.visualFocus ? SettingsStyle.accent : SettingsStyle.outline
            Behavior on color { ColorAnimation { duration: 100 } }
        }
        contentItem: Item {
            Rectangle {
                id: sample
                x: 8; y: 8; width: parent.width - 16; height: 32
                radius: Math.min(styleButton.swatch.radius, 12) * .7
                color: styleButton.swatch.base
                border.width: 1; border.color: styleButton.swatch.edge
                clip: true
                Rectangle {
                    id: chosen
                    x: 4; y: 4; height: parent.height - 8
                    width: chosenText.implicitWidth + 14
                    radius: Math.min(styleButton.swatch.focus, 11) * .7
                    color: styleButton.swatch.accent
                    Text {
                        id: chosenText
                        anchors.centerIn: parent
                        text: "1  " + "晚霞"; font.family: SettingsStyle.font.family; font.pixelSize: SettingsStyle.textCaption
                        color: styleButton.swatch.onAccent
                    }
                }
                Text {
                    x: chosen.x + chosen.width + 7; anchors.verticalCenter: parent.verticalCenter
                    width: parent.width - x - 4; elide: Text.ElideRight
                    text: "2  " + "晚夏"; font.family: SettingsStyle.font.family; font.pixelSize: SettingsStyle.textCaption
                    color: styleButton.swatch.ink
                }
            }
            Form.Copy {
                x: 6; y: sample.y + sample.height + 4; width: parent.width - 12; height: parent.height - y - 4
                text: styleButton.text
                objectName: "styleName" + styleButton.look
                fontSizeMode: Text.HorizontalFit
                minimumPixelSize: 11
                color: styleButton.active ? SettingsStyle.accentInk : SettingsStyle.ink
                font.pixelSize: SettingsStyle.textNote; font.weight: styleButton.active ? Font.Medium : Font.Normal
                horizontalAlignment: Text.AlignHCenter
            }
        }
    }
    Form.Title { text: host.ui("界面") }
    Form.Group {
        Form.Setting {
            glyph: "palette"; title: host.ui("明暗模式")
            Form.Segments { option: "theme"; items: [host.ui("跟随系统"), host.ui("浅色"), host.ui("深色")]; buttonWidth: 76 }
        }
        Form.Divider {}
        StyleExtensions { id: extensions; host: page.host }
    }
    Item { width: 1; height: 10; visible: !extensions.custom }
    Form.Group {
        visible: !extensions.custom
        Column {
            x: 18; width: parent.width-36; topPadding: 16; bottomPadding: 15; spacing: 12
            Form.Copy { text: host.ui("外观样式"); font.weight: Font.Medium }
            Grid {
                id: looksGrid
                width: parent.width; spacing: 8
                // Keep room for both sample words and longer localized labels.
                columns: Math.min(6, Math.max(2, Math.floor((width + spacing) / (150 + spacing))))
                Repeater {
                    model: page.presetGroups[0].first
                    delegate: StyleButton { required property int index; look: index }
                }
            }
            Form.Copy { topPadding: 4; text: host.ui("风格预设"); font.weight: Font.Medium }
            Flow {
                width: parent.width; spacing: 6
                Repeater {
                    model: page.presetGroups
                    delegate: AbstractButton {
                        id: chip
                        required property int index
                        required property var modelData
                        objectName: "presetGroup"+index
                        readonly property bool chosen: page.presetGroup === index
                        text: host.ui(modelData.name)
                        hoverEnabled: true
                        leftPadding: 12; rightPadding: 12; height: 30
                        Accessible.role: Accessible.RadioButton
                        Accessible.checked: chosen
                        onClicked: page.presetGroup = index
                        background: Rectangle {
                            radius: height / 2
                            color: chip.chosen ? SettingsStyle.tint : chip.hovered ? SettingsStyle.control : "transparent"
                            border.width: chip.visualFocus ? 2 : 1
                            border.color: chip.chosen || chip.visualFocus ? SettingsStyle.accent : SettingsStyle.outline
                        }
                        contentItem: Form.Copy {
                            text: chip.text; font.pixelSize: SettingsStyle.textNote
                            color: chip.chosen ? SettingsStyle.accentInk : SettingsStyle.ink
                        }
                    }
                }
            }
            Grid {
                width: parent.width; columns: looksGrid.columns; spacing: 8
                Repeater {
                    model: page.presetGroups[page.presetGroup].count
                    delegate: StyleButton { required property int index; look: page.presetGroups[page.presetGroup].first + index }
                }
            }
        }
        Form.Divider { visible: !page.preset }
        Form.Setting {
            visible: !page.preset
            glyph: "tune"; title: host.ui("强调色")
            description: host.ui(SettingsStyle.accents[host.settings.accent].name)
            Grid {
                columns: 8; spacing: 4
                Repeater {
                    model: SettingsStyle.accents
                    delegate: AbstractButton {
                        id: swatch
                        required property int index
                        required property var modelData
                        text: host.ui(modelData.name)
                        objectName: "accent" + index
                        width: 34; height: 34
                        hoverEnabled: true
                        readonly property bool chosen: host.settings.accent === index
                        readonly property color tone: SettingsStyle.dark ? modelData.dark : modelData.light
                        Accessible.role: Accessible.RadioButton
                        Accessible.checked: chosen
                        ToolTip.text: text
                        ToolTip.visible: hovered
                        ToolTip.delay: 400
                        onClicked: appModel.setOption("accent", index)
                        background: Rectangle {
                            color: "transparent"; radius: 18
                            border.width: swatch.visualFocus ? 2 : swatch.chosen || swatch.hovered ? 1 : 0
                            border.color: swatch.visualFocus ? SettingsStyle.ink : swatch.tone
                            Rectangle {
                                anchors.centerIn: parent
                                width: swatch.down ? 22 : 26; height: width; radius: width / 2
                                color: swatch.tone
                                Glyph {
                                    anchors.centerIn: parent
                                    visible: swatch.chosen
                                    name: "ok"; width: 17; height: 17; ink: SettingsStyle.accentText
                                }
                            }
                        }
                    }
                }
            }
            Form.IconAction {
                text: host.ui("恢复推荐色 · ") + host.ui(SettingsStyle.accents[host.settings.suggested].name)
                glyph: "layout_undo"
                enabled: host.settings.suggested !== host.settings.accent
                onClicked: appModel.setOption("accent", host.settings.suggested)
            }
        }
        Form.Divider {}
        Form.Setting {
            glyph: "palette"; title: host.ui("按样式记住颜色")
            description: host.ui("首次换用的样式采用推荐色，之后恢复上次选择")
            Form.Toggle { text: host.ui("按样式记住颜色"); option: "rememberAccent" }
        }
        Form.Divider {}
        Form.Setting {
            glyph: "spark"; title: host.ui("简化装饰")
            description: host.settings.style<4 ? host.ui("适用于青花瓷等第二辑样式") : host.ui("隐藏角花、点阵和光带，保留选中提示")
            Form.Toggle { text: host.ui("简化装饰"); option: "quiet"; enabled: host.settings.style>=4 }
        }
    }
    Form.Title { text: host.ui("候选栏") }
    Form.Group {
        Form.Setting {
            glyph: "shield"; title: host.ui("减少透明度")
            description: extensions.custom || !host.settings.glass ? host.ui("当前样式使用实色") :
                host.settings.privateMode ? host.ui("隐私模式下使用实色") : host.ui("磨砂和玻璃样式改用实色背景")
            Form.Toggle { text: host.ui("减少透明度"); option: "reduceTransparency"; enabled: !extensions.custom && host.settings.glass }
        }
        Form.Divider {}
        Form.Setting {
            visible: host.status.standalone && !host.status.independent
            glyph: "spark"; title: host.ui("闻弦候选窗")
            description: host.ui("在 KWin 和配套的 Qt、GTK 输入模块中使用统一样式")
            Form.Toggle { text: host.ui("闻弦候选窗"); option: "nativePanel" }
        }
        Form.Divider { visible: host.status.standalone && !host.status.independent }
        Form.Setting {
            glyph: "text"; title: host.ui("文字大小")
            Form.IconAction {
                text: host.ui("减小字号"); glyph: "minus"
                enabled: host.settings.fontSize > 10
                onClicked: appModel.setOption("fontSize", host.settings.fontSize - 1)
            }
            Form.Copy {
                height: 36; width: 54; horizontalAlignment: Text.AlignHCenter
                text: host.settings.fontSize + " pt"; font.weight: Font.Medium
            }
            Form.IconAction {
                text: host.ui("增大字号"); glyph: "plus"
                enabled: host.settings.fontSize < 22
                onClicked: appModel.setOption("fontSize", host.settings.fontSize + 1)
            }
        }
        Form.Divider {}
        Form.Setting {
            glyph: "keyboard"; title: host.ui("排列方式")
            Form.Segments { option: "vertical"; items: [host.ui("横排"), host.ui("竖排")] }
        }
    }
    Form.Note {
        topPadding: 14; leftPadding: 6
        text: host.status.independent ? host.ui("切换提示和候选窗共用这里的样式。预览可点选和翻页。") :
            !host.status.standalone ? host.ui("预览可点选和翻页。主题用于设置和试打，输入时的候选窗由 Fcitx 5、IBus 或应用绘制。") :
            host.ui("预览可点选和翻页。KWin 原生候选窗支持模糊，配套的 Qt、GTK 输入模块使用实色。关闭闻弦候选窗后使用兼容样式。")
    }
}
