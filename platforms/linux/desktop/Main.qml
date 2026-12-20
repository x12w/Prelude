import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

ApplicationWindow {
    id: win
    width: 960
    height: 720
    minimumWidth: 760
    minimumHeight: 580
    title: "闻弦输入法"
    visible: true
    readonly property var settings: appModel.options
    readonly property var status: appModel.system.status
    readonly property var trial: appModel.trial.view
    readonly property bool dark: settings.theme === 2 || (settings.theme === 0 && Qt.styleHints.colorScheme === Qt.Dark)
    readonly property color paper: dark ? "#12161d" : "#f7f9fd"
    readonly property color surface: dark ? "#202731" : "#ffffff"
    readonly property color rail: dark ? "#171d27" : "#edf2f9"
    readonly property color rowFill: dark ? "#222b37" : "#ebf0f7"
    readonly property color ink: dark ? "#e4ecfa" : "#182539"
    readonly property color muted: dark ? "#a3b4ca" : "#52647a"
    readonly property var accents: appModel.accents
    readonly property color accent: dark ? accents[settings.accent].dark : accents[settings.accent].light
    readonly property color accentText: dark ? "#101a27" : "#ffffff"
    readonly property color tint: Qt.tint(surface, Qt.rgba(accent.r, accent.g, accent.b, dark ? .22 : .15))
    readonly property color accentInk: Qt.tint(accent, Qt.rgba(ink.r, ink.g, ink.b, .32))
    readonly property color outline: dark ? "#354355" : "#d7e1ee"
    property int section: 0
    color: paper
    font.family: "Noto Sans CJK SC"
    font.pixelSize: 15
    onClosing: close => { if (status.pending) close.accepted = false }

    readonly property var pages: ["输入设置", "快速输入", "外观", "系统与快捷键"]
    readonly property var icons: ["tune", "book", "palette", "device"]
    readonly property string serviceTitle: status.pending ? "正在切换…" : status.active ? "独立版已启用"
        : status.other ? "Fcitx 5 运行中" : "独立版未启用"

    function flash(message) {
        noticeText.text = message
        noticeTimer.restart()
    }
    function navigate(index) {
        if ((section === 0 || section === 2) && index !== 0 && index !== 2) appModel.trial.cancel()
        section = index
        scroll.contentY = 0
        body.forceActiveFocus()
        if (index === 3) appModel.system.refresh()
    }
    Connections {
        target: appModel
        function onNotice(message) { win.flash(message) }
    }

    component Copy: Text {
        font.family: win.font.family
        color: win.ink
        font.pixelSize: 15
        textFormat: Text.PlainText
        verticalAlignment: Text.AlignVCenter
        elide: Text.ElideRight
    }
    component NavAction: AbstractButton {
        id: button
        property string glyph: ""
        property bool filled: false
        property bool subtle: false
        readonly property color foreground: filled ? win.accentText : win.accent
        implicitHeight: 38
        implicitWidth: buttonLabel.implicitWidth + (glyph ? 56 : 34)
        opacity: enabled ? 1 : 0.55
        hoverEnabled: true
        background: Rectangle {
            radius: height / 2
            color: button.filled ? win.accent : button.subtle ? "transparent" : win.tint
            border.width: button.visualFocus ? 2 : 0
            border.color: win.accentInk
            Rectangle {
                anchors.fill: parent; radius: parent.radius
                color: button.foreground
                opacity: button.down ? 0.17 : button.hovered ? 0.09 : 0
            }
        }
        contentItem: Item {
            Row {
                spacing: 7
                anchors.centerIn: parent
                Glyph {
                    name: button.glyph; ink: button.foreground; visible: !!button.glyph
                    width: 18; height: 18; anchors.verticalCenter: parent.verticalCenter
                }
                Copy {
                    id: buttonLabel
                    text: button.text; color: button.foreground
                    font.pixelSize: 14; font.weight: Font.Medium
                }
            }
        }
    }
    component IconAction: AbstractButton {
        id: iconAction
        property string glyph
        property color glyphColor: win.muted
        implicitWidth: 36; implicitHeight: 36
        hoverEnabled: true
        Accessible.name: text
        ToolTip.visible: hovered && text !== ""
        ToolTip.text: text
        ToolTip.delay: 600
        opacity: enabled ? 1 : 0.35
        background: Rectangle {
            radius: 20
            color: iconAction.down ? win.tint : iconAction.hovered || iconAction.visualFocus ? win.rail : "transparent"
            border.width: iconAction.visualFocus ? 1 : 0
            border.color: win.accent
        }
        contentItem: Item {
            Glyph { anchors.centerIn: parent; width: 19; height: 19; name: iconAction.glyph; ink: iconAction.glyphColor }
        }
    }
    component Title: Copy {
        width: parent.width
        leftPadding: 6
        bottomPadding: 9
        topPadding: 21
        color: win.accent
        font.pixelSize: 14
        font.weight: Font.Medium
    }
    component Note: Copy {
        width: parent.width
        color: win.muted
        font.pixelSize: 13
        wrapMode: Text.Wrap
        elide: Text.ElideNone
    }
    component Group: Rectangle {
        default property alias rows: groupContent.data
        width: parent.width
        implicitHeight: groupContent.height
        radius: 19
        color: win.rowFill
        Column {
            id: groupContent
            width: parent.width
        }
    }
    component Divider: Rectangle {
        x: 57; width: parent.width - x - 20; height: 1; color: win.outline
    }
    component Setting: Item {
        id: setting
        property string title
        property string description: ""
        property string glyph
        default property alias controls: endContent.data
        width: parent.width
        implicitHeight: Math.max(68, captions.height + 20, endContent.height + 16)
        Glyph {
            x: 18; anchors.verticalCenter: parent.verticalCenter; name: setting.glyph; ink: win.accent
        }
        Column {
            id: captions
            x: 56; width: endContent.x - x - 12
            spacing: 2
            anchors.verticalCenter: parent.verticalCenter
            Copy { width: parent.width; text: setting.title; font.weight: Font.Medium }
            Note { text: setting.description; visible: text !== "" }
        }
        Row {
            id: endContent
            anchors.right: parent.right; anchors.rightMargin: 18
            anchors.verticalCenter: parent.verticalCenter
            spacing: 6
        }
    }
    component Toggle: AbstractButton {
        id: toggle
        required property string option
        readonly property bool enabledValue: Boolean(win.settings[option])
        implicitHeight: 34; implicitWidth: 49
        Accessible.role: Accessible.CheckBox
        Accessible.checked: enabledValue
        Accessible.name: text
        hoverEnabled: true
        opacity: enabled ? 1 : 0.5
        onClicked: appModel.setOption(option, enabledValue ? 0 : 1)
        background: Rectangle {
            color: "transparent"; radius: 20
            border.width: toggle.visualFocus ? 1 : 0; border.color: win.accent
            Rectangle {
                anchors.centerIn: parent
                width: 47; height: 27; radius: height / 2
                color: toggle.enabledValue ? win.accent : win.rail
                border.color: toggle.enabledValue ? win.accent : win.muted
                border.width: 1.5
                Rectangle {
                    anchors.verticalCenter: parent.verticalCenter
                    x: (toggle.enabledValue ? 33 : 14) - width / 2
                    width: toggle.down ? 23 : toggle.enabledValue || toggle.hovered ? 20 : 15
                    height: width; radius: width / 2
                    color: toggle.enabledValue ? win.accentText : win.muted
                    Behavior on x { NumberAnimation { duration: 125; easing.type: Easing.OutCubic } }
                }
            }
        }
    }
    component Segments: Rectangle {
        id: segments
        required property var items
        required property string option
        property int buttonWidth: 68
        implicitWidth: choices.width + 6
        implicitHeight: 38
        color: win.surface
        radius: 13
        Row {
            id: choices
            x: 3; y: 3; spacing: 2
            Repeater {
                model: segments.items
                delegate: AbstractButton {
                    id: choice
                    required property int index
                    required property string modelData
                    width: segments.buttonWidth; height: 32
                    text: modelData
                    hoverEnabled: true
                    readonly property bool selected: Number(win.settings[segments.option]) === index
                    Accessible.role: Accessible.RadioButton
                    Accessible.checked: selected
                    onClicked: appModel.setOption(segments.option, index)
                    background: Rectangle {
                        radius: 10
                        color: choice.selected ? win.tint : choice.hovered ? win.rowFill : "transparent"
                        border.width: choice.visualFocus ? 1 : 0; border.color: win.accent
                    }
                    contentItem: Copy {
                        text: choice.text; font.pixelSize: 13
                        font.weight: choice.selected ? Font.Medium : Font.Normal
                        horizontalAlignment: Text.AlignHCenter
                        color: choice.selected ? win.accentInk : win.muted
                    }
                }
            }
        }
    }

    component KeyboardArt: Item {
        width: 160; height: 94
        readonly property color keyCap: win.accentText
        Glyph { x: 2; y: 4; width: 23; height: 23; name: "spark"; ink: win.accent; opacity: .7 }
        Glyph { x: 138; y: 58; width: 17; height: 17; name: "spark"; ink: win.accent; opacity: .7 }
        Rectangle { x: 147; y: 20; width: 5; height: 5; radius: 3; color: win.accent; opacity: .55 }
        Rectangle { x: 10; y: 51; width: 5; height: 5; radius: 3; color: win.accent; opacity: .55 }
        Item {
            x: 26; y: 11; width: 110; height: 66; rotation: -11
            Rectangle { x: 0; y: 6; width: parent.width; height: parent.height; radius: 13; color: win.accent; opacity: .24 }
            Rectangle {
                anchors.fill: parent; radius: 13; color: win.accent
                Column {
                    anchors.centerIn: parent; spacing: 3
                    Repeater {
                        model: 3
                        Row {
                            spacing: 3
                            Repeater {
                                model: 8
                                Rectangle { width: 9; height: 10; radius: 2.5; color: keyCap }
                            }
                        }
                    }
                    Row {
                        spacing: 3
                        Repeater {
                            model: [18,51,18]
                            Rectangle {
                                required property int index
                                required property int modelData
                                width: modelData; height: 10; radius: 3
                                color: keyCap; opacity: index === 1 ? 1 : .55
                            }
                        }
                    }
                }
            }
        }
    }
    component CandidatePanel: RibbonView {
        id: panel
        required property var view
        property bool landscape: false
        signal activate(int index, double revision)
        sceneData: ({ options: win.settings, dark: win.dark, view: view, landscape: landscape })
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
                    border.color: win.ink
                }
                onHoveredChanged: panel.feedback(target, hovered, down)
                onDownChanged: panel.feedback(target, hovered, down)
                onPressed: revision = panel.view.revision || 0
                onClicked: panel.activate(target, revision)
            }
        }
    }

    component TrialPanel: Rectangle {
        id: preview
        width: parent.width
        implicitHeight: hasChoices ? trialViewport.y + trialViewport.height + 16 : 172
        color: win.tint; radius: 24
        readonly property bool hasChoices: win.trial.ready && win.trial.words.length > 0
        readonly property bool empty: !win.trial.text && !win.trial.composing

        KeyboardArt { anchors.right: parent.right; anchors.rightMargin: 23; y: 2 }
        Row {
            x: 24; y: 14; spacing: 8
            Copy {
                text: win.trial.mode === 2 ? "五笔 86" : win.trial.mode === 1 ? "英文直通" :
                      win.trial.mode === 4 ? "英文预测" : "全键拼音"
                font.pixelSize: 23
                font.weight: Font.Medium
                color: win.accentInk
            }
            IconAction {
                glyph: "switch_ime"
                glyphColor: win.accentInk
                text: win.settings.wubi ? "默认使用全键拼音" : "默认使用五笔 86"
                onClicked: appModel.setOption("wubi", win.settings.wubi ? 0 : 1)
            }
        }
        Row {
            x: 25; y: 57; spacing: 6
            Glyph {
                name: win.settings.privateMode ? "shield" : "active"
                ink: win.accentInk; width: 16; height: 16; anchors.verticalCenter: parent.verticalCenter
            }
            Copy {
                color: win.accentInk; font.pixelSize: 13
                text: !win.trial.ready ? "无法加载本地模型" :
                      win.settings.privateMode ? "隐私模式已开启" :
                      win.trial.mode === 1 ? "单按 Shift 返回中文" :
                      win.trial.mode === 4 ? "按 Tab 接受英文补全" :
                      win.trial.passive ? "点击联想词，或按 Ctrl + ; 用数字选词" :
                      win.trial.composing ? "空格确认首选，数字键选词" :
                      win.trial.mode === 2 ? "试试 wqvb，按空格输入「你好」" : "试试 nihao，按空格输入「你好」"
            }
        }
        Rectangle {
            id: trialBox
            x: 16; y: 96; width: parent.width - 32; height: 60
            color: win.surface; radius: 16
            border.width: input.activeFocus ? 2 : 0; border.color: win.accent
            Glyph { x: 18; anchors.verticalCenter: parent.verticalCenter; name: "edit"; ink: win.accent }
            Item {
                id: input
                objectName: "trialInput"
                x: 53; width: parent.width - 104; height: parent.height
                clip: true
                activeFocusOnTab: true
                Accessible.role: Accessible.EditableText
                Accessible.name: "试打"
                Accessible.description: win.trial.text || ""
                Keys.onPressed: event => {
                    event.accepted = appModel.trial.key(event.key, event.text, event.modifiers, false, event.isAutoRepeat)
                }
                Keys.onReleased: event => {
                    event.accepted = appModel.trial.key(event.key, event.text, event.modifiers, true, event.isAutoRepeat)
                }
                Copy {
                    anchors.verticalCenter: parent.verticalCenter
                    x: 2; color: win.muted; font.pixelSize: 16; text: "点此试打"
                    visible: preview.empty
                }
                Row {
                    id: typed
                    anchors.verticalCenter: parent.verticalCenter
                    x: Math.min(0, parent.width - cursor.x - 6)
                    Copy { text: win.trial.text || ""; font.pixelSize: 19 }
                    Copy { text: win.trial.left || ""; font.pixelSize: 19; color: win.accent; font.underline: true }
                    Rectangle {
                        id: cursor
                        anchors.verticalCenter: parent.verticalCenter
                        color: win.accent; width: 2; height: 23; opacity: input.activeFocus ? 1 : 0
                    }
                    Copy { text: win.trial.right || ""; font.pixelSize: 19; color: win.accent; font.underline: true }
                }
            }
            MouseArea {
                anchors.fill: parent
                cursorShape: Qt.IBeamCursor
                onPressed: input.forceActiveFocus()
            }
            IconAction {
                anchors.right: parent.right; anchors.rightMargin: 10; anchors.verticalCenter: parent.verticalCenter
                glyph: "close"; text: "清空试打"
                visible: !preview.empty || preview.hasChoices
                onClicked: { appModel.trial.clear(); input.forceActiveFocus() }
            }
        }
        Flickable {
            id: trialViewport
            visible: preview.hasChoices
            x: 16; y: 166
            width: Math.min(preview.width - 32, trialRibbon.implicitWidth + 14)
            height: Math.min(trialRibbon.height, Math.max(144, scroll.height - y - 20))
            contentWidth: width
            contentHeight: trialRibbon.height
            interactive: contentHeight > height
            clip: interactive
            boundsBehavior: Flickable.StopAtBounds
            flickableDirection: Flickable.VerticalFlick
            ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

            function revealSelection() {
                const target = trialRibbon.targets[win.trial.selected]
                if (!interactive || !target || target.index <= 0) {
                    contentY = 0
                } else if (target.y < contentY) {
                    contentY = Math.max(0, target.y - 8)
                } else if (target.y + target.h > contentY + height) {
                    contentY = Math.min(contentHeight - height, target.y + target.h + 8 - height)
                }
            }
            onHeightChanged: Qt.callLater(revealSelection)
            CandidatePanel {
                id: trialRibbon
                width: preview.width - 32
                view: win.trial
                onSceneChanged: Qt.callLater(trialViewport.revealSelection)
                onActivate: (index, revision) => {
                    if (revision !== win.trial.revision) return
                    if (index < 0) appModel.trial.page(index === RibbonView.Next)
                    else appModel.trial.choose(revision, index)
                    input.forceActiveFocus()
                }
            }
        }
    }

    component InputPage: Column {
        width: parent.width
        TrialPanel {}
        Title { text: "智能输入" }
        Group {
            Setting {
                glyph: "spark"; title: "自动联想"
                description: win.settings.privateMode ? "隐私模式下暂停联想" : "中文上屏后，根据上文推荐下一个词"
                Toggle { text: "自动联想"; option: "autoNext"; enabled: !win.settings.privateMode }
            }
            Divider {}
            Setting {
                glyph: "shield"; title: "隐私模式"
                description: "不读取光标前的文字，不使用个人短语"
                Toggle { text: "隐私模式"; option: "privateMode" }
            }
        }
        Title { text: "未完成的输入" }
        Group {
            Setting {
                glyph: "backspace"; title: "退格撤销选词"
                description: "分段选词时，先还原上一次选择的拼音"
                Toggle { text: "退格撤销选词"; option: "undoPick" }
            }
            Divider {}
            Setting {
                glyph: "switch_ime"; title: "切换输入模式时"
                Segments { option: "onSwitch"; items: ["选首项", "留原文", "舍弃"] }
            }
            Divider {}
            Setting {
                glyph: "keyboard"; title: "关闭输入法时"
                Segments { option: "onClose"; items: ["选首项", "留原文", "舍弃"] }
            }
        }
    }
    component Field: TextField {
        id: field
        implicitHeight: 46
        leftPadding: 13; rightPadding: 13
        font: win.font
        color: win.ink
        placeholderTextColor: win.muted
        selectedTextColor: win.accentText
        selectionColor: win.accent
        background: Rectangle {
            color: win.surface; radius: 12
            border.width: field.activeFocus ? 2 : 1
            border.color: field.activeFocus ? win.accent : win.outline
        }
    }
    component PhrasesPage: Column {
        id: phrasePage
        width: parent.width
        readonly property var entries: appModel.shortcuts
        readonly property bool editing: entries.some(item => item.key === code.text.toLowerCase().trim())
        property string pendingRemoval: ""
        function add() {
            if (!appModel.setShortcut(code.text, phrase.text)) return
            code.clear()
            phrase.clear()
            pendingRemoval = ""
            code.forceActiveFocus()
            win.flash("已保存短语")
        }
        Rectangle {
            width: parent.width; height: phraseEditor.height + 44; radius: 22; color: win.tint
            Column {
                id: phraseEditor
                width: parent.width - 44; x: 22; y: 20
                spacing: 10
                Copy { text: "添加常用短语"; color: win.accentInk; font.pixelSize: 19; font.weight: Font.Medium }
                Note { text: "在全键拼音中输入简码，短语会排在第一位。"; color: win.accentInk }
                RowLayout {
                    width: parent.width; spacing: 10
                    Field {
                        id: code
                        Layout.preferredWidth: 126
                        maximumLength: 32
                        placeholderText: "简码，如 wx"
                        Accessible.name: "简码"
                        inputMethodHints: Qt.ImhLatinOnly | Qt.ImhNoPredictiveText | Qt.ImhPreferLowercase
                        validator: RegularExpressionValidator { regularExpression: /[a-zA-Z]{0,32}/ }
                        onAccepted: phrase.forceActiveFocus()
                    }
                    Field {
                        id: phrase
                        Layout.fillWidth: true
                        placeholderText: "短语，如 闻弦输入法"
                        Accessible.name: "短语"
                        onAccepted: phrasePage.add()
                    }
                    NavAction {
                        filled: true
                        text: phrasePage.editing ? "更新" : "添加"
                        glyph: phrasePage.editing ? "ok" : "plus"
                        enabled: code.text.length > 0 && phrase.text.trim().length > 0
                        onClicked: phrasePage.add()
                    }
                }
            }
        }
        Title { text: "我的短语  ·  " + phrasePage.entries.length }
        Group {
            visible: phrasePage.entries.length === 0
            Column {
                width: parent.width; topPadding: 32; bottomPadding: 32; spacing: 9
                Glyph { anchors.horizontalCenter: parent.horizontalCenter; name: "book"; width: 37; height: 37; ink: win.accent }
                Copy { anchors.horizontalCenter: parent.horizontalCenter; text: "还没有保存短语"; font.pixelSize: 17; font.weight: Font.Medium }
                Note { text: "这里只显示你主动添加的内容，保存在本机。"; horizontalAlignment: Text.AlignHCenter }
            }
        }
        // Only instantiate visible rows in a large dictionary.
        ListView {
            width: parent.width
            visible: count > 0
            height: Math.min(count * 62, Math.max(184, win.height - 355))
            clip: true
            model: phrasePage.entries
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {}
            delegate: Rectangle {
                id: phraseLine
                required property var modelData
                width: ListView.view.width
                height: 60; radius: 14
                color: win.rowFill
                RowLayout {
                    anchors.fill: parent; anchors.leftMargin: 18; anchors.rightMargin: 16; spacing: 8
                    Copy { text: phraseLine.modelData.key; color: win.accent; font.weight: Font.Medium; Layout.preferredWidth: 100 }
                    Copy { text: phraseLine.modelData.word; Layout.fillWidth: true }
                    IconAction {
                        text: "编辑短语"; glyph: "edit"
                        onClicked: {
                            code.text = phraseLine.modelData.key
                            phrase.text = phraseLine.modelData.word
                            phrasePage.pendingRemoval = ""
                            phrase.forceActiveFocus()
                        }
                    }
                    IconAction {
                        visible: phrasePage.pendingRemoval !== phraseLine.modelData.key
                        text: "删除短语"; glyph: "delete"
                        onClicked: phrasePage.pendingRemoval = phraseLine.modelData.key
                    }
                    NavAction {
                        visible: phrasePage.pendingRemoval === phraseLine.modelData.key
                        text: "确认删除"
                        onClicked: {
                            const key = phraseLine.modelData.key
                            phrasePage.pendingRemoval = ""
                            appModel.removeShortcut(key)
                        }
                    }
                    IconAction {
                        visible: phrasePage.pendingRemoval === phraseLine.modelData.key
                        text: "取消"; glyph: "close"
                        onClicked: phrasePage.pendingRemoval = ""
                    }
                }
            }
        }
        Note {
            topPadding: 14; leftPadding: 6
            text: win.settings.privateMode ? "已开启隐私模式，个人短语暂时不会出现在候选中。" :
                  "简码由 1 至 32 个字母组成，每条短语最多 64 个字符。"
        }
    }
    component AppearancePreview: CandidatePanel {
        id: sample
        landscape: true
        property int selected: 0
        property int page: 0
        readonly property var words: ["晚霞", "晚夏", "晚", "玩", "万", "湾", "完", "碗", "弯",
                                      "挽", "丸", "腕", "宛", "顽", "婉", "豌", "皖", "蜿"]
        readonly property int count: win.settings.vertical ? 3 : 9
        onCountChanged: { page = 0; selected = 0 }
        view: ({ title: "wan'xia", numbered: true, page: page, pages: words.length / count,
                 selected: selected, words: words.slice(page * count, (page + 1) * count) })
        onActivate: index => {
            if (index >= 0) selected = index
            else {
                page += index === RibbonView.Next ? 1 : -1
                selected = 0
            }
        }
    }

    component AppearancePage: Column {
        width: parent.width
        Title { text: "界面" }
        Group {
            Setting {
                glyph: "palette"; title: "明暗模式"
                Segments { option: "theme"; items: ["跟随系统", "浅色", "深色"]; buttonWidth: 76 }
            }
            Divider {}
            Setting {
                glyph: "spark"; title: "外观样式"
                Segments { option: "style"; items: appModel.styles; buttonWidth: 76 }
            }
            Divider {}
            Setting {
                glyph: "tune"; title: "强调色"
                description: win.accents[win.settings.accent].name
                Repeater {
                    model: win.accents
                    delegate: AbstractButton {
                        id: swatch
                        required property int index
                        required property var modelData
                        text: modelData.name
                        objectName: "accent" + index
                        width: 36; height: 36
                        hoverEnabled: true
                        readonly property bool chosen: win.settings.accent === index
                        readonly property color tone: win.dark ? modelData.dark : modelData.light
                        Accessible.role: Accessible.RadioButton
                        Accessible.checked: chosen
                        ToolTip.text: text
                        ToolTip.visible: hovered
                        ToolTip.delay: 400
                        onClicked: appModel.setOption("accent", index)
                        background: Rectangle {
                            color: "transparent"; radius: 18
                            border.width: swatch.visualFocus ? 2 : swatch.chosen || swatch.hovered ? 1 : 0
                            border.color: swatch.visualFocus ? win.ink : swatch.tone
                            Rectangle {
                                anchors.centerIn: parent
                                width: swatch.down ? 24 : 28; height: width; radius: width / 2
                                color: swatch.tone
                                Glyph {
                                    anchors.centerIn: parent
                                    visible: swatch.chosen
                                    name: "ok"; width: 17; height: 17; ink: win.accentText
                                }
                            }
                        }
                    }
                }
                IconAction {
                    text: "恢复推荐色 · " + win.accents[win.settings.suggested].name
                    glyph: "layout_undo"
                    enabled: win.settings.suggested !== win.settings.accent
                    onClicked: appModel.setOption("accent", win.settings.suggested)
                }
            }
        }
        Title { text: "候选栏" }
        Group {
            Setting {
                glyph: "shield"; title: "减少透明度"
                description: !win.settings.glass ? "当前样式使用实色" :
                    win.settings.privateMode ? "隐私模式下使用实色" : "磨砂和玻璃样式改用实色背景"
                Toggle { text: "减少透明度"; option: "reduceTransparency"; enabled: win.settings.glass }
            }
            Divider {}
            Setting {
                visible: win.status.kwin
                glyph: "spark"; title: "闻弦候选窗"
                description: "用于 KWin 原生输入，关闭后使用兼容样式"
                Toggle { text: "闻弦候选窗"; option: "nativePanel" }
            }
            Divider { visible: win.status.kwin }
            Setting {
                glyph: "text"; title: "文字大小"
                IconAction {
                    text: "减小字号"; glyph: "minus"
                    enabled: win.settings.fontSize > 10
                    onClicked: appModel.setOption("fontSize", win.settings.fontSize - 1)
                }
                Copy {
                    height: 36; width: 54; horizontalAlignment: Text.AlignHCenter
                    text: win.settings.fontSize + " pt"; font.weight: Font.Medium
                }
                IconAction {
                    text: "增大字号"; glyph: "plus"
                    enabled: win.settings.fontSize < 22
                    onClicked: appModel.setOption("fontSize", win.settings.fontSize + 1)
                }
            }
            Divider {}
            Setting {
                glyph: "keyboard"; title: "排列方式"
                Segments { option: "vertical"; items: ["横排", "竖排"] }
            }
        }
        Note {
            topPadding: 14; leftPadding: 6
            text: "预览可点选和翻页。闻弦候选窗在 KWin 支持模糊时显示透明效果，兼容窗口使用实色。由应用或 IBus 绘制的候选栏沿用各自的外观。"
        }
    }

    component SystemPage: Column {
        width: parent.width
        Rectangle {
            width: parent.width; height: systemGroup.height + 42
            radius: 22; color: win.tint
            Column {
                id: systemGroup
                x: 22; y: 20; width: parent.width - 44; spacing: 10
                RowLayout {
                    width: parent.width
                    Column {
                        Layout.fillWidth: true; spacing: 4
                        Copy { text: win.serviceTitle; color: win.accentInk; font.pixelSize: 20; font.weight: Font.Medium }
                        Copy { text: win.status.platform; color: win.accentInk; font.pixelSize: 13 }
                    }
                    ServiceButton { visible: win.status.kwin || !win.status.wayland }
                }
                Note {
                    color: win.accentInk
                    text: win.status.kwin ?
                        (win.status.selected ? (win.status.restorable ?
                            "KWin 已选择闻弦。恢复时，会切回上次备份的输入法。" :
                            "可在「系统设置 → 虚拟键盘」中切换输入法。") :
                            "启用后，KWin 会切换到闻弦。原输入法的选择会先备份，之后可在这里恢复。") :
                        win.status.wayland ? "请在桌面环境的输入法设置里选择「闻弦输入法」。" :
                        win.status.other ? "当前服务占用了输入接口。请先退出 Fcitx 5，再启动闻弦。" :
                        "关闭设置窗口后，已启动的输入服务会继续运行。"
                }
                // A real Qt text client. No trial engine or synthetic keys.
                Field {
                    id: systemTest
                    width: parent.width
                    placeholderText: "在这里测试当前系统输入法"
                    Accessible.name: "测试当前系统输入法"
                    rightPadding: 48
                    maximumLength: 2048
                    enabled: !win.status.pending
                    onVisibleChanged: if (!visible) clear()
                    IconAction {
                        anchors.right: parent.right; anchors.rightMargin: 6
                        anchors.verticalCenter: parent.verticalCenter
                        glyph: "close"; text: "清空系统试打"
                        visible: systemTest.text.length > 0 || systemTest.inputMethodComposing
                        onClicked: {
                            if (systemTest.activeFocus) Qt.inputMethod.reset()
                            systemTest.clear()
                            systemTest.forceActiveFocus()
                        }
                    }
                }
            }
        }
        Title { text: "输入模式" }
        Group {
            Setting {
                glyph: "keyboard"; title: "默认中文方案"
                Segments { option: "wubi"; items: ["全键拼音", "五笔 86"]; buttonWidth: 80 }
            }
        }
        Title { text: "常用快捷键" }
        Group {
            Repeater {
                model: [
                    ["启用或关闭中文输入", "Ctrl + 空格"],
                    ["切换英文直通", "Shift"],
                    ["切换拼音和五笔", "Ctrl + Shift + F12"],
                    ["切换英文预测", "Ctrl + Shift + E"],
                    ["接受英文补全", "Tab"],
                    ["选择下一个词", "Ctrl + ;"],
                    ["切换中英文标点", "Ctrl + ."],
                    ["候选翻页", "PgUp / PgDn"]
                ]
                delegate: Item {
                    required property int index
                    required property var modelData
                    width: parent.width; height: 47
                    Rectangle { x: 18; width: parent.width - 36; height: 1; visible: index !== 0; color: win.outline }
                    Copy { x: 20; height: parent.height; text: modelData[0]; font.pixelSize: 14 }
                    Rectangle {
                        width: kbd.width + 20; height: 29
                        anchors.right: parent.right; anchors.rightMargin: 18; anchors.verticalCenter: parent.verticalCenter
                        color: win.surface; radius: 8
                        Copy { id: kbd; anchors.centerIn: parent; text: modelData[1]; font.pixelSize: 13; color: win.accentInk }
                    }
                }
            }
        }
        Note {
            topPadding: 14; leftPadding: 6
            text: "这里列出默认按键。系统里修改过的切换键会优先使用。"
        }
    }
    component ServiceButton: NavAction {
        filled: !win.status.active
        enabled: !win.status.pending && (win.status.wayland ?
            win.status.kwin && (!win.status.selected || win.status.restorable) : !win.status.other)
        text: win.status.pending ? "切换中…" :
            win.status.wayland ? (win.status.selected ? "恢复原输入法" : "启用独立版") :
            (win.status.active ? "停止服务" : "启动服务")
        onClicked: appModel.system.switchService()
    }

    Rectangle {
        id: sidebar
        anchors.left: parent.left; anchors.top: parent.top; anchors.bottom: parent.bottom
        width: win.width >= 900 ? 214 : 185
        color: win.rail
        Row {
            x: 25; y: 28; spacing: 12
            Image {
                source: "qrc:/prelude/ic_launcher.png"
                width: 44; height: 44; mipmap: true
                anchors.verticalCenter: parent.verticalCenter
            }
            Column {
                Copy { text: "闻弦"; font.pixelSize: 23; font.weight: Font.DemiBold }
                Copy { text: "Prelude"; color: win.muted; font.pixelSize: 12; font.letterSpacing: .5 }
            }
        }
        Column {
            anchors.left: sidebar.left; anchors.right: sidebar.right; anchors.margins: 14
            y: 112; spacing: 6
            Repeater {
                model: win.pages
                delegate: AbstractButton {
                    id: navigation
                    required property int index
                    required property string modelData
                    width: parent.width; height: 48
                    hoverEnabled: true
                    text: modelData
                    readonly property bool current: win.section === index
                    Accessible.role: Accessible.PageTab
                    Accessible.selected: current
                    onClicked: win.navigate(index)
                    background: Rectangle {
                        radius: 24
                        color: navigation.current ? win.tint : navigation.hovered ? win.paper : "transparent"
                        border.color: win.accent; border.width: navigation.visualFocus ? 1 : 0
                    }
                    contentItem: Item {
                        Glyph {
                            x: 17; name: win.icons[navigation.index]; ink: navigation.current ? win.accent : win.muted
                            anchors.verticalCenter: parent.verticalCenter
                        }
                        Copy {
                            x: 52; anchors.verticalCenter: parent.verticalCenter
                            text: navigation.text; color: navigation.current ? win.accentInk : win.ink
                            font.weight: navigation.current ? Font.Medium : Font.Normal
                        }
                    }
                }
            }
        }
        AbstractButton {
            id: serviceState
            anchors.bottom: parent.bottom; anchors.bottomMargin: 22
            anchors.horizontalCenter: parent.horizontalCenter
            width: parent.width - 28; height: 64; hoverEnabled: true
            text: win.serviceTitle
            onClicked: win.navigate(3)
            background: Rectangle {
                color: serviceState.hovered || serviceState.visualFocus ? win.paper : "transparent"
                radius: 15
            }
            contentItem: Item {
                Rectangle {
                    x: 13; y: 18; width: 9; height: 9; radius: 5
                    color: win.status.active ? (win.dark ? "#70d7ba" : "#198663") : win.status.other ? win.accent : win.muted
                }
                Column {
                    x: 30; anchors.verticalCenter: parent.verticalCenter; spacing: 3
                    Copy { text: win.serviceTitle; font.pixelSize: 13; font.weight: Font.Medium }
                    Copy { text: win.status.platform; color: win.muted; font.pixelSize: 11 }
                }
            }
        }
    }

    Item {
        id: body
        anchors.left: sidebar.right; anchors.right: parent.right
        anchors.top: parent.top; anchors.bottom: parent.bottom
        readonly property real margin: win.width >= 900 ? 36 : 24
        // Qt's software Shape renderer may paint icons beyond a Flickable
        // clip. Keep an opaque header behind the stationary preview.
        Rectangle {
            z: 1; width: parent.width; height: scroll.y
            color: win.paper
        }
        RowLayout {
            z: 2
            x: body.margin; width: parent.width - 2 * body.margin; height: 88
            Copy {
                text: win.pages[win.section]; font.pixelSize: 26; font.weight: Font.DemiBold
                Layout.fillWidth: true
            }
            ServiceButton {
                visible: win.section === 0 && !win.status.active && win.status.kwin && !win.status.selected
            }
        }
        AppearancePreview {
            id: appearancePreview
            z: 2
            visible: win.section === 2
            y: 82; width: pageContent.width
            anchors.horizontalCenter: parent.horizontalCenter
        }
        Flickable {
            id: scroll
            anchors.fill: parent
            anchors.topMargin: win.section === 2 ? appearancePreview.y + appearancePreview.height + 2 : 88
            clip: true
            contentWidth: width
            contentHeight: pageContent.height + 28
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }
            Column {
                id: pageContent
                width: Math.min(parent.width - 2 * body.margin, 880)
                anchors.horizontalCenter: parent.horizontalCenter
                Note {
                    visible: !win.settings.valid
                    bottomPadding: 12; color: win.accent
                    text: "无法读取设置或模型文件，已保留原文件。"
                }
                InputPage { visible: win.section === 0 }
                PhrasesPage { visible: win.section === 1 }
                AppearancePage { visible: win.section === 2 }
                SystemPage { visible: win.section === 3 }
            }
        }
    }
    Timer { id: noticeTimer; interval: 3300 }
    Rectangle {
        anchors.bottom: parent.bottom; anchors.bottomMargin: 22
        anchors.horizontalCenter: body.horizontalCenter
        color: win.ink
        radius: 15; width: noticeText.implicitWidth + 40; height: 46
        opacity: noticeTimer.running ? 1 : 0
        visible: opacity > 0
        Behavior on opacity { NumberAnimation { duration: 120 } }
        Copy { id: noticeText; anchors.centerIn: parent; color: win.paper; font.pixelSize: 14 }
    }
}
