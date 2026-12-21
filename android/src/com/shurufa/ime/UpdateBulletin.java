package com.shurufa.ime;

import android.content.SharedPreferences;

/** Only a regular home-page visit can consume this version's announcement.
 * Opening the IME or returning from a download notification is never a visit. */
final class UpdateBulletin {
    static final String ENABLED = "show_version_news";
    static final String SEEN = "seen_version_news";

    static String summary() {
        return I18n.t("长句可以分段选词了。试试先选「今天」，再选「晚上」「吃什么」。中文键盘默认使用中文标点，横屏时轻点预览文字即可移动光标。");
    }

    private UpdateBulletin() { }

    static boolean pending(SharedPreferences settings,int version) {
        return version>0 && settings.getBoolean(ENABLED,true) && settings.getInt(SEEN,0)<version;
    }

    static synchronized boolean visit(SharedPreferences settings,int version) {
        if (version<=settings.getInt(SEEN,0)) return false;
        boolean show=pending(settings,version);
        // When muted, re-enabling opts into the next release only. The manual
        // entry always shows this version regardless of these two values.
        settings.edit().putInt(SEEN,version).apply();
        return show;
    }
}
