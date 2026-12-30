import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtQuick.Dialogs
import Prelude 1.0

ApplicationWindow {
    id: win
    width: 960
    height: 720
    minimumWidth: 760
    minimumHeight: 580
    title: win.ui("闻弦输入法")
    visible: true
    readonly property var settings: appModel.options
    readonly property int displayLanguage: appModel.uiLocale(settings.uiLanguage || 0)
    function ui(key) { return displayLanguage ? appModel.uiText(displayLanguage, key) : key }
    readonly property var status: appModel.system.status
    readonly property var trial: appModel.trial.view
    // Ubuntu 24.04 ships Qt 6.4. Its platform palette predates colorScheme.
    SystemPalette { id: systemPalette }
    readonly property bool platformDark: Qt.styleHints && Qt.styleHints.colorScheme !== undefined
        ? Qt.styleHints.colorScheme === Qt.Dark : systemPalette.window.hslLightness < .5
    readonly property bool dark: settings.theme === 2 || (settings.theme === 0 && platformDark)
    // Brand palette, shared with the Android settings: neutral greys in the
    // dark theme, a light blue-grey in the light theme, Prelude blue only
    // for focus, selection and primary actions. The candidate accent picked
    // under Appearance colours the candidate window and its previews only.
    readonly property color paper: dark ? "#1c1c1e" : "#f5f7fa"
    readonly property color rail: dark ? "#161618" : "#eceff4"
    readonly property color surface: dark ? "#2c2c2e" : "#ffffff"
    readonly property color rowFill: surface
    readonly property color control: dark ? "#3a3a3c" : "#eef1f6"
    readonly property color ink: dark ? "#f2f2f7" : "#13213f"
    readonly property color muted: dark ? "#a1a1a8" : "#5b6880"
    readonly property var accents: appModel.accents
    readonly property color accent: "#2f6bff"
    readonly property color accentText: "#ffffff"
    readonly property color tint: dark ? "#2a3550" : "#e8efff"
    readonly property color accentInk: dark ? "#7fb2ff" : "#1f4fd1"
    readonly property color outline: dark ? "#3a3a3c" : "#e1e6ee"
    property int section: 0
    property bool plainSample: false
    color: paper
    font.family: "Noto Sans CJK SC"
    font.pixelSize: 15
    onClosing: close => { if (status.pending || library.busy) { close.accepted = false; flash(win.ui("请等待当前任务完成")) } }

    readonly property var pages: [win.ui("试打与输入"), win.ui("语言与切换"), win.ui("键盘外观"), win.ui("系统与快捷键"), win.ui("预测引擎"), win.ui("语言包与词库"), win.ui("短语与记录"), win.ui("输入工具"), win.ui("使用指南"), win.ui("手写识字")]
    readonly property var icons: ["keyboard", "switch_ime", "palette", "device", "spark", "book", "history", "tune", "about", "edit"]
    readonly property var methods: [
        ["pinyin", win.ui("全键拼音"), "nihao", win.ui("中文")], ["direct", win.ui("英文直通"), "", "Shift"],
        ["wubi", win.ui("五笔 86"), "wqvb", win.ui("中文")], null, // ABI slot 3 is touch-only
        ["en", win.ui("英文预测"), "hel", "English"], ["ja", "日本語", "konnichiha", win.ui("日语 · 罗马字")],
        ["ko", "한국어", "dkssudgktpdy", win.ui("韩语 · 两套式")], ["es", "Español", "hola", win.ui("西班牙语")],
        ["fr", "Français", "bonjour", win.ui("法语")], ["de", "Deutsch", "hallo", win.ui("德语")],
        ["pt", "Português", "obrigado", win.ui("葡萄牙语")], ["ru", "Русский", "ghbdtn", win.ui("俄语 · ЙЦУКЕН")]
    ]
    readonly property var order: {
        const sequence = []
        for (let i=0; i<methods.length; i++) {
            if (i!==1 && methods[i]) sequence.push(i)
        }
        return sequence.sort((i,j) => {
            const left = settings["order."+methods[i][0]] || 20+i
            const right = settings["order."+methods[j][0]] || 20+j
            return left-right
        })
    }
    readonly property var library: appModel.library
    property string packView: "languages"
    property string packFilter: ""
    property int predictionMode: -1
    function restrictMode(mode) {
        navigate(4)
        predictionMode = mode
    }
    function methodIndex(code) { return methods.findIndex(row => row && row[0] === code) }
    function methodAt(index) { return methods[index] || methods[0] }
    function methodName(code) {
        const i=methodIndex(code)
        return i<0 ? code : methods[i][1]
    }
    function openPacks(which, filter) {
        packView = which
        packFilter = filter || ""
        navigate(5)
    }
    function tryMode(mode) {
        navigate(0)
        appModel.trial.mode(mode)
        typingPage.focusInput()
    }
    function confirm(title, message, action) {
        warning.title=title
        warning.message=message
        warning.action=action
        warning.open()
    }
    Dialog {
        id: warning
        property string message
        property var action
        anchors.centerIn: parent
        width: Math.min(win.width-80,410)
        modal: true
        padding: 24
        header: Copy { text: warning.title; topPadding: 20; leftPadding: 24; font.pixelSize: 20; font.bold: true }
        background: Rectangle { radius: 16; color: win.surface; border.width: 1; border.color: win.outline }
        contentItem: Column {
            spacing: 22
            Note { text: warning.message; font.pixelSize: 15 }
            Row {
                spacing: 8; anchors.right: parent.right
                NavAction { text: win.ui("取消"); onClicked: warning.reject() }
                NavAction { text: win.ui("确认"); filled: true; onClicked: warning.accept() }
            }
        }
        onAccepted: if (action) action()
        onClosed: action=null
    }
    readonly property string serviceTitle: !status.standalone ? win.ui("输入法插件") : status.pending ? win.ui("正在切换…") : status.active ? win.ui("独立版已启用")
        : status.other ? win.ui("Fcitx 5 运行中") : win.ui("独立版未启用")

    function flash(message) {
        if (glossary.visible) return
        noticeText.text = message
        noticeTimer.restart()
    }
    function focusTrial() {
        if (section === 0 && !glossary.visible) typingPage.focusInput()
    }
    function navigate(index, showHistory = false) {
        if ((section === 0 || section === 2) && index !== 0 && index !== 2) appModel.trial.cancel()
        section = index
        predictionMode = -1
        scroll.contentY = 0
        // Land in the typing box when returning to the trial page.
        if (index === 0) Qt.callLater(win.focusTrial)
        else body.forceActiveFocus()
        if (index === 3) appModel.system.refresh()
        if (index === 6) {
            if (showHistory) personalPage.change(true)
            else library.reload()
        }
    }
    Connections {
        target: appModel
        function onNotice(message) { win.flash(win.ui(message)) }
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
        property bool reserveGlyph: false
        property bool subtle: false
        // Primary: filled blue. Secondary: outlined. Subtle: text only.
        readonly property color foreground: filled ? win.accentText : subtle ? win.accentInk : win.ink
        implicitHeight: 36
        implicitWidth: buttonLabel.implicitWidth + (glyph || reserveGlyph ? 50 : 30)
        opacity: enabled ? 1 : 0.45
        hoverEnabled: true
        background: Rectangle {
            radius: 10
            color: button.filled ? win.accent : button.subtle ? "transparent" : win.surface
            border.width: button.visualFocus ? 2 : button.filled || button.subtle ? 0 : 1
            border.color: button.visualFocus ? win.accentInk : win.outline
            Rectangle {
                anchors.fill: parent; radius: parent.radius
                color: button.filled ? "#000000" : win.ink
                opacity: button.down ? 0.12 : button.hovered ? 0.06 : 0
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
            radius: 10
            color: iconAction.down ? win.tint : iconAction.hovered || iconAction.visualFocus ? win.control : "transparent"
            border.width: iconAction.visualFocus ? 1 : 0
            border.color: win.accentInk
        }
        contentItem: Item {
            Glyph { anchors.centerIn: parent; width: 19; height: 19; name: iconAction.glyph; ink: iconAction.glyphColor }
        }
    }
    component Title: Copy {
        width: parent.width
        leftPadding: 6
        bottomPadding: 9
        topPadding: 22
        color: win.muted
        font.pixelSize: 13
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
        radius: 14
        color: win.surface
        border.width: 1
        border.color: win.outline
        Column {
            id: groupContent
            width: parent.width
        }
    }
    component Divider: Rectangle {
        x: 56; width: parent.width - x - 18; height: 1; color: win.outline
    }
    component Setting: Item {
        id: setting
        property string title
        property string description: ""
        property string glyph
        default property alias controls: endContent.data
        width: parent.width
        implicitHeight: Math.max(64, captions.height + 22, endContent.height + 16)
        Glyph {
            x: 18; anchors.verticalCenter: parent.verticalCenter; name: setting.glyph; ink: win.muted
        }
        Column {
            id: captions
            x: 56; width: endContent.x - x - 12
            spacing: 2
            anchors.verticalCenter: parent.verticalCenter
            Copy { width: parent.width; text: setting.title; font.weight: Font.Medium; wrapMode: Text.Wrap; elide: Text.ElideNone }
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
            color: "transparent"; radius: 17
            border.width: toggle.visualFocus ? 2 : 0; border.color: win.accentInk
            Rectangle {
                anchors.centerIn: parent
                width: 44; height: 26; radius: height / 2
                color: toggle.enabledValue ? win.accent : win.dark ? "#48484a" : "#d3dbe7"
                Behavior on color { ColorAnimation { duration: 120 } }
                Rectangle {
                    anchors.verticalCenter: parent.verticalCenter
                    x: toggle.enabledValue ? parent.width - width - 3 : 3
                    width: 20; height: 20; radius: 10
                    color: "#ffffff"
                    scale: toggle.down ? .9 : 1
                    Behavior on x { NumberAnimation { duration: 140; easing.type: Easing.OutCubic } }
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
        implicitHeight: 36
        color: win.control
        radius: 10
        Row {
            id: choices
            x: 3; y: 3; spacing: 2
            Repeater {
                model: segments.items
                delegate: AbstractButton {
                    id: choice
                    required property int index
                    required property string modelData
                    width: segments.buttonWidth; height: 30
                    text: modelData
                    hoverEnabled: true
                    readonly property bool selected: Number(win.settings[segments.option]) === index
                    Accessible.role: Accessible.RadioButton
                    Accessible.checked: selected
                    onClicked: appModel.setOption(segments.option, index)
                    background: Rectangle {
                        radius: 8
                        color: choice.selected ? (win.dark ? "#636366" : win.surface) : "transparent"
                        border.width: choice.visualFocus ? 2 : choice.selected && !win.dark ? 1 : 0
                        border.color: choice.visualFocus ? win.accentInk : win.outline
                    }
                    contentItem: Copy {
                        text: choice.text; font.pixelSize: 13
                        font.weight: choice.selected ? Font.Medium : Font.Normal
                        horizontalAlignment: Text.AlignHCenter
                        color: choice.selected || choice.hovered ? win.ink : win.muted
                    }
                }
            }
        }
    }

    // Switches views within a page. Looks like the option segments, so a
    // view switch is never mistaken for an action button beside it.
    component Tabs: Rectangle {
        id: tabs
        required property var items
        property int current: 0
        property bool locked: false
        signal picked(int index)
        implicitWidth: tabRow.width + 6
        implicitHeight: 38
        color: win.control
        radius: 11
        Row {
            id: tabRow
            x: 3; y: 3; spacing: 2
            Repeater {
                model: tabs.items
                delegate: AbstractButton {
                    id: tab
                    required property int index
                    required property string modelData
                    readonly property bool selected: tabs.current === index
                    width: tabLabel.implicitWidth + 30; height: 32
                    text: modelData
                    hoverEnabled: true
                    enabled: !tabs.locked
                    Accessible.role: Accessible.PageTab
                    Accessible.selected: selected
                    onClicked: if (!selected) tabs.picked(index)
                    background: Rectangle {
                        radius: 8
                        color: tab.selected ? (win.dark ? "#636366" : win.surface) : "transparent"
                        border.width: tab.visualFocus ? 2 : tab.selected && !win.dark ? 1 : 0
                        border.color: tab.visualFocus ? win.accentInk : win.outline
                    }
                    contentItem: Copy {
                        id: tabLabel
                        text: tab.text; font.pixelSize: 14
                        font.weight: tab.selected ? Font.Medium : Font.Normal
                        horizontalAlignment: Text.AlignHCenter
                        color: tab.selected || tab.hovered ? win.ink : win.muted
                        opacity: tab.enabled ? 1 : .5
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
        sceneData: ({ options: win.settings, dark: win.dark, view: view, landscape: landscape, plain: landscape && win.plainSample })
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
        function focusInput() { input.forceActiveFocus() }
        width: parent.width
        implicitHeight: hasChoices ? trialViewport.y + trialViewport.height + 16 : 172
        color: win.surface; radius: 16
        border.width: 1; border.color: win.outline
        readonly property bool hasChoices: win.trial.ready && (win.trial.words.length > 0 || win.trial.panelOnly)
        readonly property bool empty: !win.trial.text && !win.trial.composing

        KeyboardArt { anchors.right: parent.right; anchors.rightMargin: 23; y: 2 }
        Row {
            x: 24; y: 14; spacing: 8
            Copy {
                text: win.methodAt(win.trial.mode)[1]
                font.pixelSize: 22
                font.weight: Font.DemiBold
                color: win.ink
            }
            IconAction {
                glyph: "switch_ime"
                glyphColor: win.muted
                text: win.ui("试打下一种输入方式")
                onClicked: { appModel.trial.mode(-1); input.forceActiveFocus() }
            }
        }
        Row {
            x: 25; y: 57; spacing: 6
            Glyph {
                name: win.settings.privateMode ? "shield" : "active"
                ink: win.muted; width: 16; height: 16; anchors.verticalCenter: parent.verticalCenter
            }
            Copy {
                color: win.muted; font.pixelSize: 13
                text: !win.trial.ready ? win.ui("无法加载本地模型") :
                      win.settings.privateMode ? win.ui("隐私模式已开启") :
                      win.trial.methods ? win.ui("方向键移动，空格切换输入法，Esc 返回") :
                      win.trial.mode === 1 ? win.ui("单按 Shift 返回原输入法") :
                      win.trial.mode === 4 ? win.ui("按 Tab 接受英文补全") :
                      win.trial.panelOnly ? win.ui("空格选词 · 回车输入原文 · Esc 取消") :
                      win.trial.composing ? win.ui("空格确认首选，数字键选词") :
                      win.ui("试试 ") + win.methodAt(win.trial.mode)[2] + win.ui("，按空格确认 · 试打不记录")
            }
        }
        Rectangle {
            id: trialBox
            x: 16; y: 96; width: parent.width - 32; height: 56
            color: win.paper; radius: 12
            border.width: input.activeFocus ? 2 : 1; border.color: input.activeFocus ? win.accent : win.outline
            Glyph { x: 18; anchors.verticalCenter: parent.verticalCenter; name: "edit"; ink: win.muted }
            Item {
                id: input
                objectName: "trialInput"
                x: 53; width: parent.width - 104; height: parent.height
                clip: true
                activeFocusOnTab: true
                Accessible.role: Accessible.EditableText
                Accessible.name: win.ui("试打")
                Accessible.description: win.trial.text || ""
                Keys.onPressed: event => {
                    event.accepted = appModel.trial.key(event.key, event.text, event.modifiers, false, event.isAutoRepeat)
                }
                Keys.onReleased: event => {
                    event.accepted = appModel.trial.key(event.key, event.text, event.modifiers, true, event.isAutoRepeat)
                }
                Copy {
                    anchors.verticalCenter: parent.verticalCenter
                    x: 2; color: win.muted; font.pixelSize: 16; text: win.ui("点此试打")
                    visible: preview.empty
                }
                Row {
                    id: typed
                    anchors.verticalCenter: parent.verticalCenter
                    x: Math.min(0, parent.width - cursor.x - 6)
                    Copy { text: win.trial.text || ""; font.pixelSize: 19 }
                    Copy { text: win.trial.left || ""; font.pixelSize: 19; color: win.accentInk; font.underline: true }
                    Rectangle {
                        id: cursor
                        anchors.verticalCenter: parent.verticalCenter
                        color: win.accent; width: 2; height: 23; opacity: input.activeFocus ? 1 : 0
                    }
                    Copy { text: win.trial.right || ""; font.pixelSize: 19; color: win.accentInk; font.underline: true }
                }
            }
            MouseArea {
                anchors.fill: parent
                cursorShape: Qt.IBeamCursor
                onPressed: input.forceActiveFocus()
            }
            IconAction {
                anchors.right: parent.right; anchors.rightMargin: 10; anchors.verticalCenter: parent.verticalCenter
                glyph: "close"; text: win.ui("清空试打")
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
        function focusInput() { trialPanel.focusInput() }
        TrialPanel { id:trialPanel }
        Item {
            id: news
            width: parent.width; height: updatePanel.height+14; visible:false
            Component.onCompleted: Qt.callLater(function(){
                if (win.section===0 && win.settings.announce && win.settings.seen<2 && win.settings.valid) {
                    news.visible=true
                    appModel.setOption("seen",2)
                }
            })
            Group {
                id: updatePanel; y:14
                Setting {
                    title:win.ui("闻弦桌面版更新"); glyph:"spark"
                    description:win.ui("输入时显示候选，选完自动收起")
                    NavAction { text:win.ui("看看怎么用"); onClicked:{ news.visible=false; win.navigate(8) } }
                    IconAction { glyph:"close"; text:win.ui("收起更新提示"); onClicked:news.visible=false }
                }
            }
        }
        Title { text: win.ui("智能输入") }
        Group {
            Setting {
                glyph: "shield"; title: win.ui("隐私模式")
                description: win.ui("不读取光标前的文字，不使用个人短语")
                Toggle { text: win.ui("隐私模式"); option: "privateMode" }
            }
        }
        Title { text: win.ui("未完成的输入") }
        Group {
            Setting {
                glyph: "keyboard"; title: win.ui("仅在候选栏显示原始输入")
                description: win.ui("拼音、五笔、日语和韩语输入时，回车输入原文，空格选词")
                Toggle { text: win.ui("仅在候选栏显示原始输入"); option: "panelPreedit" }
            }
            Divider {}
            Setting {
                glyph: "backspace"; title: win.ui("退格撤销选词")
                description: win.ui("分段选词时，先还原上一次选择的拼音")
                Toggle { text: win.ui("退格撤销选词"); option: "undoPick" }
            }
            Divider {}
            Setting {
                glyph: "switch_ime"; title: win.ui("切换输入模式时")
                Segments { option: "onSwitch"; items: [win.ui("选首项"), win.ui("留原文"), win.ui("舍弃")] }
            }
            Divider {}
            Setting {
                glyph: "keyboard"; title: win.ui("关闭输入法时")
                Segments { option: "onClose"; items: [win.ui("选首项"), win.ui("留原文"), win.ui("舍弃")] }
            }
        }
    }
    component Field: TextField {
        id: field
        implicitHeight: 40
        leftPadding: 12; rightPadding: 12
        font: win.font
        color: win.ink
        placeholderTextColor: win.muted
        selectedTextColor: win.accentText
        selectionColor: win.accent
        background: Rectangle {
            color: win.surface; radius: 10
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
            win.flash(win.ui("已保存短语"))
        }
        Rectangle {
            width: parent.width; height: phraseEditor.height + 44; radius: 16; color: win.surface
            border.width: 1; border.color: win.outline
            Column {
                id: phraseEditor
                width: parent.width - 44; x: 22; y: 20
                spacing: 10
                Copy { text: win.ui("添加常用短语"); font.pixelSize: 18; font.weight: Font.DemiBold }
                Note { text: win.ui("在全键拼音中输入简码，短语会排在第一位。") }
                RowLayout {
                    width: parent.width; spacing: 10
                    Field {
                        id: code
                        Layout.preferredWidth: 126
                        maximumLength: 32
                        placeholderText: win.ui("简码，如 wx")
                        Accessible.name: win.ui("简码")
                        inputMethodHints: Qt.ImhLatinOnly | Qt.ImhNoPredictiveText | Qt.ImhPreferLowercase
                        validator: RegularExpressionValidator { regularExpression: /[a-zA-Z]{0,32}/ }
                        onAccepted: phrase.forceActiveFocus()
                    }
                    Field {
                        id: phrase
                        Layout.fillWidth: true
                        placeholderText: win.ui("短语，如 闻弦输入法")
                        Accessible.name: win.ui("短语")
                        onAccepted: phrasePage.add()
                    }
                    NavAction {
                        filled: true
                        text: phrasePage.editing ? win.ui("更新") : win.ui("添加")
                        glyph: phrasePage.editing ? "ok" : "plus"
                        enabled: code.text.length > 0 && phrase.text.trim().length > 0
                        onClicked: phrasePage.add()
                    }
                }
            }
        }
        Title { text: win.ui("我的短语  ·  ") + phrasePage.entries.length }
        Group {
            visible: phrasePage.entries.length === 0
            Column {
                width: parent.width; topPadding: 32; bottomPadding: 32; spacing: 9
                Glyph { anchors.horizontalCenter: parent.horizontalCenter; name: "book"; width: 37; height: 37; ink: win.muted }
                Copy { anchors.horizontalCenter: parent.horizontalCenter; text: win.ui("还没有保存短语"); font.pixelSize: 17; font.weight: Font.Medium }
                Note { text: win.ui("这里只显示你主动添加的内容，保存在本机。"); horizontalAlignment: Text.AlignHCenter }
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
                height: 56; radius: 12
                color: win.surface
                border.width: 1; border.color: win.outline
                RowLayout {
                    anchors.fill: parent; anchors.leftMargin: 18; anchors.rightMargin: 16; spacing: 8
                    Copy { text: phraseLine.modelData.key; color: win.accentInk; font.weight: Font.Medium; Layout.preferredWidth: 100 }
                    Copy { text: phraseLine.modelData.word; Layout.fillWidth: true }
                    IconAction {
                        text: win.ui("编辑短语"); glyph: "edit"
                        onClicked: {
                            code.text = phraseLine.modelData.key
                            phrase.text = phraseLine.modelData.word
                            phrasePage.pendingRemoval = ""
                            phrase.forceActiveFocus()
                        }
                    }
                    IconAction {
                        visible: phrasePage.pendingRemoval !== phraseLine.modelData.key
                        text: win.ui("删除短语"); glyph: "delete"
                        onClicked: phrasePage.pendingRemoval = phraseLine.modelData.key
                    }
                    NavAction {
                        visible: phrasePage.pendingRemoval === phraseLine.modelData.key
                        text: win.ui("确认删除")
                        onClicked: {
                            const key = phraseLine.modelData.key
                            phrasePage.pendingRemoval = ""
                            appModel.removeShortcut(key)
                        }
                    }
                    IconAction {
                        visible: phrasePage.pendingRemoval === phraseLine.modelData.key
                        text: win.ui("取消"); glyph: "close"
                        onClicked: phrasePage.pendingRemoval = ""
                    }
                }
            }
        }
        Note {
            topPadding: 14; leftPadding: 6
            text: win.settings.privateMode ? win.ui("已开启隐私模式，个人短语暂时不会出现在候选中。") :
                  win.ui("简码由 1 至 32 个字母组成，每条短语最多 64 个字符。")
        }
    }
    component AppearancePreview: CandidatePanel {
        id: sample
        landscape: true
        property int selected: 0
        property int page: 0
        readonly property var words: ["晚霞", "晚夏", "晚", "玩", "万", "湾", "完", "碗", "弯",
                                      "挽", "丸", "腕", "宛", "顽", "婉", "豌", "皖", "蜿"]
        readonly property int count: win.settings.vertical ? 3 : (win.settings.pageSize||9)
        onCountChanged: { page = 0; selected = 0 }
        view: ({ title: "wan'xia", numbered: true, page: page, pages: Math.ceil(words.length / count),
                 selected: selected, words: words.slice(page * count, (page + 1) * count) })
        onActivate: index => {
            if (index >= 0) selected = index
            else {
                page += index === RibbonView.Next ? 1 : -1
                selected = 0
            }
        }
    }

    component StyleButton: AbstractButton {
        id: styleButton
        required property int look
        objectName: "style"+look
        width: Math.floor((parent.width+7)/parent.columns)-7
        height: 40
        readonly property bool active: win.settings.style === look
        hoverEnabled: true
        text: win.ui(appModel.styles[look])
        Accessible.role: Accessible.RadioButton
        Accessible.checked: active
        onClicked: appModel.setOption("style",look)
        background: Rectangle {
            radius: 10
            color: styleButton.active ? win.tint : styleButton.hovered ? win.control : win.surface
            border.width: styleButton.active || styleButton.visualFocus ? 2 : 1
            border.color: styleButton.active || styleButton.visualFocus ? win.accent : win.outline
        }
        contentItem: Copy {
            text: styleButton.text
            color: styleButton.active ? win.accentInk : win.ink
            font.pixelSize: 14; font.weight: styleButton.active ? Font.Medium : Font.Normal
            fontSizeMode: Text.HorizontalFit; minimumPixelSize: 12
            horizontalAlignment: Text.AlignHCenter
        }
    }

    component AppearancePage: Column {
        width: parent.width
        id: page
        // Presets follow the built-in looks and own their colors.
        readonly property var presetGroups: appModel.presetGroups
        readonly property bool preset: win.settings.style >= presetGroups[0].first
        property int presetGroup: Math.max(0, presetGroups.findIndex(g => win.settings.style >= g.first && win.settings.style < g.first+g.count))
        Title { text: win.ui("界面") }
        Group {
            Setting {
                glyph: "palette"; title: win.ui("明暗模式")
                Segments { option: "theme"; items: [win.ui("跟随系统"), win.ui("浅色"), win.ui("深色")]; buttonWidth: 76 }
            }
            Divider {}
            Column {
                x: 18; width: parent.width-36; topPadding: 16; bottomPadding: 15; spacing: 12
                Copy { text: win.ui("外观样式"); font.weight: Font.Medium }
                Grid {
                    width: parent.width; columns: width >= 740 ? 6 : 4; spacing: 7
                    Repeater {
                        model: page.presetGroups[0].first
                        delegate: StyleButton { required property int index; look: index }
                    }
                }
                Copy { topPadding: 4; text: win.ui("风格预设"); font.weight: Font.Medium }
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
                            text: win.ui(modelData.name)
                            hoverEnabled: true
                            leftPadding: 12; rightPadding: 12; height: 30
                            Accessible.role: Accessible.RadioButton
                            Accessible.checked: chosen
                            onClicked: page.presetGroup = index
                            background: Rectangle {
                                radius: 15
                                color: chip.chosen ? win.tint : chip.hovered ? win.control : "transparent"
                                border.width: chip.visualFocus ? 2 : 1
                                border.color: chip.chosen || chip.visualFocus ? win.accent : win.outline
                            }
                            contentItem: Copy {
                                text: chip.text; font.pixelSize: 13
                                color: chip.chosen ? win.accentInk : win.ink
                            }
                        }
                    }
                }
                Grid {
                    width: parent.width; spacing: 7
                    columns: width >= 660 && page.presetGroups[page.presetGroup].count > 6 ? 4 : 3
                    Repeater {
                        model: page.presetGroups[page.presetGroup].count
                        delegate: StyleButton { required property int index; look: page.presetGroups[page.presetGroup].first + index }
                    }
                }
            }
            Divider { visible: !page.preset }
            Setting {
                visible: !page.preset
                glyph: "tune"; title: win.ui("强调色")
                description: win.ui(win.accents[win.settings.accent].name)
                Grid {
                    columns: 8; spacing: 4
                    Repeater {
                        model: win.accents
                        delegate: AbstractButton {
                            id: swatch
                            required property int index
                            required property var modelData
                            text: win.ui(modelData.name)
                            objectName: "accent" + index
                            width: 34; height: 34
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
                                    width: swatch.down ? 22 : 26; height: width; radius: width / 2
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
                }
                IconAction {
                    text: win.ui("恢复推荐色 · ") + win.ui(win.accents[win.settings.suggested].name)
                    glyph: "layout_undo"
                    enabled: win.settings.suggested !== win.settings.accent
                    onClicked: appModel.setOption("accent", win.settings.suggested)
                }
            }
            Divider {}
            Setting {
                glyph: "palette"; title: win.ui("按样式记住颜色")
                description: win.ui("首次换用的样式采用推荐色，之后恢复上次选择")
                Toggle { text: win.ui("按样式记住颜色"); option: "rememberAccent" }
            }
            Divider {}
            Setting {
                glyph: "spark"; title: win.ui("简化装饰")
                description: win.settings.style<4 ? win.ui("适用于青花瓷等第二辑样式") : win.ui("隐藏角花、点阵和光带，保留选中提示")
                Toggle { text: win.ui("简化装饰"); option: "quiet"; enabled: win.settings.style>=4 }
            }
        }
        Title { text: win.ui("候选栏") }
        Group {
            Setting {
                glyph: "shield"; title: win.ui("减少透明度")
                description: !win.settings.glass ? win.ui("当前样式使用实色") :
                    win.settings.privateMode ? win.ui("隐私模式下使用实色") : win.ui("磨砂和玻璃样式改用实色背景")
                Toggle { text: win.ui("减少透明度"); option: "reduceTransparency"; enabled: win.settings.glass }
            }
            Divider {}
            Setting {
                visible: win.status.standalone
                glyph: "spark"; title: win.ui("闻弦候选窗")
                description: win.ui("在 KWin 和配套的 Qt、GTK 输入模块中使用统一样式")
                Toggle { text: win.ui("闻弦候选窗"); option: "nativePanel" }
            }
            Divider { visible: win.status.standalone }
            Setting {
                glyph: "text"; title: win.ui("文字大小")
                IconAction {
                    text: win.ui("减小字号"); glyph: "minus"
                    enabled: win.settings.fontSize > 10
                    onClicked: appModel.setOption("fontSize", win.settings.fontSize - 1)
                }
                Copy {
                    height: 36; width: 54; horizontalAlignment: Text.AlignHCenter
                    text: win.settings.fontSize + " pt"; font.weight: Font.Medium
                }
                IconAction {
                    text: win.ui("增大字号"); glyph: "plus"
                    enabled: win.settings.fontSize < 22
                    onClicked: appModel.setOption("fontSize", win.settings.fontSize + 1)
                }
            }
            Divider {}
            Setting {
                glyph: "keyboard"; title: win.ui("排列方式")
                Segments { option: "vertical"; items: [win.ui("横排"), win.ui("竖排")] }
            }
        }
        Note {
            topPadding: 14; leftPadding: 6
            text: !win.status.standalone ? win.ui("预览可点选和翻页。主题用于设置和试打，输入时的候选窗由 Fcitx 5、IBus 或应用绘制。") :
                win.ui("预览可点选和翻页。KWin 原生候选窗支持模糊，配套的 Qt、GTK 输入模块使用实色。关闭闻弦候选窗后使用兼容样式。")
        }
    }

    component SwitchRow: Setting {
        id: switchRow
        required property string name
        property bool available: true
        glyph: "tune"
        Toggle { text: switchRow.title; option: switchRow.name; enabled: switchRow.available }
    }

    component LanguagePage: Column {
        width: parent.width
        Note { text: win.ui("单按 Shift 临时直通英文。Ctrl + Shift + G 仅轮换下方选中的输入法。"); leftPadding: 6 }
        Title { text: win.ui("快捷切换") }
        Flow {
            width: parent.width-12; x: 6; spacing: 8
            Repeater {
                model: win.order
                delegate: NavAction {
                    id: cycleItem
                    required property int modelData
                    readonly property var row: win.methods[modelData]
                    readonly property string key: "cycle."+row[0]
                    visible: Boolean(win.settings["installed."+row[0]] && win.settings["enable."+row[0]])
                    filled: Boolean(win.settings[key])
                    text: row[1]
                    reserveGlyph: true
                    glyph: filled ? "ok" : ""
                    Accessible.role: Accessible.CheckBox
                    Accessible.checked: filled
                    Accessible.name: win.ui("快捷切换 ")+text
                    onClicked: appModel.setOption(key,filled?0:1)
                }
            }
        }
        Note { text: win.ui("未选中的输入法仍可在菜单里使用。上下移动输入法即可调整切换顺序。"); topPadding: 10; leftPadding: 6 }
        Title { text: win.ui("启用与排序") }
        Group {
            Repeater {
                model: win.order
                delegate: Column {
                    id: methodItem
                    required property int modelData
                    required property int index
                    readonly property var row: win.methods[modelData]
                    readonly property bool installed: Boolean(win.settings["installed."+row[0]])
                    readonly property bool active: Boolean(win.settings["enable."+row[0]])
                    readonly property bool primary: win.settings.default === modelData
                    width: parent.width
                    Divider { visible: methodItem.index>0 }
                    Setting {
                        glyph: methodItem.primary ? "ok" : "keyboard"
                        title: methodItem.row[1]
                        description: methodItem.row[3] + (methodItem.installed ? "" : win.ui(" · 未下载"))
                        NavAction {
                            text: win.ui("获取语言包"); visible: !methodItem.installed
                            onClicked: win.openPacks("languages",methodItem.row[0])
                        }
                        NavAction {
                            visible: methodItem.active && methodItem.installed
                            text: methodItem.primary ? win.ui("默认") : win.ui("设默认")
                            enabled: !methodItem.primary
                            subtle: !methodItem.primary
                            onClicked: appModel.setOption("default",methodItem.modelData)
                        }
                        IconAction {
                            visible: methodItem.installed
                            text: methodItem.row[1]+win.ui("的预测设置"); glyph: "tune"
                            onClicked: win.restrictMode(methodItem.modelData)
                        }
                        IconAction {
                            visible: methodItem.active && methodItem.installed
                            text: win.ui("试打 ")+methodItem.row[1]; glyph: "edit"
                            onClicked: win.tryMode(methodItem.modelData)
                        }
                        IconAction {
                            visible: methodItem.active; rotation: -90
                            enabled: methodItem.index>0
                            text: win.ui("上移"); glyph: "arrow"
                            onClicked: win.library.edit("move",methodItem.row[0],"up","")
                        }
                        IconAction {
                            visible: methodItem.active; rotation: 90
                            enabled: methodItem.index+1<win.order.length && Boolean(win.settings["enable."+win.methods[win.order[methodItem.index+1]][0]])
                            text: win.ui("下移"); glyph: "arrow"
                            onClicked: win.library.edit("move",methodItem.row[0],"down","")
                        }
                        Toggle {
                            visible: methodItem.installed || methodItem.active
                            text: win.ui("启用")+methodItem.row[1]; option: "enable."+methodItem.row[0]
                        }
                    }
                }
            }
        }
        Note { topPadding: 15; leftPadding: 6; text: win.ui("停用后保留该语言的词库和选词记录。停用默认输入法时，会自动选择列表中的第一项。") }
    }

    component PredictionPage: Column {
        width: parent.width
        Tabs {
            items: [win.ui("通用设置"), win.ui("按输入方式")]
            current: win.predictionMode < 0 ? 0 : 1
            onPicked: index => win.restrictMode(index ? (win.settings.default || 0) : -1)
        }
        Column {
            width: parent.width
            visible: win.predictionMode >= 0
            readonly property string code: win.methodAt(win.predictionMode)[0]
            readonly property string prefix: "skip."+code+"."
            id: restrictions
            Title { text: win.ui("选择输入方式") }
            Row {
                spacing: 12
                Picker {
                    width: 190; model: win.order.map(i=>win.methods[i][1])
                    currentIndex: win.order.indexOf(win.predictionMode)
                    onActivated: i=>win.predictionMode=win.order[i]
                }
                NavAction {
                    text: win.ui("恢复通用设置"); subtle: true
                    onClicked: win.confirm(win.ui("恢复")+win.methodName(restrictions.code)+win.ui("的预测设置？"),
                        win.ui("只清除此输入方式的限制，已保存的短语和选词记录不会删除。"),
                        ()=>appModel.setOption("inherit."+restrictions.code,1))
                }
            }
            Note {
                topPadding: 13; leftPadding: 6
                text: win.ui("默认沿用通用设置。打开下方开关可单独停用功能，不影响其他输入方式。")
            }
            Title { text: win.ui("在「")+win.methodName(restrictions.code)+win.ui("」中停用") }
            Group {
                SwitchRow { name: restrictions.prefix+"context"; glyph: "text"; title: win.ui("不读取光标前的文字") }
                Divider {}
                SwitchRow { name: restrictions.prefix+"learn"; glyph: "history"; title: win.ui("不记录或使用选词习惯") }
                Divider {}
                SwitchRow { name: restrictions.prefix+"phrases"; title: win.ui("不使用个人短语") }
                Divider {}
                SwitchRow { name: restrictions.prefix+"interests"; title: win.ui("不使用兴趣词库") }
                Divider { visible: personalLimit.visible }
                SwitchRow {
                    id: personalLimit; name: restrictions.prefix+"wordPack"; title: win.ui("不使用个人词库")
                    visible: restrictions.code==="pinyin"
                }
                Divider {}
                SwitchRow { name: restrictions.prefix+"emoji"; title: win.ui("不推荐表情") }
                Divider {}
                SwitchRow { name: restrictions.prefix+"symbols"; title: win.ui("不推荐符号") }
            }
        }
        Column {
            width: parent.width
            visible: win.predictionMode < 0
            RowLayout {
                width: parent.width
                Title { text: win.ui("个性化预测"); Layout.fillWidth: true }
                NavAction {
                    objectName: "historyShortcut"
                    text: win.ui("选词记录与训练"); subtle: true; Layout.topMargin: 12
                    onClicked: win.navigate(6, true)
                }
            }
            Group {
                SwitchRow {
                    name: "learn"; glyph: "history"; title: win.ui("用选词记录优化预测")
                    description: win.ui("启用后仅在本机保存输入方式、编码、选词、改选标记、次数和时间。关闭后停止记录和使用，可在「短语与记录」删除已有数据。")
                    available: !win.settings.privateMode
                }
                Divider { visible: Boolean(win.settings.learn) }
                SwitchRow {
                    objectName: "historyVariants"
                    name: "adaptive"; glyph: "spark"; title: win.ui("跨拼法与前缀匹配")
                    description: win.ui("用 jiagou 选过「加购」后，输入 jg 或 jiag 也能找到。关闭后只匹配相同输入码。")
                    visible: Boolean(win.settings.learn); available: !win.settings.privateMode
                }
                Divider { visible: Boolean(win.settings.learn) }
                Setting {
                    visible: Boolean(win.settings.learn)
                    glyph: "history"; title: win.ui("近期选择优先")
                    description: win.ui("时间范围以外的选词按使用次数和时间衰减")
                    Picker {
                        width: 130; enabled: !win.settings.privateMode
                        model: [win.ui("仅频率"), win.ui("1 小时"), win.ui("6 小时"), win.ui("24 小时"), win.ui("7 天")]
                        currentIndex: [0,1,6,24,168].indexOf(win.settings.suggestHours)
                        onActivated: i=>appModel.setOption("suggestHours",[0,1,6,24,168][i])
                    }
                }
            }
            Title { text: win.ui("候选与上下文") }
            Group {
                SwitchRow { glyph: "text"; name: "context"; title: win.ui("使用光标前的文字"); available: !win.settings.privateMode; description: win.ui("仅在本机使用当前编辑框的上文") }
                Divider {}
                SwitchRow { name: "chat"; title: win.ui("中文对话预测"); description: win.ui("用随包模型补全口语、简拼和接续短句") }
                Divider {}
                SwitchRow { name: "english"; title: win.ui("中文输入时推荐英语"); description: win.ui("全键拼音下显示匹配的英文词") }
                Divider {}
                SwitchRow { glyph: "spark"; name: "emoji"; title: win.ui("表情候选"); description: win.ui("输入 zhu 或 pig 时穿插少量相关表情") }
                Divider {}
                SwitchRow { name: "symbols"; title: win.ui("符号候选"); description: win.ui("输入 jia、dengyu 等读音，直接选择 +、= 等符号") }
                Divider {}
                Setting {
                    glyph: "keyboard"; title: win.ui("每页候选数")
                    IconAction { text: win.ui("减少"); glyph: "minus"; enabled: win.settings.pageSize>3; onClicked: appModel.setOption("pageSize",win.settings.pageSize-1) }
                    Copy { text: win.settings.pageSize + win.ui(" 个"); height: 36; width: 48; horizontalAlignment: Text.AlignHCenter }
                    IconAction { text: win.ui("增加"); glyph: "plus"; enabled: win.settings.pageSize<9; onClicked: appModel.setOption("pageSize",win.settings.pageSize+1) }
                }
            }
            Title { text: win.ui("个性化") }
            Group {
                SwitchRow { name: "interests"; glyph: "book"; title: win.ui("启用兴趣词库"); description: win.ui("可在资源页分别启停词库"); available: !win.settings.privateMode }
                Divider {}
                SwitchRow { name: "phrases"; glyph: "edit"; title: win.ui("使用个人短语"); available: !win.settings.privateMode }
            }
        }
    }

    component Picker: ComboBox {
        id: pick
        implicitHeight: 40
        font: win.font
        opacity: enabled ? 1 : .55
        palette.window: win.surface
        palette.windowText: win.ink
        palette.text: win.ink
        palette.buttonText: win.ink
        palette.button: win.surface
        palette.base: win.surface
        palette.highlight: win.tint
        palette.highlightedText: win.accentInk
        // Basic's default arrow can keep the system palette when the app
        // switches independently to dark mode.
        indicator: Glyph {
            name: "next"
            width: 18; height: 18
            x: pick.mirrored ? 9 : pick.width - width - 9
            y: (pick.height - height) / 2
            rotation: pick.popup.visible ? -90 : 90
            ink: pick.visualFocus || pick.popup.visible ? win.accentInk : win.muted
        }
        background: Rectangle {
            radius: 10; color: pick.hovered ? win.control : win.surface
            border.width: pick.visualFocus ? 2 : 1
            border.color: pick.visualFocus ? win.accentInk : win.outline
        }
    }

    component Pager: Row {
        id: pager
        property int page: 0
        required property int total
        property int length: 8
        readonly property int count: Math.max(1, Math.ceil(total/length))
        readonly property int start: page*length
        onTotalChanged: if (page>=count) page=0
        visible: total>length
        height: visible ? 40 : 0
        spacing: 6
        IconAction { glyph: "arrow"; text: win.ui("上一页"); rotation: 180; enabled: pager.page>0; onClicked: pager.page-- }
        Copy { text: (pager.page+1)+" / "+pager.count; height: 36; font.pixelSize: 14; color: win.muted }
        IconAction { glyph: "arrow"; text: win.ui("下一页"); enabled: pager.page+1<pager.count; onClicked: pager.page++ }
    }

    Dialog {
        id: glossary
        header: null
        property var entries: []
        property string copied: ""
        function showPack(key, name) {
            title = name
            entries = win.library.terms(key)
            termSearch.text = ""
            termKind.currentIndex = 0
            copied = ""
            open()
        }
        anchors.centerIn: parent
        width: Math.min(win.width-80,650)
        height: Math.min(win.height-64,610)
        modal: true
        padding: 24
        onOpened: termSearch.forceActiveFocus()
        onClosed: entries = []
        background: Rectangle { radius: 16; color: win.surface; border.width: 1; border.color: win.outline }
        contentItem: ColumnLayout {
            spacing: 12
            RowLayout {
                Layout.fillWidth: true
                Copy { text: glossary.title; Layout.fillWidth: true; font.pixelSize: 20; font.bold: true }
                NavAction { text: win.ui("关闭"); onClicked: glossary.close() }
            }
            RowLayout {
                Layout.fillWidth: true
                Field {
                    id: termSearch; Layout.fillWidth: true; maximumLength: 80
                    placeholderText: win.ui("搜索词条、读音或释义")
                }
                Picker { id: termKind; Layout.preferredWidth: 130; model: [win.ui("全部类型"),win.ui("词语"),win.ui("短语"),win.ui("特殊写法")] }
            }
            ListView {
                id: termList
                Layout.fillWidth: true; Layout.fillHeight: true
                clip: true; spacing: 4
                boundsBehavior: Flickable.StopAtBounds
                ScrollBar.vertical: ScrollBar {}
                model: {
                    const q = termSearch.text.trim().toLowerCase()
                    const type = ["","word","phrase","form"][termKind.currentIndex]
                    return glossary.entries.filter(row => (!type || type === row[0]) &&
                        (!q || row.slice(1).join(" ").toLowerCase().includes(q) ||
                        row[2].replace(/\s+/g,"").toLowerCase().includes(q)))
                }
                onModelChanged: positionViewAtBeginning()
                delegate: Rectangle {
                    id: term
                    required property var modelData
                    width: ListView.view.width-10; height: termRow.implicitHeight; radius: 12; color: win.paper
                    RowLayout {
                        id: termRow
                        width: parent.width; spacing: 12
                        Column {
                            Layout.fillWidth: true; Layout.leftMargin: 16; topPadding: 14; bottomPadding: 14; spacing: 3
                            Copy { text: term.modelData[1]; width: parent.width; wrapMode: Text.Wrap; elide: Text.ElideNone; font.weight: Font.Medium }
                            Note {
                                color: win.accentInk
                                text: [term.modelData[0]==="word" ? win.ui("词语") : term.modelData[0]==="phrase" ? win.ui("短语") : win.ui("特殊写法"),
                                       term.modelData[2]].filter(Boolean).join("   ")
                            }
                            Note { text: term.modelData[3]; visible: text.length>0 }
                        }
                        NavAction {
                            Layout.rightMargin: 14; text: win.ui("复制")
                            onClicked: {
                                win.library.copy(term.modelData[1])
                                glossary.copied = win.ui("已复制「")+term.modelData[1]+"」"
                                copiedTimer.restart()
                            }
                        }
                    }
                }
                Note {
                    anchors.centerIn: parent; horizontalAlignment: Text.AlignHCenter; visible: !termList.count
                    text: glossary.entries.length ? win.ui("没有匹配的词条，请更换搜索词或类型。") : win.ui("暂时无法读取词库，请重新下载。")
                }
            }
            Copy {
                Layout.fillWidth: true; color: win.muted; font.pixelSize: 13
                text: glossary.copied || win.ui("匹配 ")+termList.count+" / "+glossary.entries.length+win.ui(" 条")
            }
            Timer { id: copiedTimer; interval: 2200; onTriggered: glossary.copied = "" }
        }
    }

    component ResourcePage: Column {
        id: resource
        width: parent.width; spacing: 12
        readonly property bool languages: win.packView==="languages"
        readonly property var items: {
            const revision=win.library.revision
            return visible ? win.library.rows(win.packView) : []
        }
        readonly property var english: {
            const revision=win.library.revision
            return visible ? win.library.english() : []
        }
        readonly property var categories: {
            const names = [win.ui("全部分类")]
            for (const row of items) if (!names.includes(row[3])) names.push(row[3])
            return names
        }
        readonly property var results: {
            const q=search.text.toLowerCase().trim()
            const tag=filterLanguage.currentIndex>0 ? ["","zh","en","ja","ko","es","fr","de","pt","ru"][filterLanguage.currentIndex] : ""
            return items.filter(row => {
                if (scope.currentIndex===1 && !Number(row[8])) return false
                if (scope.currentIndex===2 && !(Number(row[8]) && Number(row[7])>Number(row[8]) && Number(row[11]))) return false
                if (!languages && ((category.currentIndex>0 && row[3]!==category.currentText) || (tag && row[1].split("-")[0]!==tag))) return false
                return !q || (languages && q.length===2 ? row[0]===q : row.slice(0,5).join(" ").toLowerCase().includes(q))
            })
        }
        function resetFilter() {
            search.text=win.packFilter
            scope.currentIndex=0
            filterLanguage.currentIndex=0
            category.currentIndex=0
            pager.page=0
        }
        onVisibleChanged: if (visible) resetFilter()
        Group {
            Setting {
                glyph: "device"; title: win.ui("资源频道")
                description: win.ui("中英文离线可用。其他语言选中后再下载。")
                Segments { option: "beta"; items: [win.ui("稳定"), win.ui("测试")]; enabled: !win.library.busy }
            }
            Divider {}
            Setting {
                glyph: "text"; title: win.ui("英文模型与词库")
                description: win.ui("当前 v")+(resource.english[0]||"1") + (Number(resource.english[0])>1 ? win.ui(" · 已更新") : win.ui(" · 随应用提供")) + (Number(resource.english[3]) ? win.ui(" · 更新损坏，已回退") : "")
                NavAction { text: win.ui("恢复内置"); visible: Number(resource.english[0])>1 || Boolean(Number(resource.english[3])); subtle: true; enabled: !win.library.busy
                    onClicked: win.confirm(win.ui("恢复内置英文资源？"),win.ui("将删除已下载的英文更新。仍可再次下载安装。"),()=>win.library.edit("english.restore","","","")) }
                NavAction { text: win.ui("检查"); enabled: !win.library.busy; onClicked: win.library.update("english","",false) }
                NavAction { text: win.ui("更新"); enabled: !win.library.busy; onClicked: win.library.update("english","",true) }
            }
        }
        Note {
            visible: text!==""
            leftPadding: 6; color: win.accentInk
            text: win.ui(win.library.status)
        }
        RowLayout {
            width: parent.width
            Tabs {
                items: [win.ui("语言包"), win.ui("兴趣词库")]
                current: resource.languages ? 0 : 1
                locked: win.library.busy
                onPicked: index => { win.packView=index ? "interests" : "languages"; win.packFilter=""; resource.resetFilter() }
            }
            Item { Layout.fillWidth: true }
            NavAction {
                text: win.library.busy ? win.ui("处理中…") : resource.items.length ? win.ui("检查更新") : win.ui("获取目录")
                glyph: "refresh"; enabled: !win.library.busy
                onClicked: win.library.update(win.packView,"",false)
            }
        }
        RowLayout {
            width: parent.width
            Field {
                id: search; Layout.fillWidth: true; maximumLength: 60
                placeholderText: resource.languages ? win.ui("查找语言") : win.ui("搜索主题、词库或示例词")
                onTextChanged: pager.page=0
            }
            Picker {
                id: scope; Layout.preferredWidth: 130; model: [win.ui("全部资源"),win.ui("已下载"),win.ui("可更新")]
                onActivated: pager.page=0
            }
        }
        RowLayout {
            visible: !resource.languages && resource.items.length>0
            width: parent.width
            Picker { id: filterLanguage; model: [win.ui("全部语言"),win.ui("中文"),win.ui("英语"),win.ui("日语"),win.ui("韩语"),win.ui("西班牙语"),win.ui("法语"),win.ui("德语"),win.ui("葡萄牙语"),win.ui("俄语")]; Layout.preferredWidth: 145; onActivated: pager.page=0 }
            Picker { id: category; model: resource.categories; Layout.fillWidth: true; onActivated: pager.page=0 }
        }
        RowLayout {
            visible: resource.items.length>0
            width: parent.width
            Copy { Layout.fillWidth: true; text: win.ui("共 ")+resource.results.length+win.ui(" 项"); color: win.muted; font.pixelSize: 14; leftPadding: 6 }
            Pager { id: pager; length: 6; total: resource.results.length }
        }
        Note {
            leftPadding: 6; visible: !resource.results.length
            text: resource.items.length ? win.ui("没有匹配结果，请调整搜索词或筛选条件。") : win.library.busy ? win.ui("正在连接资源服务…") :
                win.ui("点「获取目录」查看本频道提供的资源。只有选中的项目才会下载，下载后可随时停用或移除。")
        }
        Group {
            Repeater {
                model: resource.results.slice(pager.start, pager.start+pager.length)
                delegate: Column {
                    id: pack
                    required property var modelData
                    required property int index
                    readonly property string key: modelData[0]
                    readonly property int version: Number(modelData[8])
                    readonly property bool installed: version>0
                    readonly property bool enabledHere: Boolean(Number(modelData[9]))
                    readonly property bool available: Boolean(Number(modelData[11]))
                    readonly property bool newer: available && Number(modelData[7])>version
                    width: parent.width
                    Divider { visible: pack.index>0 }
                    RowLayout {
                        anchors.horizontalCenter: parent.horizontalCenter; width: parent.width-36
                        height: Math.max(70, packCaption.height+20)
                        Column {
                            id: packCaption; Layout.fillWidth: true; spacing: 3
                            Copy { text: pack.modelData[2]; font.weight: Font.Medium; width: parent.width }
                            Note {
                                text: (resource.languages ? pack.modelData[4] : pack.modelData[1]+" · "+pack.modelData[3]+" · "+pack.modelData[6]+win.ui(" 词"))+
                                    "   "+(pack.installed ? "v"+pack.version : Math.ceil(Number(pack.modelData[5])/1024)+" KB")+
                                    (pack.installed && pack.newer ? " → v"+pack.modelData[7] : "")
                            }
                        }
                        NavAction {
                            text: win.ui("词条")
                            visible: !resource.languages && pack.installed
                            onClicked: glossary.showPack(pack.key,pack.modelData[2])
                        }
                        NavAction {
                            text: !pack.installed ? win.ui("下载") : pack.newer ? win.ui("更新") : win.ui("重装")
                            visible: !pack.installed || pack.newer
                            enabled: pack.available && !win.library.busy
                            onClicked: win.library.update(win.packView,pack.key,true)
                        }
                        Toggle {
                            visible: resource.languages && pack.installed
                            text: win.ui("启用")+pack.modelData[2]; option: "enable."+pack.key
                            enabled: !win.library.busy
                        }
                        NavAction {
                            visible: !resource.languages && pack.installed; text: pack.enabledHere ? win.ui("停用") : win.ui("启用")
                            enabled: !win.library.busy
                            onClicked: win.library.edit(pack.enabledHere?"packs.disable":"packs.enable",win.packView,pack.key,"")
                        }
                        IconAction {
                            visible: pack.installed; text: win.ui("删除"); glyph: "delete"
                            enabled: !win.library.busy
                            onClicked: {
                                const key=pack.key, kind=win.packView
                                win.confirm(win.ui("删除下载的资源？"),win.ui("将从本机移除「")+pack.modelData[2]+win.ui("」，个人短语和记录会保留。"),()=>win.library.edit("packs.delete",kind,key,""))
                            }
                        }
                    }
                    Note { visible: !resource.languages; x: 18; width: parent.width-36; bottomPadding: 14; text: pack.modelData[4]; maximumLineCount: 3; elide: Text.ElideRight }
                }
            }
        }
    }

    component PersonalPage: Column {
        id: personal
        width: parent.width; spacing: 12
        property bool history: false
        property bool vocabulary: false
        readonly property string table: vocabulary?"words":history?"history":"phrases"
        readonly property var info: {
            const rev=win.library.revision
            return visible && vocabulary ? win.library.personalWords() : []
        }
        readonly property bool loaded: info.length===4
        readonly property bool learning: Boolean(win.settings.learn) && !win.settings.privateMode
        readonly property var training: {
            const rev=win.library.revision
            return visible && history ? win.library.rows("training")[0] || [] : []
        }
        readonly property string trained: training.length===3 ?
            win.ui("已训练")+"  "+training[1]+" / "+training[0]+(Number(training[2]) ?
                "    ·    "+win.ui("上次训练")+"  "+Qt.formatDateTime(new Date(Number(training[2])*1000),"yyyy-MM-dd HH:mm") : "") :
            win.ui("请检查选词记录、学习开关和文件权限。")
        readonly property var entries: {
            const rev=win.library.revision
            return visible && !vocabulary ? win.library.rows(table) : []
        }
        readonly property var matches: entries.filter(r=>r.slice(0,3).join(" ").toLowerCase().includes(filter.text.toLowerCase().trim()) &&
            (pick.currentIndex===0||r[0]===win.methods[win.order[pick.currentIndex-1]][0]))
        function chooseFile(writing) {
            files.exporting=writing
            files.open()
        }
        function add() {
            const i=win.order[language.currentIndex]
            const raw=code.text.trim()
            if (win.library.edit("phrases.add",win.methods[i][0],i===0||i===2?raw.toLowerCase():raw,word.text.trim())) {
                win.flash(win.ui("已保存个人短语"))
                code.clear(); word.clear(); code.forceActiveFocus()
            }
        }
        function change(showHistory, showWords=false) {
            history=showHistory
            vocabulary=showWords
            filter.text=""
            pick.currentIndex=0
            pages.page=0
            win.library.reload()
        }
        FileDialog {
            id: files
            property bool exporting: false
            title: (exporting?win.ui("导出"):win.ui("导入"))+(personal.vocabulary?win.ui("个人词库"):personal.history?win.ui("选词记录"):win.ui("个人短语"))
            fileMode: exporting ? FileDialog.SaveFile : FileDialog.OpenFile
            defaultSuffix: "tsv"
            nameFilters: [win.ui("UTF-8 表格 (*.tsv *.txt)"), win.ui("所有文件 (*)")]
            onAccepted: {
                const path=selectedFile
                if (personal.vocabulary && !exporting) {
                    const preview=win.library.previewWords(path)
                    if (preview.length!==4) return
                    win.confirm(win.ui("导入个人词库 v")+preview[0]+"？",
                            preview[1]+win.ui(" 个词条，例如 ")+preview[2]+win.ui("。\n\n此操作会替换已导入的个人词库，保留内置词库和选词记录。请只导入可信文件。校验值 ")+preview[3].slice(0,12)+"…",
                            ()=>win.library.transfer("words",false,path,preview.join("\t")))
                } else win.library.transfer(personal.table, exporting, path, "")
            }
        }
        RowLayout {
            width: parent.width
            Tabs {
                items: [win.ui("个人短语"), win.ui("选词记录"), win.ui("个人词库")]
                current: personal.vocabulary ? 2 : personal.history ? 1 : 0
                onPicked: index => personal.change(index === 1, index === 2)
            }
            Item { Layout.fillWidth: true }
            NavAction { text: win.ui("导入"); onClicked: personal.chooseFile(false) }
            NavAction { text: win.ui("导出"); enabled: personal.vocabulary ? personal.loaded : personal.entries.length>0; onClicked: personal.chooseFile(true) }
        }
        Column {
            visible: personal.vocabulary
            width: parent.width; spacing: 12
            Note { text: win.ui("可导入与 Android 通用的 PreludeWords1 文件。支持全拼和简拼。最多 5,000 词、512 KB。") }
            Group {
                Setting {
                    glyph: "book"
                    title: personal.loaded ? win.ui("个人词库 v")+personal.info[0]+" · "+personal.info[1]+win.ui(" 词") :
                        personal.info.length ? win.ui("词库文件损坏") : win.ui("还没有导入词库")
                    description: personal.loaded ? personal.info[2] : personal.info.length ?
                        win.ui("请移除损坏的副本并重新导入。") : win.ui("点「导入」选择文件，确认后才会保存本机副本。")
                    NavAction { text: win.ui("词条"); visible: personal.loaded; onClicked: glossary.showPack("",win.ui("个人词库")) }
                    IconAction {
                        glyph: "delete"; text: win.ui("移除个人词库"); visible: personal.info.length>0
                        onClicked: win.confirm(win.ui("移除个人词库？"),win.ui("原始文件、个人短语和记录会保留。"),
                            ()=>win.library.edit("words.clear","","",""))
                    }
                }
                Divider { visible: personal.loaded }
                SwitchRow { visible: personal.loaded; title: win.ui("参与拼音预测"); name: "wordPack"; glyph: "keyboard"; available: personal.loaded && !win.settings.privateMode; description: win.ui("停用会保留已导入的词条，隐私模式下暂停使用。") }
            }
            Note { visible: personal.loaded; text: win.ui("再次导入更高版本即可更新。导出会保留完整词条、读音和权重。") }
        }
        Column {
            visible: !personal.vocabulary
            width: parent.width; spacing: 12
            Note {
                text: personal.history ? win.ui("只保存已确认的简码和选词，不保存整段对话。试打区不记录。导出的 TSV 是明文，请妥善保管。") :
                    win.ui("按输入方式保存简码和短语。UTF-8 表格每行依次为输入方式、简码、短语，列间用制表符隔开。两列时按全键拼音导入。")
            }
            Group {
                visible: personal.history
                Setting {
                    glyph: "history"; title: win.ui("用选词记录优化预测")
                    description: win.ui("只在本机按输入方式调序，最多保留 2048 条")
                    NavAction { text: win.ui("预测引擎"); subtle: true; onClicked: win.navigate(4) }
                    Toggle { text: win.ui("用选词记录优化预测"); option: "learn"; enabled: !win.settings.privateMode }
                }
                Divider { visible: Boolean(win.settings.learn) }
                SwitchRow {
                    objectName: "reviewOnly"
                    visible: Boolean(win.settings.learn)
                    name: "reviewOnly"; glyph: "shield"; title: win.ui("仅使用已训练的记录")
                    description: win.ui("新选词仍会记录，加入训练并完成训练后才影响排序。")
                    available: personal.learning
                }
                Divider { visible: Boolean(win.settings.learn) }
                Setting {
                    visible: Boolean(win.settings.learn)
                    glyph: "history"; title: win.ui("自动训练")
                    description: win.ui("周期到期后，下次确认选词时更新。")
                    Picker {
                        objectName: "trainDays"
                        width: 130; enabled: personal.learning
                        model: [win.ui("仅手动"), win.ui("1 天"), win.ui("7 天"), win.ui("30 天")]
                        currentIndex: [0,1,7,30].indexOf(win.settings.trainDays)
                        onActivated: i=>appModel.setOption("trainDays",[0,1,7,30][i])
                    }
                }
            }
            Group {
                visible: personal.history && (Boolean(win.settings.learn) || Number(personal.training[0])>0 || !personal.training.length)
                Setting {
                    glyph: "spark"; title: win.ui("个人预测模型")
                    description: personal.trained
                    NavAction {
                        objectName: "resetTraining"
                        text: win.ui("重置训练"); subtle: true
                        visible: Number(personal.training[0])>0 || !personal.training.length
                        onClicked: win.confirm(win.ui("重置训练"),win.ui("清除训练授权和权重，保留选词记录？"),()=>win.library.edit("history.reset","","",""))
                    }
                    NavAction {
                        objectName: "trainNow"
                        text: win.ui("立即训练"); filled: true
                        enabled: personal.learning && Number(personal.training[0])>0
                        onClicked: { if (win.library.edit("history.train","","","")) win.flash(win.ui("已更新个人预测模型")) }
                    }
                }
            }
            Note {
                visible: personal.history && Boolean(win.settings.learn)
                text: win.ui("只在本机训练已勾选的记录。移出训练后，相关权重立即失效。")
            }
            Rectangle {
                visible: !personal.history
                width: parent.width; radius: 14; color: win.surface; height: form.height+32
                border.width: 1; border.color: win.outline
                Column {
                    id: form; x: 16; y: 16; width: parent.width-32; spacing: 10
                    RowLayout {
                        width: parent.width
                        Picker { id: language; model: win.order.map(i=>win.methods[i][1]); Layout.preferredWidth: 150; onActivated: code.clear() }
                        Field {
                            id: code; Layout.fillWidth: true; maximumLength: 64
                            placeholderText: win.ui("简码，如 ") + (win.methods[win.order[language.currentIndex]||0][2])
                            inputMethodHints: Qt.ImhLatinOnly|Qt.ImhNoPredictiveText
                            onAccepted: word.forceActiveFocus()
                        }
                    }
                    RowLayout {
                        width: parent.width
                        Field { id: word; Layout.fillWidth: true; maximumLength: 128; placeholderText: win.ui("要上屏的短语"); onAccepted: personal.add() }
                        NavAction { text:win.ui("添加"); glyph:"plus"; enabled: code.text.trim().length && word.text.trim().length; filled:true; onClicked: personal.add() }
                    }
                }
            }
            RowLayout {
                width: parent.width
                Field { id: filter; Layout.fillWidth: true; placeholderText:win.ui("搜索简码和文字"); onTextChanged: pages.page=0 }
                Picker { id: pick; model: [win.ui("全部输入方式")].concat(win.order.map(i=>win.methods[i][1])); Layout.preferredWidth: 158; onActivated: pages.page=0 }
                IconAction { glyph: "refresh"; text: win.ui("刷新"); onClicked: win.library.reload() }
            }
            RowLayout {
                width: parent.width
                Copy { Layout.fillWidth:true; text: personal.matches.length+win.ui(" 条"); color: win.muted; leftPadding:6; font.pixelSize: 14 }
                Pager { id:pages; total: personal.matches.length }
                NavAction {
                    text:win.ui("清空记录"); subtle:true; visible: personal.history && personal.entries.length>0
                    onClicked: win.confirm(win.ui("清空所有输入方式的记录？"),win.ui("会永久删除本机的选词次数和时间，个人短语保持不变。"),()=>win.library.edit("history.clear","","",""))
                }
            }
            Note { visible: personal.matches.length===0; topPadding: 10; text: personal.entries.length ? win.ui("没有找到符合条件的条目。") :
                personal.history ? win.ui("暂无记录。开启学习后，在应用中选择候选词并上屏，记录将显示在这里。") : win.ui("还没有个人短语。可以试试输入 wx，添加「闻弦输入法」。") }
            Group {
                Repeater {
                    model: personal.matches.slice(pages.start, pages.start+pages.length)
                    delegate: Column {
                        id: entry; required property int index; required property var modelData
                        width: parent.width
                        Divider { visible: entry.index>0 }
                        Setting {
                            title: entry.modelData[2]; glyph:personal.history?"history":"text"
                            description: win.methodName(entry.modelData[0])+"   ·   "+entry.modelData[1]+(personal.history&&entry.modelData.length>=5 ?
                                "   ·   "+entry.modelData[3]+win.ui(" 次   ·   ")+Qt.formatDateTime(new Date(Number(entry.modelData[4])*1000),"yyyy-MM-dd HH:mm")+
                                (entry.modelData[5]==="2" ? "   ·   "+win.ui("已训练") : entry.modelData[5]==="1" ? "   ·   "+win.ui("待训练") : ""):"")
                            NavAction {
                                objectName: "reviewEntry"+entry.index
                                readonly property bool approved: Number(entry.modelData[5])>0
                                visible: personal.history && (Boolean(win.settings.learn) || approved)
                                enabled: approved || (personal.learning && !win.settings["skip."+entry.modelData[0]+".learn"])
                                text: approved ? "✓  "+win.ui("移出训练") : win.ui("加入训练")
                                Accessible.role: Accessible.CheckBox
                                Accessible.checked: approved
                                onClicked: {
                                    const r=entry.modelData
                                    win.library.edit(approved ? "history.revoke" : "history.approve",r[0],r[1],r[2])
                                }
                            }
                            IconAction {
                                glyph: "delete"; text: win.ui("删除这条记录")
                                onClicked: {
                                    const r=entry.modelData, op=personal.table+".remove"
                                    win.confirm(win.ui("删除这一项？"),win.methodName(r[0])+" · "+r[1]+" → "+r[2],()=>win.library.edit(op,r[0],r[1],r[2]))
                                }
                            }
                        }
                    }
                }
            }
            Title { visible: !personal.history && appModel.shortcuts.length>0; text: win.ui("旧版全键拼音简码") }
            PhrasesPage { visible: !personal.history && appModel.shortcuts.length>0 }
        }
    }
    component ToolsPage: Column {
        id: tools
        width: parent.width
        Title { text: win.ui("随打随用") }
        Group {
            SwitchRow { name:"tools"; glyph: "spark"; title: win.ui("拼音扩展与表情面板"); description: win.ui("全键拼音下以 v 计算或查金额，以 u 拆字。按 Ctrl + Shift + ; 查看表情。") }
            Divider {}
            SwitchRow { name:"readings"; glyph: "text"; title: win.ui("生僻字读音"); description: win.ui("在手写、拆字和码位查询结果旁显示拼音") }
            Divider {}
            SwitchRow { name:"clock"; glyph:"history"; title:win.ui("本地日期与时间"); description: win.ui("输入 riqi、shijian 或 xingqi 查看候选") }
            Divider {}
            SwitchRow { name:"punctuation"; title:win.ui("默认使用中文标点"); description: win.ui("输入时可按 Ctrl + . 临时切换") }
        }
        Title { text:win.ui("剪贴板") }
        Group {
            SwitchRow { name:"clipboard"; glyph: "shield"; title:win.ui("按需读取剪贴板"); description: win.ui("只在按 Ctrl + Shift + F11 时显示，按 Esc 取消。隐私和密码输入时不读取。"); available: !win.settings.privateMode }
            Divider {}
            SwitchRow { name:"otp"; glyph:"text"; title:win.ui("从已复制的消息中提取验证码"); description:win.ui("识别出唯一验证码时将它列为首选，同时保留完整原文"); available: win.settings.clipboard && !win.settings.privateMode }
        }
        Title { text:win.ui("点选复制 · 表情和符号") }
        RowLayout {
            width: parent.width
            Picker { id: category; Layout.preferredWidth:154; model:[win.ui("表情"),win.ui("人物"),win.ui("情感与爱心"),win.ui("动物与自然"),win.ui("食物与饮料"),win.ui("旅行与地点"),win.ui("活动"),win.ui("物品"),win.ui("符号"),win.ui("旗帜"),win.ui("颜文字"),win.ui("常用符号")]; onActivated: {query.clear();pager.page=0} }
            Field { id:query; Layout.fillWidth:true; placeholderText:win.ui("搜索，例如 zhu、pig、开心"); onTextChanged: pager.page=0 }
        }
        readonly property var values: visible?appModel.trial.expressions(query.text|| (category.currentIndex===10?"ywz":category.currentIndex===11?"fh":"emoji"+(category.currentIndex+1))):[]
        Pager { id:pager; total:tools.values.length; length:48; anchors.right:parent.right }
        Flow {
            width: parent.width; spacing: 5
            Repeater {
                model: tools.values.slice(pager.start,pager.start+pager.length)
                delegate: AbstractButton {
                    id: literal; required property string modelData
                    width: Math.max(48,label.implicitWidth+18); height: 45; hoverEnabled: true; text:modelData
                    onClicked: win.library.copy(modelData)
                    background: Rectangle { radius:10; color: literal.hovered||literal.visualFocus ? win.tint : win.surface; border.width: 1; border.color: win.outline }
                    contentItem: Copy { id:label; font.pixelSize: literal.modelData.length>6?15:22; text:literal.text; horizontalAlignment:Text.AlignHCenter }
                }
            }
        }
        Note { text:win.ui("没有匹配的表情或符号"); visible:!tools.values.length; topPadding:12 }
    }

    component InkPage: Column {
        id: pad
        width: parent.width
        spacing: 16
        property int generation: 0
        property var strokes: []
        property var candidates: []
        property string output: ""
        property string feedback: win.ui("写完一笔，稍停即可查看候选")
        onVisibleChanged: if (!visible) { output=""; clearInk() }

        function invalidate() {
            generation++
            delay.stop()
            candidates = []
        }
        function clearInk() {
            invalidate()
            strokes=[]
            feedback=win.ui("写完一笔，稍停即可查看候选")
            board.requestPaint()
        }
        function undo() {
            if (!strokes.length) return
            invalidate()
            let p=strokes.length-3
            while (p>0 && !strokes[p+2]) p-=3
            strokes=strokes.slice(0,p)
            board.requestPaint()
            if (p) delay.restart()
            else clearInk()
        }
        function add(x,y,first) {
            if (strokes.length>=8192*3) return
            const px=Math.max(0,Math.min(x,board.width))*512/board.width
            const py=Math.max(0,Math.min(y,board.height))*512/board.height
            const n=strokes.length
            if (!first && (!n || Math.hypot(px-strokes[n-3],py-strokes[n-2])<1)) return
            strokes.push(px,py,first?1:0)
            board.requestPaint()
        }
        Timer {
            id: delay; interval: 130
            onTriggered: if (pad.strokes.length) {
                pad.feedback=win.ui("正在识别…")
                appModel.trial.recognize(pad.generation,pad.strokes)
            }
        }
        Connections {
            target: appModel.trial
            function onHandwritten(generation,items) {
                if (generation!==pad.generation) return
                pad.candidates=items
                if (!items.length) pad.feedback=win.ui("识别失败，请检查手写资源或重写")
            }
        }
        Note { text: win.ui("在米字格里写一个字，点选候选后可以接着写。识别在本机完成，离开此页时清空。"); wrapMode:Text.Wrap }
        RowLayout {
            width: parent.width
            spacing:16
            Rectangle {
                id: paper
                Layout.preferredWidth: Math.min(342,Math.floor(pad.width*.48),Math.floor(win.height*.49))
                Layout.preferredHeight: Layout.preferredWidth
                radius: 18; color: win.surface; border.color: win.outline
                Canvas {
                    id: board
                    anchors.fill: parent; anchors.margins: 8
                    property color rule: win.outline
                    property color pen: win.ink
                    onRuleChanged: requestPaint()
                    onPenChanged: requestPaint()
                    onPaint: {
                        const c=getContext("2d")
                        c.reset()
                        c.clearRect(0,0,width,height)
                        c.strokeStyle=rule; c.lineWidth=1
                        c.setLineDash([5,5])
                        c.beginPath()
                        c.moveTo(0,height/2); c.lineTo(width,height/2)
                        c.moveTo(width/2,0); c.lineTo(width/2,height)
                        c.moveTo(5,5); c.lineTo(width-5,height-5)
                        c.moveTo(width-5,5); c.lineTo(5,height-5)
                        c.stroke()
                        c.setLineDash([])
                        c.lineWidth=Math.max(3,width/66)
                        c.lineJoin="round"; c.lineCap="round"
                        c.strokeStyle=pen
                        c.beginPath()
                        for (let i=0;i<pad.strokes.length;i+=3) {
                            const x=pad.strokes[i]*width/512, y=pad.strokes[i+1]*height/512
                            if (pad.strokes[i+2]) { c.moveTo(x,y); c.lineTo(x+.01,y) }
                            else c.lineTo(x,y)
                        }
                        c.stroke()
                    }
                    MouseArea {
                        anchors.fill: parent
                        cursorShape: Qt.CrossCursor
                        preventStealing:true
                        onPressed: event => { pad.invalidate(); pad.feedback=win.ui("松开查看候选"); pad.add(event.x,event.y,true) }
                        onPositionChanged: event => { if (pressed) pad.add(event.x,event.y,false) }
                        onReleased: event => { pad.add(event.x,event.y,false); delay.restart() }
                        onCanceled: pad.undo()
                    }
                    Accessible.name: win.ui("手写区")
                }
            }
            Item {
                Layout.fillWidth:true; Layout.fillHeight:true
                Copy {
                    anchors.centerIn: parent; width:parent.width-16; color:win.muted
                    horizontalAlignment:Text.AlignHCenter; text:pad.feedback; wrapMode: Text.Wrap
                    visible: !pad.candidates.length
                }
                Grid {
                    columns:3; spacing:6
                    anchors.fill: parent
                    Repeater {
                        model: pad.candidates
                        delegate: AbstractButton {
                            id: character
                            required property int index
                            required property string modelData
                            text:modelData.split("\t")[0]
                            readonly property string reading: win.settings.readings ? modelData.split("\t")[1]||"" : ""
                            width: Math.floor((parent.width-12)/3)
                            height: Math.floor((parent.height-18)/4)
                            hoverEnabled: true
                            Accessible.name: text+" "+reading
                            ToolTip.visible: hovered && reading!==""
                            ToolTip.text: reading
                            onClicked: { if (pad.output.length>=256) win.flash(win.ui("已满 256 个字，请先复制并清空")); else { pad.output+=text; pad.clearInk() } }
                            background: Rectangle {
                                radius:12; color:character.hovered||character.index===0?win.tint:win.surface
                                border.color:character.visualFocus||character.hovered?win.accent:win.outline
                            }
                            contentItem: Column {
                                Copy {
                                    width:parent.width; height: parent.height-(character.reading?16:0)
                                    horizontalAlignment: Text.AlignHCenter; font.pixelSize: Math.min(27,height*.84)
                                    text: character.text; color: character.index===0 ? win.accentInk : win.ink
                                }
                                Copy {
                                    visible: !!character.reading; text:character.reading
                                    width: parent.width; height:16; font.pixelSize:12; minimumPixelSize:9
                                    horizontalAlignment:Text.AlignHCenter; fontSizeMode:Text.HorizontalFit; color:win.muted
                                }
                            }
                        }
                    }
                }
            }
        }
        RowLayout {
            width: parent.width
            NavAction { text: win.ui("撤一笔"); glyph: "layout_undo"; onClicked: pad.undo() }
            NavAction { text:win.ui("重写"); subtle:true; onClicked:pad.clearInk() }
            Item { Layout.fillWidth:true }
            Copy { text:win.ui("生僻字读音"); color:win.muted; font.pixelSize:14 }
            Toggle { text:win.ui("生僻字读音"); option:"readings" }
        }
        RowLayout {
            width:parent.width
            Field {
                Layout.fillWidth:true; placeholderText:win.ui("选中的字会出现在这里"); readOnly:true
                text:pad.output; onTextChanged: cursorPosition=text.length
            }
            IconAction { glyph:"delete"; text:win.ui("清空已选文字"); enabled:!!pad.output; onClicked:pad.output="" }
            IconAction { glyph:"backspace"; text:win.ui("删一个字"); enabled:!!pad.output; onClicked:pad.output=pad.output.slice(0,-1) }
            NavAction { text:win.ui("复制"); filled:true; enabled:!!pad.output; onClicked:win.library.copy(pad.output) }
        }
    }

    component LessonGroup: Group {
        id: lessons
        required property var samples
        Repeater {
            model: lessons.samples
            delegate: Setting {
                id: lesson
                required property var modelData
                readonly property bool needsTools: modelData[1][0]==="v" || modelData[1][0]==="u"
                glyph:"keyboard"; title:modelData[0]; description:modelData[1] + (modelData[3] ? "  ·  " + modelData[3] : "")
                NavAction {
                    text:win.ui("试一试")
                    onClicked: {
                        const m=lesson.modelData[2]
                        if (!win.settings["enable."+win.methods[m][0]]) {
                            win.navigate(1); win.flash(win.ui("请先启用")+win.methods[m][1]); return
                        }
                        if (lesson.needsTools && !win.settings.tools) {
                            win.navigate(7); win.flash(win.ui("请先启用拼音扩展与表情面板")); return
                        }
                        appModel.trial.clear()
                        win.tryMode(m)
                        for (const c of lesson.modelData[1]) {
                            const k=c.toUpperCase().charCodeAt(0)
                            appModel.trial.key(k,c,0,false,false)
                            appModel.trial.key(k,c,0,true,false)
                        }
                    }
                }
            }
        }
    }

    component GuidePage: Column {
        width: parent.width
        Title { text: win.ui("本次更新") }
        LessonGroup {
            samples: [[win.ui("场景词"),"chanpinluxiantu",0,"产品路线图"],
                      [win.ui("缺省输入"),"cplxt",0,"产品路线图"],
                      [win.ui("分段选词"),"jintianwanshangchishenme",0,"今天 → 晚上 → 吃什么"],
                      [win.ui("符号候选"),"cifang",0,"^"]]
        }
        Title { text: win.ui("常用功能") }
        Group {
            Setting {
                glyph:"edit"; title:win.ui("手写识字与生僻字注音")
                description:win.ui("试试写三个「牛」。点选「犇」后继续写，完成后可一起复制。")
                NavAction { text:win.ui("去手写"); onClicked:win.navigate(9) }
            }
            Divider {}
            Setting {
                glyph:"book"; title:win.ui("九种语言与兴趣词库")
                description:win.ui("中英文可离线使用，其余语言按需下载。下载后可以单独启用。")
                NavAction { text:win.ui("看词库"); onClicked:win.openPacks("interests","") }
            }
            Divider {}
            Setting {
                glyph:"palette"; title:win.ui("键盘外观")
                description:win.ui("选择材质后，还可以单独调整强调色、文字大小和装饰细节。")
                NavAction { text:win.ui("选外观"); onClicked:win.navigate(2) }
            }
            Divider {}
            SwitchRow { name: "announce"; glyph:"about"; title:win.ui("首次打开新版本时显示提示"); description:win.ui("随时可从使用指南再次查看") }
        }
        Title { text:win.ui("点选示例进入试打，空格确认首选") }
        LessonGroup {
            samples: [[win.ui("全键拼音"),"nihao",0],[win.ui("缺省输入"),"jtwsgsm",0],[win.ui("五笔 86"),"wqvb",2],[win.ui("英文补全 · 按 Tab"),"hel",4],
                      [win.ui("算式"),"v12.5*4",0],[win.ui("日期"),"v20240229",0],[win.ui("字形拼接"),"uriyue",0],
                      [win.ui("表情检索"),"vvzhu",0],[win.ui("查字音"),"u+4e0c",0]]
        }
    }

    component SystemPage: Column {
        width: parent.width
        Rectangle {
            width: parent.width; height: systemGroup.height + 42
            radius: 16; color: win.surface
            border.width: 1; border.color: win.outline
            Column {
                id: systemGroup
                x: 22; y: 20; width: parent.width - 44; spacing: 10
                RowLayout {
                    width: parent.width
                    Column {
                        Layout.fillWidth: true; spacing: 4
                        Copy { text: win.serviceTitle; font.pixelSize: 20; font.weight: Font.DemiBold }
                        Copy { text: win.status.platform; color: win.muted; font.pixelSize: 13 }
                    }
                    ServiceButton { visible: win.status.standalone && (win.status.kwin || !win.status.wayland) }
                }
                Note {
                    text: !win.status.standalone ? win.ui("请在 Fcitx 5 或 IBus 的输入法列表中添加「闻弦」。可按 Ctrl + Shift + F10 打开设置。") : win.status.kwin ?
                        (win.status.selected ? (win.status.restorable ?
                            win.ui("KWin 已选择闻弦。恢复时，会切回上次备份的输入法。") :
                            win.ui("可在「系统设置 → 虚拟键盘」中切换输入法。")) :
                            win.ui("启用后，KWin 会切换到闻弦。原输入法的选择会先备份，之后可在这里恢复。")) :
                        win.status.wayland ? win.ui("请在桌面环境的输入法设置里选择「闻弦输入法」。") :
                        win.status.other ? win.ui("当前服务占用了输入接口。请先退出 Fcitx 5，再启动闻弦。") :
                        win.ui("关闭设置窗口后，已启动的输入服务会继续运行。")
                }
                // A real Qt text client. No trial engine or synthetic keys.
                Field {
                    id: systemTest
                    width: parent.width
                    placeholderText: win.ui("在这里测试当前系统输入法")
                    Accessible.name: win.ui("测试当前系统输入法")
                    rightPadding: 48
                    maximumLength: 2048
                    enabled: !win.status.pending
                    onVisibleChanged: if (!visible) clear()
                    IconAction {
                        anchors.right: parent.right; anchors.rightMargin: 6
                        anchors.verticalCenter: parent.verticalCenter
                        glyph: "close"; text: win.ui("清空系统试打")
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
        Title { text: win.ui("常用快捷键") }
        Group {
            Repeater {
                model: [
                    [win.ui("启用或关闭输入法"), win.ui("Ctrl + 空格")],
                    [win.ui("打开闻弦设置"), "Ctrl + Shift + F10"],
                    [win.ui("切换快捷列表中的输入方式"), "Ctrl + Shift + G"],
                    [win.ui("全部输入法"), "Ctrl + Shift + F9"],
                    [win.ui("表情面板"), "Ctrl + Shift + ;"],
                    [win.ui("剪贴板候选（需启用）"), "Ctrl + Shift + F11"],
                    [win.ui("切换英文直通"), "Shift"],
                    [win.ui("切换拼音和五笔"), "Ctrl + Shift + F12"],
                    [win.ui("切换英文预测"), "Ctrl + Shift + E"],
                    [win.ui("接受英文补全"), "Tab"],
                    [win.ui("切换中英文标点"), "Ctrl + ."],
                    [win.ui("候选翻页"), "PgUp / PgDn"]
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
                        color: win.control; radius: 7
                        border.width: 1; border.color: win.outline
                        Copy { id: kbd; anchors.centerIn: parent; text: modelData[1]; font.pixelSize: 13; color: win.ink }
                    }
                }
            }
        }
        Note {
            topPadding: 14; leftPadding: 6
            text: win.ui("这里列出默认按键。系统里修改过的切换键会优先使用。")
        }
    }
    component ServiceButton: NavAction {
        filled: !win.status.active
        enabled: !win.status.pending && (win.status.wayland ?
            win.status.kwin && (!win.status.selected || win.status.restorable) : !win.status.other)
        text: win.status.pending ? win.ui("切换中…") :
            win.status.wayland ? (win.status.selected ? win.ui("恢复原输入法") : win.ui("启用独立版")) :
            (win.status.active ? win.ui("停止服务") : win.ui("启动服务"))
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
            y: 102; spacing: 3
            Repeater {
                model: [0,1,4,5,6,2,7,9,3,8]
                delegate: AbstractButton {
                    id: navigation
                    required property int modelData
                    readonly property int index: modelData
                    width: parent.width; height: Math.min(42,Math.floor((win.height-247)/10))
                    hoverEnabled: true
                    text: win.pages[index]
                    readonly property bool current: win.section === index
                    Accessible.role: Accessible.PageTab
                    Accessible.selected: current
                    onClicked: win.navigate(index)
                    background: Rectangle {
                        radius: 10
                        color: navigation.current ? win.tint : navigation.hovered ? win.control : "transparent"
                        border.color: win.accentInk; border.width: navigation.visualFocus ? 2 : 0
                    }
                    contentItem: Item {
                        Glyph {
                            x: 17; name: win.icons[navigation.index]; ink: navigation.current ? win.accentInk : win.muted
                            anchors.verticalCenter: parent.verticalCenter
                        }
                        Copy {
                            x: 51; width: parent.width-x-6; anchors.verticalCenter: parent.verticalCenter
                            fontSizeMode: Text.HorizontalFit; minimumPixelSize: 11
                            text: navigation.text; color: navigation.current ? win.accentInk : win.ink
                            font.weight: navigation.current ? Font.Medium : Font.Normal
                        }
                    }
                }
            }
        }
        Picker {
            id: languageSelector
            objectName: "displayLanguage"
            anchors.horizontalCenter: parent.horizontalCenter
            anchors.bottom: serviceState.top
            anchors.bottomMargin: 6
            width: parent.width - 38; height: 36
            Accessible.name: win.ui("界面语言")
            model: ["简体中文", "English", "日本語", "한국어", "Español", "Français", "Deutsch",
                    "Português", "Русский", win.ui("跟随系统")]
            currentIndex: win.settings.uiLanguage || 0
            onActivated: index => appModel.setOption("uiLanguage",index)
        }
        AbstractButton {
            id: serviceState
            anchors.bottom: parent.bottom; anchors.bottomMargin: 10
            anchors.horizontalCenter: parent.horizontalCenter
            width: parent.width - 28; height: 51; hoverEnabled: true
            text: win.serviceTitle
            onClicked: win.navigate(3)
            background: Rectangle {
                color: serviceState.hovered || serviceState.visualFocus ? win.control : "transparent"
                radius: 10
            }
            contentItem: Item {
                Rectangle {
                    x: 13; y: 18; width: 9; height: 9; radius: 5
                    color: win.status.active ? (win.dark ? "#70d7ba" : "#198663") : win.status.other ? win.accent : win.muted
                }
                Column {
                    x: 30; anchors.verticalCenter: parent.verticalCenter; spacing: 3
                    Copy { text: win.serviceTitle; width: serviceState.width-33; font.pixelSize: 13; minimumPixelSize: 10; fontSizeMode: Text.HorizontalFit; font.weight: Font.Medium }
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
            NavAction {
                visible: win.section === 2
                objectName: "toggleSampleBackground"
                text: win.plainSample ? win.ui("配套背景") : win.ui("纯色背景")
                glyph: "palette"
                Accessible.description: win.ui("只改变此处预览的背景")
                onClicked: win.plainSample = !win.plainSample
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
                    bottomPadding: 12; color: win.accentInk
                    text: win.ui("无法读取设置或模型文件，已保留原文件。")
                }
                InputPage { id: typingPage; visible: win.section === 0 }
                LanguagePage { visible: win.section === 1 }
                PredictionPage { visible: win.section === 4 }
                ResourcePage { visible: win.section === 5 }
                PersonalPage { id: personalPage; objectName: "personalPage"; visible: win.section === 6 }
                ToolsPage { visible: win.section === 7 }
                GuidePage { visible: win.section === 8 }
                InkPage { visible: win.section === 9 }
                AppearancePage { visible: win.section === 2 }
                SystemPage { visible: win.section === 3 }
            }
        }
    }
    Component.onCompleted: Qt.callLater(win.focusTrial)
    Timer { id: noticeTimer; interval: 3300 }
    Rectangle {
        anchors.bottom: parent.bottom; anchors.bottomMargin: 22
        anchors.horizontalCenter: body.horizontalCenter
        color: win.dark ? "#3a3a3c" : "#13213f"
        radius: 12; width: noticeText.implicitWidth + 40; height: 44
        opacity: noticeTimer.running ? 1 : 0
        visible: opacity > 0
        Behavior on opacity { NumberAnimation { duration: 120 } }
        Copy { id: noticeText; anchors.centerIn: parent; color: "#ffffff"; font.pixelSize: 14 }
    }
}
