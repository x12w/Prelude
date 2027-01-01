#pragma once
#include <gio/gio.h>

namespace prelude::global {
// Read the desktop preference once per session, never from the focused
// application's custom stylesheet. Neither a portal nor a bus is required.
class Palette {
public:
    Palette();
    ~Palette();
    Palette(const Palette &) = delete;
    bool dark() const;
private:
    GSettings *settings_ = nullptr;
    bool plasma_ = false;
};
} // namespace prelude::global
