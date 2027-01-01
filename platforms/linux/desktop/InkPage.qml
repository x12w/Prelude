import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    required property var host
    id: pad
    objectName: "inkPad"
    width: parent.width
    spacing: 16
    property int generation: 0
    property var strokes: []
    property var candidates: []
    property string output: ""
    property string feedback: host.ui("写完一笔，稍停即可查看候选")
    onVisibleChanged: if (!visible) { output=""; clearInk() }

    function invalidate() {
        generation++
        delay.stop()
        candidates = []
    }
    function clearInk() {
        invalidate()
        strokes=[]
        feedback=host.ui("写完一笔，稍停即可查看候选")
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
            pad.feedback=host.ui("正在识别…")
            appModel.trial.recognize(pad.generation,pad.strokes)
        }
    }
    Connections {
        target: appModel.trial
        function onHandwritten(generation,items) {
            if (generation!==pad.generation) return
            pad.candidates=items
            if (!items.length) pad.feedback=host.ui("识别失败，请检查手写资源或重写")
        }
    }
    Form.Note { text: host.ui("在米字格里写一个字，点选候选后可以接着写。识别在本机完成，离开此页时清空。"); wrapMode:Text.Wrap }
    RowLayout {
        width: parent.width
        spacing:16
        Rectangle {
            id: paper
            Layout.preferredWidth: Math.min(342,Math.floor(pad.width*.48),Math.floor(host.height*.49))
            Layout.preferredHeight: Layout.preferredWidth
            radius: 18; color: SettingsStyle.surface; border.color: SettingsStyle.outline
            Canvas {
                id: board
                anchors.fill: parent; anchors.margins: 8
                property color rule: SettingsStyle.outline
                property color pen: SettingsStyle.ink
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
                    onPressed: event => { pad.invalidate(); pad.feedback=host.ui("松开查看候选"); pad.add(event.x,event.y,true) }
                    onPositionChanged: event => { if (pressed) pad.add(event.x,event.y,false) }
                    onReleased: event => { pad.add(event.x,event.y,false); delay.restart() }
                    onCanceled: pad.undo()
                }
                Accessible.name: host.ui("手写区")
            }
        }
        Item {
            Layout.fillWidth:true; Layout.fillHeight:true
            Form.Copy {
                anchors.centerIn: parent; width:parent.width-16; color:SettingsStyle.muted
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
                        objectName: "inkChoice" + index
                        required property int index
                        required property var modelData
                        text: modelData.text
                        readonly property string reading: host.settings.readings ? modelData.reading : ""
                        width: Math.floor((parent.width-12)/3)
                        height: Math.floor((parent.height-18)/4)
                        hoverEnabled: true
                        Accessible.name: text+" "+reading
                        ToolTip.visible: hovered && reading!==""
                        ToolTip.text: reading
                        onClicked: { if (pad.output.length>=256) host.flash(host.ui("已满 256 个字，请先复制并清空")); else { pad.output+=text; pad.clearInk() } }
                        background: Rectangle {
                            radius:12; color:character.hovered||character.index===0?SettingsStyle.tint:SettingsStyle.surface
                            border.color:character.visualFocus||character.hovered?SettingsStyle.accent:SettingsStyle.outline
                        }
                        contentItem: Column {
                            Form.Copy {
                                width:parent.width; height: parent.height-(character.reading?16:0)
                                horizontalAlignment: Text.AlignHCenter; font.pixelSize: Math.min(27,height*.84)
                                text: character.text; color: character.index===0 ? SettingsStyle.accentInk : SettingsStyle.ink
                            }
                            Form.Copy {
                                visible: !!character.reading; text:character.reading
                                width: parent.width; height:16; font.pixelSize:12; minimumPixelSize:9
                                horizontalAlignment:Text.AlignHCenter; fontSizeMode:Text.HorizontalFit; color:SettingsStyle.muted
                            }
                        }
                    }
                }
            }
        }
    }
    RowLayout {
        width: parent.width
        Form.NavAction { text: host.ui("撤一笔"); glyph: "layout_undo"; onClicked: pad.undo() }
        Form.NavAction { text:host.ui("重写"); subtle:true; onClicked:pad.clearInk() }
        Item { Layout.fillWidth:true }
        Form.Copy { text:host.ui("生僻字读音"); color:SettingsStyle.muted; font.pixelSize:14 }
        Form.Toggle { text:host.ui("生僻字读音"); option:"readings" }
    }
    RowLayout {
        width:parent.width
        Form.Field {
            Layout.fillWidth:true; placeholderText:host.ui("选中的字会出现在这里"); readOnly:true
            text:pad.output; onTextChanged: cursorPosition=text.length
        }
        Form.IconAction { glyph:"delete"; text:host.ui("清空已选文字"); enabled:!!pad.output; onClicked:pad.output="" }
        Form.IconAction { glyph:"backspace"; text:host.ui("删一个字"); enabled:!!pad.output; onClicked:pad.output=pad.output.slice(0,-1) }
        Form.NavAction { text:host.ui("复制"); filled:true; enabled:!!pad.output; onClicked:host.library.copy(pad.output) }
    }
}
