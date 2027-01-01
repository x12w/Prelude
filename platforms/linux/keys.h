#pragma once
#include "prelude_platform.h"
#include "paste.h"
#include "keymap.h"
#include "labels.h"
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

template<class Read>
void prepareContext(PreludeSession *session, EnglishAnchor &anchor, uint32_t sym, uint32_t mask,
                    bool release, Read read) {
    if (release) return;
    const auto request = prelude_context_request(session, sym, preModifiers(mask));
    if (request & PRE_CONTEXT_START_ENGLISH) anchor = {};
    if (!(request & PRE_CONTEXT_READ)) return;
    auto text = read();
    if (text.available) prelude_context(session, text.before.c_str());
    if (request & PRE_CONTEXT_START_ENGLISH) anchor.start(session, text);
}

struct LinuxKeys : LinuxKeymap {
    bool dispatch(PreludeSession *session, uint32_t sym, uint32_t mask, bool release) {
        return translate(session, sym, mask, release,
            [session](unsigned code, unsigned mods) { return prelude_key(session, code, mods) != 0; });
    }
    template<class Send>
    bool translate(PreludeSession *session, uint32_t sym, uint32_t mask, bool release, Send send) {
        return translateKey(sym, mask, release, send, [session] { return prelude::pasteMenu(session); });
    }
};

inline const char *panelLabel(const PreludeSession *session, const char *label) {
    return panelLabel(prelude_ui_language(session), label);
}

inline std::string modeName(const PreludeView &v, const PreludeSession *session) {
    return modeText(v, prelude_ui_language(session));
}
