#pragma once
#include "keys.h"
#include <functional>
#include <xkbcommon/xkbcommon.h>

namespace prelude::global {
// Wayland keycodes are evdev offsets. Keep the compositor's actual layout,
// group and locks instead of guessing keysyms from a US keyboard.
class Keyboard {
public:
    using Apply = std::function<void(Edit)>;
    Keyboard(Client &client, Apply apply) : client_(client), apply_(std::move(apply)) {}
    Keyboard(const Keyboard &) = delete;
    ~Keyboard();
    void reset();
    void keymap(int fd, uint32_t bytes);
    void modifiers(uint32_t depressed, uint32_t latched, uint32_t locked, uint32_t group);
    void repeatInfo(int32_t rate, int32_t delay);
    bool key(uint32_t code, uint32_t state);
    void stop() { next_ = Clock::time_point::max(); }
    void repeat();
    Clock::time_point next() const { return next_; }
private:
    bool filter(uint32_t code, bool release);
    Client &client_;
    Apply apply_;
    Keys keys_;
    xkb_context *context_ = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    xkb_keymap *map_ = nullptr;
    xkb_state *state_ = nullptr;
    uint32_t mask_ = 0, repeating_ = 0;
    std::chrono::milliseconds period_{0}, delay_{0};
    Clock::time_point next_ = Clock::time_point::max();
};
} // namespace prelude::global
