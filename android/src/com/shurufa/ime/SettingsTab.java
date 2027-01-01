package com.shurufa.ime;

/**
 * Stable destinations shared by notifications, the keyboard and saved state.
 * Declaration order controls the bar. The external ID must survive reordering.
 */
enum SettingsTab {
    HOME(0, "设置", "首页"),
    INPUT(1, "输入法", "输入"),
    RECORDS(2, "输入记录", "记录"),
    APPEARANCE(3, "外观", "外观"),
    PREDICTION(4, "预测引擎", "预测");

    static final String EXTRA = "tab";
    final int id;
    final String label, compact;

    SettingsTab(int id, String label, String compact) {
        this.id = id;
        this.label = label;
        this.compact = compact;
    }

    static SettingsTab fromId(int id) {
        for (SettingsTab tab : values()) if (tab.id == id) return tab;
        return HOME;
    }

    boolean acceptsLanguage() { return this == INPUT || this == PREDICTION; }
}
