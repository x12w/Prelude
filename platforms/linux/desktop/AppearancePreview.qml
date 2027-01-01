import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts
import Prelude 1.0

CandidatePanel {
    id: sample
    landscape: true
    property int selected: 0
    property int page: 0
    readonly property var words: ["晚霞", "晚夏", "晚", "玩", "万", "湾", "完", "碗", "弯",
                                  "挽", "丸", "腕", "宛", "顽", "婉", "豌", "皖", "蜿"]
    readonly property int count: SettingsStyle.settings.vertical ? 3 : (SettingsStyle.settings.pageSize||9)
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
