import QtQuick

// The sidebar order is independent of the stable page IDs used by shortcuts.
QtObject {
    enum Page { Input, Methods, Appearance, System, Prediction, Resources, Personal, Tools, Guide, Ink, Terminal }
    enum PersonalTab { Phrases, History, Vocabulary }
    required property int locale
    function label(key) { return locale ? appModel.uiText(locale, key) : key }
    readonly property var entries: [
        {page: SettingsPages.Input, title: label("试打与输入"), glyph: "keyboard"},
        {page: SettingsPages.Methods, title: label("语言与切换"), glyph: "switch_ime"},
        {page: SettingsPages.Prediction, title: label("预测引擎"), glyph: "spark"},
        {page: SettingsPages.Resources, title: label("语言包与词库"), glyph: "book"},
        {page: SettingsPages.Personal, title: label("短语与记录"), glyph: "history"},
        {page: SettingsPages.Appearance, title: label("键盘外观"), glyph: "palette"},
        {page: SettingsPages.Terminal, title: label("终端输入"), glyph: "terminal"},
        {page: SettingsPages.Tools, title: label("输入工具"), glyph: "tune"},
        {page: SettingsPages.Ink, title: label("手写识字"), glyph: "edit"},
        {page: SettingsPages.System, title: label("系统与快捷键"), glyph: "device"},
        {page: SettingsPages.Guide, title: label("使用指南"), glyph: "about"}
    ].filter(item => item.page !== SettingsPages.Terminal || !!appModel.terminalCatalog.style)
    function title(page) {
        const row = entries.find(entry => entry.page === page)
        return row ? row.title : ""
    }
}
