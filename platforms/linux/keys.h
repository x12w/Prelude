#pragma once
#include "prelude_platform.h"
#include "paste.h"
#include <clocale>
#include <cstdint>
#include <functional>
#include <string>
#include <string_view>

struct Surrounding {
    std::string before;
    uint32_t position = 0;
    bool available = false, selected = false;
};

// The frameworks express cursor positions in characters. The current
// English prefix is ASCII. Store no copy of the previous client text.
struct EnglishAnchor {
    uint32_t position = 0;
    size_t edge = 0;
    bool valid = false;

    static size_t fingerprint(std::string_view text) {
        return std::hash<std::string_view>{}(text.substr(text.size() > 24 ? text.size()-24 : 0));
    }
    void start(PreludeSession *session, const Surrounding &s) {
        valid = s.available && !s.selected;
        if (valid) {
            position = s.position;
            edge = fingerprint(s.before);
            prelude_english_anchor(session);
        }
    }
    bool matches(const Surrounding &s, std::string_view prefix, bool replace) const {
        if (!s.available) return !valid && !replace;
        if (s.selected || !s.before.ends_with(prefix)) return false;
        if (!valid) return !replace;
        return position + prefix.size() == s.position &&
            edge == fingerprint(std::string_view(s.before).substr(0, s.before.size()-prefix.size()));
    }
    // Backspace is delivered by the application. Mirror only a verified
    // single-letter deletion and verify again on the next choice.
    bool erased(PreludeSession *session, const Surrounding &s) const {
        const char *prefix = nullptr;
        return valid && prelude_english_edit(session, &prefix) == PRE_EN_TYPING &&
               matches(s, prefix, true) && prelude_key(session, PRE_ENGLISH_ERASED, 0);
    }
};

inline bool needsContext(const PreludeView &before, bool typing, uint32_t sym, uint32_t mask, bool release) {
    if (release || before.mode == PRE_ENGLISH || before.composing || typing) return false;
    // Ignore Num Lock. Do not request surrounding text for unrelated shortcuts.
    mask &= ~0x10u;
    if (before.mode == PRE_ENGLISH_PREDICT) {
        mask &= ~2u;
        return (!(mask & ~1u) && ((sym >= 'A' && sym <= 'Z') || (sym >= 'a' && sym <= 'z'))) ||
               (!before.count && sym == ';' && mask == 4);
    }
    if (before.count) return false;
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
        case XK(F11): return mods == (PRE_CTRL|PRE_SHIFT) && prelude::pasteMenu(session);
        case XK(F9): key = PRE_F9; break;
        case XK(F12): key = PRE_F12; break;
        case XK(KP_Add): key = '+'; break;
        case XK(KP_Subtract): key = '-'; break;
        case XK(KP_Multiply): key = '*'; break;
        case XK(KP_Divide): key = '/'; break;
        case XK(KP_Decimal): key = '.'; break;
        case XK(KP_Equal): key = '='; break;
        default:
            if (sym >= XK(KP_0) && sym <= XK(KP_9)) key = '0' + sym - XK(KP_0);
            else if (sym < 32 || sym > 126) return false;
        }
        return prelude_key(session, key, mods);
    }
};
#undef XK

inline const char *panelLabel(const PreludeSession *session, const char *label) {
    const int setting = prelude_ui_language(session);
    const int locale = setting == 9 ? prelude_ui_locale(setting, std::setlocale(LC_MESSAGES, nullptr)) : setting;
    return prelude_ui_label(locale, label);
}

inline std::string modeName(const PreludeView &v, const PreludeSession *session) {
    if (v.mode == PRE_ENGLISH) return "English";
    if (v.mode == PRE_ENGLISH_PREDICT) return "English · Tab";
    static const char *names[]={"拼音","English","五笔","Prelude","English","日本語","한국어","Español","Français","Deutsch","Português","Русский"};
    std::string mode=v.mode>=0 && v.mode<=PRE_RUSSIAN ? panelLabel(session, names[v.mode]) : "闻弦";
    return v.mode>PRE_ENGLISH_PREDICT ? mode : mode + (v.punctuation ? " 。" : " .");
}

inline std::string label(const PreludeView &v, int i) {
    std::string text(v.words[i]);
    if (*v.hints[i]) text += " · " + std::string(v.hints[i]);
    return text;
}
