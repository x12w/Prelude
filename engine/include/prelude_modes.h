// Shared desktop display metadata. Mode values are ABI IDs, never row indices.
#pragma once
#include "prelude.h"

typedef struct PreModeInfo {
    const char *code, *shortName, *title, *example, *language;
} PreModeInfo;

// Direct English is a temporary bypass. T9 belongs to touch keyboards.
// Neither has a desktop enable, order or per-method preference key.
static const int pre_desktop_modes[] = {
    PRE_PINYIN, PRE_ENGLISH_PREDICT, PRE_WUBI, PRE_JAPANESE, PRE_KOREAN,
    PRE_SPANISH, PRE_FRENCH, PRE_GERMAN, PRE_PORTUGUESE, PRE_RUSSIAN
};
enum { PRE_DESKTOP_MODES = sizeof(pre_desktop_modes) / sizeof(pre_desktop_modes[0]) };

static inline PreModeInfo pre_mode_info(int mode) {
    static const PreModeInfo rows[] = {
        {"pinyin", "全拼", "全键拼音", "nihao", "中文"},
        {"direct", "英文直通", "英文直通", "", "Shift"},
        {"wubi", "五笔", "五笔 86", "wqiy", "中文"},
        {"t9", "Prelude", "Prelude", "", ""},
        {"en", "English", "英文预测", "hello", "English"},
        {"ja", "日本語", "日本語", "konnichiha", "日语 · 罗马字"},
        {"ko", "한국어", "한국어", "dkssudgktpdy", "韩语 · 两套式"},
        {"es", "Español", "Español", "hola", "西班牙语"},
        {"fr", "Français", "Français", "bonjour", "法语"},
        {"de", "Deutsch", "Deutsch", "hallo", "德语"},
        {"pt", "Português", "Português", "obrigado", "葡萄牙语"},
        {"ru", "Русский", "Русский", "ghbdtn", "俄语 · ЙЦУКЕН"}
    };
    static const PreModeInfo invalid = {"", "Prelude", "Prelude", "", ""};
    return (unsigned)mode < sizeof(rows)/sizeof(rows[0]) ? rows[mode] : invalid;
}

static inline const char *pre_name(int mode) { return pre_mode_info(mode).shortName; }
static inline const char *pre_code(int mode) {
    return mode==PRE_ENGLISH || mode==PRE_T9 ? "" : pre_mode_info(mode).code;
}
