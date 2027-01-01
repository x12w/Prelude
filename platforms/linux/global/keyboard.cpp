#include "keyboard.h"
#include <algorithm>
#include <unistd.h>
#include <xkbcommon/xkbcommon-keysyms.h>
#include <wayland-client.h>

namespace prelude::global {
Keyboard::~Keyboard() {
    reset();
    xkb_context_unref(context_);
}

void Keyboard::reset() {
    stop();
    keys_.reset();
    mask_ = 0;
    xkb_state_unref(std::exchange(state_, nullptr));
    xkb_keymap_unref(std::exchange(map_, nullptr));
}

void Keyboard::keymap(int fd, uint32_t bytes) {
    reset();
    if (!context_ || !bytes || bytes > (16u << 20)) return;
    std::string contents(bytes, '\0');
    if (pread(fd, contents.data(), bytes, 0) != ssize_t(bytes)) return;
    map_ = xkb_keymap_new_from_string(context_, contents.c_str(), XKB_KEYMAP_FORMAT_TEXT_V1,
                                      XKB_KEYMAP_COMPILE_NO_FLAGS);
    if (map_) state_ = xkb_state_new(map_);
}

void Keyboard::modifiers(uint32_t depressed, uint32_t latched, uint32_t locked, uint32_t group) {
    if (!state_) return;
    xkb_state_update_mask(state_, depressed, latched, locked, 0, 0, group);
    static constexpr const char *names[] = {"Shift", "Lock", "Control", "Mod1", "Mod2", "Mod3", "Mod4", "Mod5"};
    mask_ = 0;
    for (unsigned i = 0; i < std::size(names); ++i)
        if (xkb_state_mod_name_is_active(state_, names[i], XKB_STATE_MODS_EFFECTIVE) > 0) mask_ |= 1u << i;
}

void Keyboard::repeatInfo(int32_t rate, int32_t delay) {
    stop();
    period_ = rate > 0 ? std::chrono::milliseconds(1000 / std::min(rate, 100)) : 0ms;
    delay_ = std::chrono::milliseconds(std::clamp(delay, 0, 5000));
}

bool Keyboard::filter(uint32_t code, bool release) {
    if (!state_ || code >= 768) return false;
    return keys_.filter(client_, code, xkb_state_key_get_one_sym(state_, code + 8), mask_, release, apply_);
}

bool Keyboard::key(uint32_t code, uint32_t state) {
    if (state == WL_KEYBOARD_KEY_STATE_RELEASED) {
        if (code == repeating_) stop();
        return filter(code, true);
    }
    stop();
    const bool handled = filter(code, false);
    // Only repeat editing keys. A held mode switch or candidate selection
    // must have one effect, including with slow key releases.
    const auto sym = state_ ? xkb_state_key_get_one_sym(state_, code + 8) : XKB_KEY_NoSymbol;
    const bool repeatable = (sym >= XKB_KEY_a && sym <= XKB_KEY_z) ||
        (sym >= XKB_KEY_A && sym <= XKB_KEY_Z) || sym == XKB_KEY_BackSpace ||
        sym == XKB_KEY_Delete || (sym >= XKB_KEY_Left && sym <= XKB_KEY_Down);
    if (handled && repeatable && !(mask_ & (4 | 8 | 64 | 128)) &&
        state == WL_KEYBOARD_KEY_STATE_PRESSED && period_.count() && xkb_keymap_key_repeats(map_, code + 8)) {
        repeating_ = code;
        next_ = Clock::now() + delay_;
    }
    return handled;
}

void Keyboard::repeat() {
    if (Clock::now() < next_) return;
    if (filter(repeating_, false)) next_ = Clock::now() + period_;
    else stop();
}
} // namespace prelude::global
