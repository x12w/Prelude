#pragma once
#include <cstdint>
#include <functional>
#include <string_view>
#include <wayland-client.h>

struct ext_background_effect_manager_v1;
struct ext_background_effect_surface_v1;
struct org_kde_kwin_blur_manager;
struct org_kde_kwin_blur;

namespace prelude {
// A single effect object per surface. Prefer the standard protocol, whose
// capabilities can change without the global being removed.
class PanelBlur {
public:
    explicit PanelBlur(std::function<void()> changed);
    PanelBlur(const PanelBlur &) = delete;
    ~PanelBlur();
    void global(wl_registry *registry, uint32_t id, std::string_view type);
    void remove(uint32_t id);
    bool available() const;
    void apply(wl_compositor *compositor, wl_surface *surface, int width, int height, int radius);
    void clear();

private:
    std::function<void()> changed_;
    wl_surface *surface_ = nullptr;
    int width_ = 0, height_ = 0, radius_ = 0;
#ifdef PRELUDE_EXT_BLUR
    ext_background_effect_manager_v1 *manager_ = nullptr;
    ext_background_effect_surface_v1 *effect_ = nullptr;
    uint32_t id_ = 0;
    bool capable_ = false;
#endif
#ifdef PRELUDE_KWIN_BLUR
    org_kde_kwin_blur_manager *kdeManager_ = nullptr;
    org_kde_kwin_blur *kdeEffect_ = nullptr;
    uint32_t kdeId_ = 0;
#endif
};
} // namespace prelude
