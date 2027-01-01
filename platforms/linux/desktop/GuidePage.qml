import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

Column {
    required property var host
    id: guide
    component LessonGroup: Form.Group {
        id: lessons
        required property var samples
        Repeater {
            model: lessons.samples
            delegate: Form.Setting {
                id: lesson
                required property var modelData
                readonly property bool needsTools: modelData[1][0]==="v" || modelData[1][0]==="u"
                glyph:"keyboard"; title:modelData[0]; description:modelData[1] + (modelData[3] ? "  ·  " + modelData[3] : "")
                Form.NavAction {
                    text:guide.host.ui("试一试")
                    onClicked: {
                        const m=lesson.modelData[2]
                        if (!guide.host.settings["enable."+guide.host.methods[m][0]]) {
                            guide.host.navigate(SettingsPages.Methods); guide.host.flash(guide.host.ui("请先启用")+guide.host.methods[m][1]); return
                        }
                        if (lesson.needsTools && !guide.host.settings.tools) {
                            guide.host.navigate(SettingsPages.Tools); guide.host.flash(guide.host.ui("请先启用拼音扩展与表情面板")); return
                        }
                        appModel.trial.clear()
                        guide.host.tryMode(m)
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

    width: parent.width
    Form.Title { text: host.ui("本次更新") }
    LessonGroup {
        samples: [[host.ui("场景词"),"chanpinluxiantu",0,"产品路线图"],
                  [host.ui("缺省输入"),"cplxt",0,"产品路线图"],
                  [host.ui("分段选词"),"jintianwanshangchishenme",0,"今天 → 晚上 → 吃什么"],
                  [host.ui("符号候选"),"cifang",0,"^"]]
    }
    Form.Title { text: host.ui("常用功能") }
    Form.Group {
        Form.Setting {
            glyph:"edit"; title:host.ui("手写识字与生僻字注音")
            description:host.ui("试试写三个「牛」。点选「犇」后继续写，完成后可一起复制。")
            Form.NavAction { text:host.ui("去手写"); onClicked:host.navigate(SettingsPages.Ink) }
        }
        Form.Divider {}
        Form.Setting {
            glyph:"book"; title:host.ui("九种语言与兴趣词库")
            description:host.ui("中英文可离线使用，其余语言按需下载。下载后可以单独启用。")
            Form.NavAction { text:host.ui("看词库"); onClicked:host.openPacks("interests","") }
        }
        Form.Divider {}
        Form.Setting {
            glyph:"palette"; title:host.ui("键盘外观")
            description:host.ui("选择材质后，还可以单独调整强调色、文字大小和装饰细节。")
            Form.NavAction { text:host.ui("选外观"); onClicked:host.navigate(SettingsPages.Appearance) }
        }
        Form.Divider {}
        Form.SwitchRow { name: "announce"; glyph:"about"; title:host.ui("首次打开新版本时显示提示"); description:host.ui("随时可从使用指南再次查看") }
    }
    Form.Title { text:host.ui("点选示例进入试打，空格确认首选") }
    LessonGroup {
        samples: [[host.ui("全键拼音"),"nihao",0],[host.ui("缺省输入"),"jtwsgsm",0],[host.ui("五笔 86"),"wqvb",2],[host.ui("英文补全 · 按 Tab"),"hel",4],
                  [host.ui("算式"),"v12.5*4",0],[host.ui("日期"),"v20240229",0],[host.ui("字形拼接"),"uriyue",0],
                  [host.ui("表情检索"),"vvzhu",0],[host.ui("查字音"),"u+4e0c",0]]
    }
}
