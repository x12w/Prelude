#pragma once
#include "prelude_platform.h"
#include <clocale>
#include <string>

inline const char *panelLabel(int setting, const char *label) {
    const int locale = setting == 9 ? prelude_ui_locale(setting, std::setlocale(LC_MESSAGES, nullptr)) : setting;
    return prelude_ui_label(locale, label);
}

inline bool numberedCandidates(const PreludeView &v, bool methods) {
    return methods || v.mode != PRE_ENGLISH_PREDICT;
}

inline std::string modeText(const PreludeView &v, int language) {
    if (v.mode == PRE_ENGLISH) return "English";
    if (v.mode == PRE_ENGLISH_PREDICT) return "English · Tab";
    static const char *names[] = {"拼音", "English", "五笔", "Prelude", "English", "日本語",
                                  "한국어", "Español", "Français", "Deutsch", "Português", "Русский"};
    std::string mode = v.mode >= 0 && v.mode <= PRE_RUSSIAN ? panelLabel(language, names[v.mode]) : "闻弦";
    return v.mode > PRE_ENGLISH_PREDICT ? mode : mode + (v.punctuation ? " 。" : " .");
}

inline std::string label(const PreludeView &v, int i) {
    std::string text(v.words[i]);
    if (*v.hints[i]) text += " · " + std::string(v.hints[i]);
    return text;
}
