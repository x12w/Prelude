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
    // Our own title bar and frame, in the colours of the pages.
    readonly property bool customFrame: !appModel.systemFrame
    readonly property bool maximized: visibility === Window.Maximized || visibility === Window.FullScreen
    flags: customFrame ? Qt.Window | Qt.FramelessWindowHint : Qt.Window
    function toggleMaximized() { if (maximized) showNormal(); else showMaximized() }
    readonly property var settings: SettingsStyle.settings
    readonly property int displayLanguage: SettingsStyle.displayLanguage
    function ui(key) { return SettingsStyle.ui(key) }
    readonly property var status: appModel.system.status
    readonly property var trial: appModel.trial.view
    property int section: SettingsPages.Input
    onSectionChanged: noticeTimer.stop()
    onDisplayLanguageChanged: noticeTimer.stop()
    property bool plainSample: false
    color: SettingsStyle.paper
    font: SettingsStyle.font
    onClosing: close => { if (status.pending || library.busy) { close.accepted = false; flash(win.ui("请等待当前任务完成")) } }

    SettingsPages { id: routes; locale: win.displayLanguage }
    readonly property var methods: appModel.methods(displayLanguage)
    readonly property var order: settings.methodOrder || appModel.methodIds
    readonly property var availableMethods: settings.availableMethods || []
    readonly property var library: appModel.library
    property string packView: "languages"
    property string packFilter: ""
    property int predictionMode: -1
    property bool personalPrediction: false
    readonly property bool viewingHistory: active && status.active && settings.learn && !settings.privateMode &&
        ((section === SettingsPages.Prediction && personalPrediction) ||
         (section === SettingsPages.Personal && personalLoader.item && personalLoader.item.history))
    onViewingHistoryChanged: if (viewingHistory) appModel.system.checkHistoryEngine()
    readonly property string historyNotice: status.fcitxPinyinDefault && settings.learn && !settings.privateMode ?
        ui("Fcitx「拼音」单独保存选词。要在这里记录，请切换到「闻弦」。") : ""
    function restrictMode(mode) {
        navigate(SettingsPages.Prediction)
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
        navigate(SettingsPages.Resources)
    }
    function tryMode(mode) {
        navigate(SettingsPages.Input)
        appModel.trial.mode(mode)
        typingPage.focusInput()
    }
    function confirm(title, message, action) {
        noticeTimer.stop()
        warning.title=title
        warning.message=message
        warning.action=action
        warning.open()
    }
    Dialog {
        id: warning
        objectName: "confirmationDialog"
        property string message
        property var action
        anchors.centerIn: parent
        width: Math.min(win.width-80,410)
        modal: true
        padding: 24
        header: Form.Copy { text: warning.title; topPadding: 20; leftPadding: 24; font.pixelSize: SettingsStyle.textHeading; font.bold: true }
        background: Rectangle { radius: SettingsStyle.radiusDialog; color: SettingsStyle.surface; border.width: 1; border.color: SettingsStyle.outline }
        contentItem: Column {
            spacing: 22
            Form.Note { text: warning.message; font.pixelSize: SettingsStyle.textBody }
            Row {
                spacing: 8; anchors.right: parent.right
                Form.NavAction { text: win.ui("取消"); onClicked: warning.reject() }
                Form.NavAction { text: win.ui("确认"); filled: true; onClicked: warning.accept() }
            }
        }
        onAccepted: if (action) action()
        onClosed: action=null
    }
    readonly property string serviceTitle: !status.standalone ? win.ui("输入法插件") :
        status.pending ? win.ui("正在切换…") :
        status.independent ? (status.active ? win.ui("独立服务运行中") : win.ui("独立服务未运行")) :
        status.active ? win.ui("兼容服务运行中") : status.other ? win.ui("Fcitx 5 运行中") : win.ui("兼容服务未运行")

    function flash(message) {
        if (glossary.showing) return
        noticeText.text = message
        noticeTimer.restart()
    }
    function focusTrial() {
        if (section === SettingsPages.Input && !glossary.showing) typingPage.focusInput()
    }
    function navigate(index, tab = -1) {
        if ((section === SettingsPages.Input || section === SettingsPages.Appearance) && index !== SettingsPages.Input && index !== SettingsPages.Appearance) appModel.trial.cancel()
        section = index
        predictionMode = -1
        personalPrediction = false
        scroll.contentY = 0
        // Land in the typing box when returning to the trial page.
        if (index === SettingsPages.Input) Qt.callLater(win.focusTrial)
        else body.forceActiveFocus()
        if (index === SettingsPages.System) appModel.system.refresh()
        if (index === SettingsPages.Personal) {
            if (tab >= 0) personalLoader.item.change(tab)
            else library.reload()
        }
    }
    Connections {
        target: appModel
        function onNotice(message) { win.flash(win.ui(message)) }
    }

    // Construct optional pages on first use. Keep visited pages alive so
    // navigation never destroys a phrase draft or a handwriting session.
    component PageSlot: Loader {
        required property int page
        property bool visited: false
        width: parent.width
        visible: win.section === page
        active: visible || visited
        onLoaded: visited = true
    }

    // Keep entries out of memory until the user asks to browse a pack.
    Loader {
        id: glossary
        active: false
        readonly property bool showing: active && item && item.visible
        sourceComponent: GlossaryDialog { host: win }
        function showPack(key, title, catalog) {
            active = true
            item.showPack(key, title, catalog)
        }
    }

    Rectangle {
        id: sidebar
        anchors.left: parent.left; anchors.top: parent.top; anchors.bottom: parent.bottom
        width: win.width >= 900 ? 214 : 185
        color: SettingsStyle.rail
        MouseArea {
            width: parent.width; height: 96
            enabled: win.customFrame
            onPressed: win.startSystemMove()
            onDoubleClicked: win.toggleMaximized()
        }
        Row {
            x: 25; y: 28; spacing: 12
            Image {
                source: "qrc:/prelude/ic_launcher.png"
                width: 44; height: 44; mipmap: true
                anchors.verticalCenter: parent.verticalCenter
            }
            Column {
                Form.Copy { text: "闻弦"; font.pixelSize: 23; font.weight: Font.DemiBold }
                Form.Copy { text: "Prelude"; color: SettingsStyle.muted; font.pixelSize: 12; font.letterSpacing: .5 }
            }
        }
        Column {
            anchors.left: sidebar.left; anchors.right: sidebar.right; anchors.margins: 14
            y: 102; spacing: 3
            Repeater {
                model: routes.entries
                delegate: AbstractButton {
                    id: navigation
                    required property var modelData
                    readonly property int index: modelData.page
                    objectName: "navPage" + index
                    width: parent.width; height: Math.min(42,Math.floor((win.height-247)/routes.entries.length))
                    hoverEnabled: true
                    text: modelData.title
                    readonly property bool current: win.section === index
                    Accessible.role: Accessible.PageTab
                    Accessible.selected: current
                    onClicked: win.navigate(index)
                    background: Rectangle {
                        radius: SettingsStyle.radiusControl
                        color: navigation.current ? SettingsStyle.tint : navigation.hovered ? SettingsStyle.control : "transparent"
                        border.color: SettingsStyle.accentInk; border.width: navigation.visualFocus ? 2 : 0
                    }
                    contentItem: Item {
                        Glyph {
                            x: 17; name: navigation.modelData.glyph; ink: navigation.current ? SettingsStyle.accentInk : SettingsStyle.muted
                            anchors.verticalCenter: parent.verticalCenter
                        }
                        Form.Copy {
                            x: 51; width: parent.width-x-6; anchors.verticalCenter: parent.verticalCenter
                            fontSizeMode: Text.HorizontalFit; minimumPixelSize: 11
                            text: navigation.text; color: navigation.current ? SettingsStyle.accentInk : SettingsStyle.ink
                            font.weight: navigation.current ? Font.Medium : Font.Normal
                        }
                    }
                }
            }
        }
        Form.Picker {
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
            onClicked: win.navigate(SettingsPages.System)
            background: Rectangle {
                color: serviceState.hovered || serviceState.visualFocus ? SettingsStyle.control : "transparent"
                radius: SettingsStyle.radiusControl
            }
            contentItem: Item {
                Rectangle {
                    x: 13; y: 18; width: 9; height: 9; radius: 5
                    color: win.status.active ? SettingsStyle.success : win.status.other ? SettingsStyle.accent : SettingsStyle.muted
                }
                Column {
                    x: 30; anchors.verticalCenter: parent.verticalCenter; spacing: 3
                    Form.Copy { text: win.serviceTitle; width: serviceState.width-33; font.pixelSize: SettingsStyle.textNote; minimumPixelSize: 10; fontSizeMode: Text.HorizontalFit; font.weight: Font.Medium }
                    Form.Copy { text: win.status.platform; color: SettingsStyle.muted; font.pixelSize: 11 }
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
            color: SettingsStyle.paper
            MouseArea {
                anchors.fill: parent
                enabled: win.customFrame
                onPressed: win.startSystemMove()
                onDoubleClicked: win.toggleMaximized()
            }
            // A hairline appears only while content passes under the header.
            Rectangle {
                anchors.bottom: parent.bottom; width: parent.width; height: 1
                color: SettingsStyle.outline
                opacity: scroll.contentY > 4 ? 1 : 0
                Behavior on opacity { NumberAnimation { duration: 120 } }
            }
        }
        RowLayout {
            z: 2
            x: body.margin; width: parent.width - 2 * body.margin; height: 88
            Form.Copy {
                text: routes.title(win.section); font.pixelSize: SettingsStyle.textPage; font.weight: Font.DemiBold
                Layout.fillWidth: true
            }
            Form.NavAction {
                visible: win.section === SettingsPages.Appearance
                objectName: "toggleSampleBackground"
                text: win.plainSample ? win.ui("配套背景") : win.ui("纯色背景")
                glyph: "palette"
                Accessible.description: win.ui("只改变此处预览的背景")
                onClicked: win.plainSample = !win.plainSample
            }
            ServiceButton {
                host: win
                visible: win.section === SettingsPages.Input && !win.status.active && win.status.kwin && !win.status.selected
            }
            Row {
                objectName: "windowControls"
                visible: win.customFrame
                spacing: 2
                Layout.leftMargin: 10
                Layout.rightMargin: -body.margin + 8
                Layout.alignment: Qt.AlignTop
                Layout.topMargin: 8
                WindowButton {
                    objectName: "minimizeWindow"; text: win.ui("最小化")
                    onClicked: win.showMinimized()
                    Rectangle { anchors.centerIn: parent; width: 10; height: 1.5; color: parent.ink }
                }
                WindowButton {
                    objectName: "maximizeWindow"; text: win.maximized ? win.ui("还原") : win.ui("最大化")
                    onClicked: win.toggleMaximized()
                    Rectangle {
                        anchors.centerIn: parent; anchors.horizontalCenterOffset: win.maximized ? -1.5 : 0
                        anchors.verticalCenterOffset: win.maximized ? 1.5 : 0
                        width: win.maximized ? 8 : 10; height: width; radius: 2
                        color: "transparent"; border.width: 1.5; border.color: parent.ink
                    }
                    Rectangle {
                        visible: win.maximized
                        anchors.centerIn: parent; anchors.horizontalCenterOffset: 1.5; anchors.verticalCenterOffset: -1.5
                        width: 8; height: 8; radius: 2; z: -1
                        color: "transparent"; border.width: 1.5; border.color: parent.ink
                    }
                }
                WindowButton {
                    objectName: "closeWindow"; text: win.ui("关闭"); danger: true
                    onClicked: win.close()
                    Glyph { anchors.centerIn: parent; name: "close"; width: 16; height: 16; ink: parent.ink }
                }
            }
        }
        PageSlot {
            id: appearancePreview
            z: 2
            page: SettingsPages.Appearance
            sourceComponent: AppearancePreview { plain: win.plainSample }
            y: 82; width: pageContent.width
            anchors.horizontalCenter: parent.horizontalCenter
        }
        Flickable {
            id: scroll
            anchors.fill: parent
            anchors.topMargin: win.section === SettingsPages.Appearance ? appearancePreview.y + appearancePreview.height + 2 : 88
            clip: true
            contentWidth: width
            contentHeight: pageContent.height + 28
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }
            Column {
                id: pageContent
                width: Math.min(parent.width - 2 * body.margin, 880)
                anchors.horizontalCenter: parent.horizontalCenter
                Form.Note {
                    visible: !win.settings.valid
                    bottomPadding: 12; color: SettingsStyle.accentInk
                    text: win.ui("无法读取设置或模型文件，已保留原文件。")
                }
                InputPage {
                    id: typingPage
                    host: win
                    viewportHeight: scroll.height
                    visible: win.section === SettingsPages.Input
                }
                PageSlot { page: SettingsPages.Methods; sourceComponent: LanguagePage { host: win } }
                PageSlot { page: SettingsPages.Prediction; sourceComponent: PredictionPage { host: win } }
                PageSlot {
                    page: SettingsPages.Resources
                    sourceComponent: ResourcePage {
                        host: win
                        onShowPack: (key, title) => glossary.showPack(key, title)
                        onScrollToTop: scroll.contentY = 0
                    }
                }
                PageSlot {
                    id: personalLoader; page: SettingsPages.Personal
                    sourceComponent: PersonalPage {
                        id: personalPage
                        objectName: "personalPage"
                        host: win
                        onShowPack: (key, title) => glossary.showPack(key, title, personalPage.loaded ? personalPage.catalog : null)
                    }
                }
                PageSlot { page: SettingsPages.Tools; sourceComponent: ToolsPage { host: win } }
                PageSlot { page: SettingsPages.Guide; sourceComponent: GuidePage { host: win } }
                PageSlot { page: SettingsPages.Ink; sourceComponent: InkPage { host: win } }
                PageSlot { page: SettingsPages.Appearance; sourceComponent: AppearancePage { host: win } }
                PageSlot { page: SettingsPages.Terminal; sourceComponent: TerminalPage { host: win } }
                PageSlot { page: SettingsPages.System; sourceComponent: SystemPage { host: win } }
            }
        }
    }
    component WindowButton: AbstractButton {
        id: control
        property bool danger: false
        readonly property color ink: danger && hovered ? "#ffffff" : hovered ? SettingsStyle.ink : SettingsStyle.muted
        width: 40; height: 30
        hoverEnabled: true
        focusPolicy: Qt.NoFocus
        Accessible.name: text
        ToolTip.visible: hovered && !danger
        ToolTip.text: text
        ToolTip.delay: 800
        background: Rectangle {
            radius: SettingsStyle.radiusSmall
            color: control.danger && control.hovered ? (control.down ? "#b3261e" : "#d93a2f")
                 : control.down ? SettingsStyle.tint : control.hovered ? SettingsStyle.control : "transparent"
        }
    }
    // A hairline frame replaces the system border. KWin and Mutter give a
    // frameless window no edge of its own against a similar background.
    Rectangle {
        anchors.fill: parent; z: 1000
        visible: win.customFrame && !win.maximized
        color: "transparent"
        border.width: 1; border.color: SettingsStyle.dark ? "#48484a" : "#c8d1de"
    }
    // Resize from any edge or corner through the compositor.
    Repeater {
        model: win.customFrame && !win.maximized ? [
            {e: Qt.LeftEdge, c: Qt.SizeHorCursor}, {e: Qt.RightEdge, c: Qt.SizeHorCursor},
            {e: Qt.TopEdge, c: Qt.SizeVerCursor}, {e: Qt.BottomEdge, c: Qt.SizeVerCursor},
            {e: Qt.TopEdge | Qt.LeftEdge, c: Qt.SizeFDiagCursor}, {e: Qt.BottomEdge | Qt.RightEdge, c: Qt.SizeFDiagCursor},
            {e: Qt.TopEdge | Qt.RightEdge, c: Qt.SizeBDiagCursor}, {e: Qt.BottomEdge | Qt.LeftEdge, c: Qt.SizeBDiagCursor}] : []
        delegate: MouseArea {
            required property var modelData
            readonly property int grip: 5
            readonly property bool atLeft: modelData.e & Qt.LeftEdge
            readonly property bool atRight: modelData.e & Qt.RightEdge
            readonly property bool atTop: modelData.e & Qt.TopEdge
            readonly property bool atBottom: modelData.e & Qt.BottomEdge
            z: 1001
            x: atRight ? win.width - grip * (atTop || atBottom ? 2 : 1) : 0
            y: atBottom ? win.height - grip * (atLeft || atRight ? 2 : 1) : 0
            width: atLeft || atRight ? grip * (atTop || atBottom ? 2 : 1) : win.width
            height: atTop || atBottom ? grip * (atLeft || atRight ? 2 : 1) : win.height
            cursorShape: modelData.c
            onPressed: win.startSystemResize(modelData.e)
        }
    }
    Component.onCompleted: Qt.callLater(win.focusTrial)
    Timer { id: noticeTimer; objectName: "noticeTimer"; interval: 3300 }
    Rectangle {
        anchors.bottom: parent.bottom; anchors.bottomMargin: 22
        anchors.horizontalCenter: body.horizontalCenter
        color: SettingsStyle.toast
        radius: SettingsStyle.radiusCard
        width: Math.min(noticeText.implicitWidth + 40, body.width - 2 * body.margin)
        height: Math.max(44, noticeText.implicitHeight + 22)
        opacity: noticeTimer.running ? 1 : 0
        visible: opacity > 0 && !warning.visible
        Behavior on opacity { NumberAnimation { duration: 120 } }
        Form.Copy {
            id: noticeText
            objectName: "noticeText"
            anchors.centerIn: parent
            width: parent.width - 40
            color: "#ffffff"
            font.pixelSize: SettingsStyle.textLabel
            wrapMode: Text.Wrap
            elide: Text.ElideNone
        }
    }
}
