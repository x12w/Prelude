#pragma once
#include <cstdint>
#include <functional>
#include <string_view>
#include <wayland-client.h>

struct wp_fractional_scale_manager_v1;
struct wp_fractional_scale_v1;
struct wp_viewporter;
struct wp_viewport;

namespace prelude {
// Preserve logical hit regions and cursor coordinates when a monitor uses
// fractional scaling. Only the pixel buffer changes with the output.
class PanelScale {
public:
    struct Pixels {
        int width, height;
        double ratio;
    };
    explicit PanelScale(std::function<void()> changed);
    PanelScale(const PanelScale &) = delete;
    ~PanelScale();
    void global(wl_registry *registry, uint32_t id, std::string_view type);
    void remove(uint32_t id);
    void attach(wl_surface *surface);
    bool hasPreferredScale() const;
    bool available() const;
    void clear();
    void integer(int32_t value);
    Pixels configure(wl_surface *surface, int width, int height) const;
private:
    std::function<void()> changed_;
    int fallback_ = 1;
#ifdef PRELUDE_FRACTIONAL
    wp_fractional_scale_manager_v1 *manager_ = nullptr;
    wp_viewporter *porter_ = nullptr;
    uint32_t managerId_ = 0, porterId_ = 0;
    wp_fractional_scale_v1 *scale_ = nullptr;
    wp_viewport *viewport_ = nullptr;
    uint32_t numerator_ = 0;
#endif
};
} // namespace prelude
