// Presentation metadata for the desktop settings hosts. The platform store
// remains responsible for validation, defaults, privacy and persistence.
#pragma once
#include "prelude_modes.h"

enum PrePredictionTab { PRE_GENERAL, PRE_PERSONALIZATION, PRE_PER_METHOD };
enum PreLibraryTab { PRE_LANGUAGES, PRE_INTERESTS, PRE_MODELS };

typedef struct PreSwitch {
    const char *key, *label;
} PreSwitch;

// Two-column native panels. Qt adds descriptions and puts input tools in
// their own section. Labels are resolved in the active display language.
static const PreSwitch pre_general_switches[] = {
    {"private", "全局隐私模式"}, {"context", "参考光标前的文字"},
    {"chat", "口语与简拼增强"}, {"english", "中文输入中提示英文"},
    {"emoji", "Emoji 候选"}, {"symbols", "符号候选"},
    {"readings", "显示生僻字读音"}, {"clock", "日期、时间候选"},
    {"tools", "v / u 工具与表情检索"}
};

typedef struct PreLimit {
    const char *key, *label;
    int pinyinOnly;
} PreLimit;

static const PreLimit pre_method_limits[] = {
    {"context", "不读取光标前的文字", 0},
    {"learn", "不记录或使用选词习惯", 0},
    {"phrases", "不使用个人短语", 0},
    {"interests", "不使用兴趣词库", 0},
    {"emoji", "不推荐表情", 0},
    {"symbols", "不推荐符号", 0},
    {"wordPack", "不使用个人词库", 1}
};
