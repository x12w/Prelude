#include "panel_input.h"
#include <cmath>
#include <linux/input-event-codes.h>
#include <utility>
#include <wayland-cursor.h>

namespace prelude {
void PanelInput::listen(wl_seat *seat) {
    seat_ = seat;
    static const wl_seat_listener listener{
        [](void *p, wl_seat *, uint32_t caps) { static_cast<PanelInput *>(p)->capabilities(caps); },
        [](void *, wl_seat *, const char *) {}};
    wl_seat_add_listener(seat_, &listener, this);
}

void PanelInput::show(wl_surface *surface, wl_compositor *compositor, wl_shm *shm) {
    surface_ = surface;
    compositor_ = compositor;
    shm_ = shm;
}

void PanelInput::hide() {
    surface_ = nullptr;
    inside_ = down_ = false;
    scroll_ = 0;
    touchId_ = -1;
}

void PanelInput::clear() {
    hide();
    capabilities(0);
    if (cursor_) wl_surface_destroy(std::exchange(cursor_, nullptr));
    if (cursors_) wl_cursor_theme_destroy(std::exchange(cursors_, nullptr));
}

void PanelInput::setCursor(uint32_t serial) {
    if (!cursors_) cursors_ = wl_cursor_theme_load(nullptr, 24, shm_);
    if (!cursors_) return;
    auto *cursor = wl_cursor_theme_get_cursor(cursors_, "left_ptr");
    if (!cursor || !cursor->image_count) return;
    if (!cursor_) cursor_ = wl_compositor_create_surface(compositor_);
    auto *image = cursor->images[0];
    wl_pointer_set_cursor(pointer_, serial, cursor_, image->hotspot_x, image->hotspot_y);
    wl_surface_attach(cursor_, wl_cursor_image_get_buffer(image), 0, 0);
    wl_surface_damage_buffer(cursor_, 0, 0, image->width, image->height);
    wl_surface_commit(cursor_);
}

void PanelInput::move(wl_fixed_t x, wl_fixed_t y) {
    x_ = wl_fixed_to_int(x);
    y_ = wl_fixed_to_int(y);
    target_.motion(x_, y_);
}

void PanelInput::finish(bool cancel) {
    touchId_ = -1;
    if (std::exchange(down_, false)) target_.release(cancel ? -1 : x_, cancel ? -1 : y_);
}

void PanelInput::leave() {
    inside_ = false;
    scroll_ = 0;
    if (touchId_ < 0) {
        finish(true);
        target_.motion(-1, -1);
    }
}

void PanelInput::capabilities(uint32_t caps) {
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !pointer_) {
        pointer_ = wl_seat_get_pointer(seat_);
        static const wl_pointer_listener listener = [] {
            wl_pointer_listener l{};
            l.enter = [](void *p, wl_pointer *, uint32_t serial, wl_surface *s, wl_fixed_t x, wl_fixed_t y) {
                auto &self = *static_cast<PanelInput *>(p);
                self.inside_ = s && s == self.surface_;
                if (self.inside_) {
                    self.setCursor(serial);
                    if (self.touchId_ < 0) self.move(x, y);
                }
            };
            l.leave = [](void *p, wl_pointer *, uint32_t, wl_surface *s) {
                auto &self = *static_cast<PanelInput *>(p);
                if (s && s == self.surface_) self.leave();
            };
            l.motion = [](void *p, wl_pointer *, uint32_t, wl_fixed_t x, wl_fixed_t y) {
                auto &self = *static_cast<PanelInput *>(p);
                if (self.inside_ && self.touchId_ < 0) self.move(x, y);
            };
            l.button = [](void *p, wl_pointer *, uint32_t, uint32_t, uint32_t button, uint32_t state) {
                auto &self = *static_cast<PanelInput *>(p);
                if (!self.inside_ || button != BTN_LEFT || self.touchId_ >= 0) return;
                if (state == WL_POINTER_BUTTON_STATE_PRESSED)
                    self.down_ = self.target_.press(self.x_, self.y_);
                else self.finish(false);
            };
            l.axis = [](void *p, wl_pointer *, uint32_t, uint32_t axis, wl_fixed_t value) {
                auto &self = *static_cast<PanelInput *>(p);
                if (!self.inside_ || axis != WL_POINTER_AXIS_VERTICAL_SCROLL) return;
                self.scroll_ += wl_fixed_to_double(value);
                if (std::abs(self.scroll_) >= 10) self.target_.page(std::exchange(self.scroll_, 0) > 0);
            };
            return l;
        }();
        wl_pointer_add_listener(pointer_, &listener, this);
    } else if (!(caps & WL_SEAT_CAPABILITY_POINTER) && pointer_) {
        wl_pointer_release(std::exchange(pointer_, nullptr));
        if (inside_) leave();
    }
    if ((caps & WL_SEAT_CAPABILITY_TOUCH) && !touch_) {
        touch_ = wl_seat_get_touch(seat_);
        static const wl_touch_listener listener = [] {
            wl_touch_listener l{};
            l.down = [](void *p, wl_touch *, uint32_t, uint32_t, wl_surface *s, int32_t id,
                        wl_fixed_t x, wl_fixed_t y) {
                auto &self = *static_cast<PanelInput *>(p);
                if (!s || s != self.surface_ || self.down_) return;
                self.move(x, y);
                self.down_ = self.target_.press(self.x_, self.y_);
                if (self.down_) self.touchId_ = id;
            };
            l.up = [](void *p, wl_touch *, uint32_t, uint32_t, int32_t id) {
                auto &self = *static_cast<PanelInput *>(p);
                if (self.touchId_ == id) self.finish(false);
            };
            l.motion = [](void *p, wl_touch *, uint32_t, int32_t id, wl_fixed_t x, wl_fixed_t y) {
                auto &self = *static_cast<PanelInput *>(p);
                if (self.touchId_ == id) self.move(x, y);
            };
            l.frame = [](void *, wl_touch *) {};
            l.cancel = [](void *p, wl_touch *) {
                auto &self = *static_cast<PanelInput *>(p);
                if (self.touchId_ >= 0) self.finish(true);
            };
            return l;
        }();
        wl_touch_add_listener(touch_, &listener, this);
    } else if (!(caps & WL_SEAT_CAPABILITY_TOUCH) && touch_) {
        wl_touch_release(std::exchange(touch_, nullptr));
        if (touchId_ >= 0) finish(true);
    }
}
} // namespace prelude
