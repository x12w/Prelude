package com.shurufa.ime;

import android.content.SharedPreferences;

/** Only a regular home-page visit can consume this version's announcement.
 * Opening the IME or returning from a download notification is never a visit. */
final class UpdateBulletin {
    static final String ENABLED = "show_version_news";
    static final String SEEN = "seen_version_news";
    static final String SUMMARY = "在「输入法」中选择语言，打开「兴趣词库」按地区和主题选词库。中文聊天和英文补全更贴近日常用语。试试用 xswl 输入「笑死我了」，或在英文键盘上输入 ttyl 后按空格。";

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
