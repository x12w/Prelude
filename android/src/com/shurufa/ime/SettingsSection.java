package com.shurufa.ime;

import android.content.SharedPreferences;

/** A detail screen keeps its caller's tab and language. Back returns to that exact caller. */
enum SettingsSection {
    EXTENSIONS(R.drawable.ic_keyboard),
    TYPING(R.drawable.ic_keyboard),
    FEEDBACK(R.drawable.ic_vibrate),
    WINDOW(R.drawable.ic_window_split),
    QUICK(R.drawable.ic_text),
    PRIVACY(R.drawable.ic_shield),
    ABOUT(R.drawable.ic_about),
    RESOURCES(R.drawable.ic_book),
    LEARNING(R.drawable.ic_spark);

    final int icon;
    SettingsSection(int icon) { this.icon=icon; }

    String title() {
        switch (this) {
            case EXTENSIONS: return I18n.t("键盘扩展");
            case TYPING: return I18n.t("键盘与手势");
            case FEEDBACK: return I18n.t("按键反馈");
            case WINDOW: return I18n.t("悬浮与分体键盘");
            case QUICK: return I18n.t("快速输入");
            case PRIVACY: return I18n.t("隐私与数据");
            case ABOUT: return I18n.t("关于");
            case RESOURCES: return I18n.t("词库与模型");
            case LEARNING: return I18n.t("个人学习");
            default: throw new AssertionError(this);
        }
    }

    boolean available(SettingsTab tab,String language,SharedPreferences prefs) {
        if (this==EXTENSIONS)
            return language==null && (tab==SettingsTab.HOME || tab==SettingsTab.APPEARANCE || tab==SettingsTab.INPUT);
        if (this==RESOURCES)
            return (tab==SettingsTab.HOME || tab==SettingsTab.PREDICTION || tab==SettingsTab.INPUT && "zh".equals(language))
                    && (language==null || "zh".equals(language))
                    && InputChoices.uses(prefs,"zh",InputChoices.DICTIONARY);
        if (this==LEARNING)
            return tab==SettingsTab.PREDICTION && (language==null || "zh".equals(language))
                    && InputChoices.uses(prefs,"zh") && InputChoices.phonetic(InputChoices.saved(prefs,"zh"));
        return tab==SettingsTab.HOME;
    }

    static SettingsSection restore(String name) {
        if (name!=null) for (SettingsSection value:values()) if (value.name().equals(name)) return value;
        return null;
    }
}
