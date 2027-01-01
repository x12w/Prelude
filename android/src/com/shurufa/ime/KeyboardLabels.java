package com.shurufa.ime;

/** Shared display labels. Formatting a key or a clipboard preview has no UI lifecycle. */
final class KeyboardLabels {
    private KeyboardLabels() {}

    static String keyName(String code, String label, boolean locked, boolean shifted) {
        switch (code) {
            case "ENTER": return I18n.t("回车");
            case "DEL": return I18n.t("删除");
            case "LANG": return I18n.t("切换输入法");
            case "SHIFT": return locked ? I18n.t("大写锁定") : shifted ? I18n.t("单次大写") : I18n.t("小写");
            case "SPACE": return I18n.t("空格");
            case "LEFT": return I18n.t("光标左移");
            case "RIGHT": return I18n.t("光标右移");
            case "EMOJI": return I18n.t("表情面板");
            case "SEP": return I18n.t("分词");
            case "SYM": return I18n.t("符号");
            case "NUM": return I18n.t("数字");
            default: return label;
        }
    }

    static String methodName(String mode) {
        LanguageProfile p = LanguageProfile.get(mode);
        if (p!=null) return I18n.t(p.title);
        return mode.equals("english") ? "QWERTY" : I18n.t(KeyboardLayout.NAMES[KeyboardLayout.index(mode)]);
    }

    // 只替换面板上的不可见表情编码，不猜测应用专有的表情编号，也不改写粘贴原文。
    static String clipPreview(String text) {
        if (text.indexOf('\u0014') < 0) return text;
        StringBuilder label = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\u0014' && i + 1 < text.length() && !Character.isSurrogate(text.charAt(i + 1))) {
                label.append("[表情]");
                i++;
            } else label.append(ch);
        }
        return label.toString();
    }
}
