#pragma once
#include "prelude.h"
#include <cstdint>

inline unsigned preModifiers(uint32_t mask) {
    unsigned mods = 0;
    if (mask & 1) mods |= PRE_SHIFT;
    if (mask & 2) mods |= PRE_CAPS;
    if (mask & 4) mods |= PRE_CTRL;
    if (mask & 8) mods |= PRE_ALT;
    if (mask & (0xe0 | (7u << 26))) mods |= PRE_META;
    return mods;
}

// All Linux frontends normalize to XKB keysyms and the X modifier mask. Only the
// Shift release is actionable. Pressing another key disarms it even if that
// key is a shell/application shortcut which we don't handle.
struct LinuxKeymap {
    static constexpr uint32_t chord = ~uint32_t{};
    uint32_t shift = 0;
    template<class Send, class Paste>
    bool translateKey(uint32_t sym, uint32_t mask, bool release, Send send, Paste paste) {
        if (sym == XK(Shift_L) || sym == XK(Shift_R)) {
            if (!release) {
                // GtkSourceView can pass the same unhandled Shift event
                // through the IM filter twice. Arm once and only toggle on
                // the first matching release. A chord stays disarmed.
                if ((mask & ~0x13u) || (shift && shift != sym)) shift = chord;
                else shift = sym;
                return false;
            }
            const bool toggle = shift == sym && !(mask & ~0x13u);
            shift = 0;
            return toggle && send(PRE_TOGGLE, 0);
        }
        if (release) return false;
        if (shift) shift = chord;
        const unsigned mods = preModifiers(mask);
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
        case XK(F11): return mods == (PRE_CTRL|PRE_SHIFT) && paste();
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
        return send(key, mods);
    }
};
#undef XK
