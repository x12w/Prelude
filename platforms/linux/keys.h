#pragma once
#include "prelude_platform.h"
#include <cstdint>
#include <string>

inline bool needsContext(const PreludeView &before, uint32_t sym, uint32_t mask, bool release) {
    if (release || before.mode == PRE_ENGLISH || before.composing || before.count) return false;
    // Ignore Num Lock. Do not request surrounding text for unrelated shortcuts.
    mask &= ~0x10u;
    if (before.mode == PRE_ENGLISH_PREDICT) mask &= ~2u;
    return (sym >= 33 && sym <= 126 && !(mask & ~1u)) || (sym == ';' && mask == 4);
}

// Fcitx and IBus both carry XKB keysyms and the X modifier mask. Only the
// Shift release is actionable. Pressing another key disarms it even if that
// key is a shell/application shortcut which we don't handle.
struct LinuxKeys {
    uint32_t shift = 0;
    bool dispatch(PreludeSession *session, uint32_t sym, uint32_t mask, bool release) {
        if (sym == XK(Shift_L) || sym == XK(Shift_R)) {
            if (!release) {
                shift = (!shift && !(mask & ~0x13u)) ? sym : 0;
                return false;
            }
            const bool toggle = shift == sym && !(mask & ~0x13u);
            shift = 0;
            return toggle && prelude_key(session, PRE_TOGGLE, 0);
        }
        if (release) return false;
        shift = 0;
        unsigned mods = 0;
        if (mask & 1) mods |= PRE_SHIFT;
        if (mask & 2) mods |= PRE_CAPS;
        if (mask & 4) mods |= PRE_CTRL;
        if (mask & 8) mods |= PRE_ALT;
        if (mask & (0xe0 | (7u << 26))) mods |= PRE_META;
        unsigned key = sym;
        switch (sym) {
        case XK(BackSpace): key = PRE_BACKSPACE; break;
        case XK(Delete): key = PRE_DELETE; break;
        case XK(Return): case XK(KP_Enter): key = PRE_RETURN; break;
        case XK(Escape): key = PRE_ESCAPE; break;
        case XK(Left): key = PRE_LEFT; break;
        case XK(Right): key = PRE_RIGHT; break;
        case XK(Up): key = PRE_UP; break;
        case XK(Down): key = PRE_DOWN; break;
        case XK(Home): key = PRE_HOME; break;
        case XK(End): key = PRE_END; break;
        case XK(Page_Up): key = PRE_PAGE_UP; break;
        case XK(Page_Down): key = PRE_PAGE_DOWN; break;
        case XK(Tab): case XK(ISO_Left_Tab): key = PRE_TAB; break;
        case XK(F12): key = PRE_F12; break;
        default:
            if (sym >= XK(KP_0) && sym <= XK(KP_9)) key = '0' + sym - XK(KP_0);
            else if (sym < 32 || sym > 126) return false;
        }
        return prelude_key(session, key, mods);
    }
};
#undef XK

inline std::string modeName(const PreludeView &v) {
    if (v.mode == PRE_ENGLISH) return "English";
    if (v.mode == PRE_ENGLISH_PREDICT) return "English · Tab";
    return std::string(v.mode == PRE_WUBI ? "五笔" : "拼音") + (v.punctuation ? " 。" : " .");
}

inline std::string label(const PreludeView &v, int i) {
    std::string text(v.words[i]);
    if (*v.hints[i]) text += " " + std::string(v.hints[i]);
    return text;
}
