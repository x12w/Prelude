#pragma once
#include <wayland-client.h>

struct wl_cursor_theme;
namespace prelude {
// All Wayland panels bind a version 4 seat. Only events addressed to the
// current overlay may affect its selection. Coordinates stay logical.
class PanelInput {
public:
    struct Target {
        virtual void motion(int x, int y) = 0;
        virtual bool press(int x, int y) = 0;
        virtual void release(int x, int y) = 0;
        virtual void page(bool next) = 0;
    protected:
        ~Target() = default;
    };
    explicit PanelInput(Target &target) : target_(target) {}
    PanelInput(const PanelInput &) = delete;
    void listen(wl_seat *seat);
    void show(wl_surface *surface, wl_compositor *compositor, wl_shm *shm);
    void hide();
    void clear();

private:
    Target &target_;
    wl_seat *seat_ = nullptr;
    wl_pointer *pointer_ = nullptr;
    wl_touch *touch_ = nullptr;
    wl_compositor *compositor_ = nullptr;
    wl_shm *shm_ = nullptr;
    wl_cursor_theme *cursors_ = nullptr;
    wl_surface *cursor_ = nullptr, *surface_ = nullptr;
    bool inside_ = false, down_ = false;
    int32_t touchId_ = -1;
    int x_ = 0, y_ = 0;
    double scroll_ = 0;
    void capabilities(uint32_t caps);
    void setCursor(uint32_t serial);
    void move(wl_fixed_t x, wl_fixed_t y);
    void leave();
    void finish(bool cancel);
};
} // namespace prelude
