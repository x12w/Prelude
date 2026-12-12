package com.shurufa.ime;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/** 快速输入：用户自定义的常用文本（邮箱、手机号、地址等），存在 settings 偏好里，用 \u001e 分隔。 */
final class QuickText {
    private static final String KEY = "quick_texts", SEP = "\u001e";

    static List<String> list(Context c) {
        String raw = c.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(KEY, "");
        ArrayList<String> out = new ArrayList<>();
        for (String s : raw.split(SEP)) if (!s.isEmpty()) out.add(s);
        return out;
    }

    static void save(Context c, List<String> items) {
        StringBuilder b = new StringBuilder();
        for (String s : items) {
            String t = s.replace(SEP, "").trim();
            if (t.isEmpty()) continue;
            if (b.length() > 0) b.append(SEP);
            b.append(t);
        }
        c.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(KEY, b.toString()).apply();
    }
}
