#include "panel_blur.h"
#ifdef PRELUDE_EXT_BLUR
#include "effect-client.h"
#endif
#ifdef PRELUDE_KWIN_BLUR
#include "blur-client.h"
#endif
#include <cmath>
#include <utility>

namespace prelude {
PanelBlur::PanelBlur(std::function<void()> changed) : changed_(std::move(changed)) {}

PanelBlur::~PanelBlur() {
    clear();
#ifdef PRELUDE_EXT_BLUR
    if (manager_) ext_background_effect_manager_v1_destroy(manager_);
#endif
#ifdef PRELUDE_KWIN_BLUR
    if (kdeManager_) org_kde_kwin_blur_manager_destroy(kdeManager_);
#endif
}

void PanelBlur::global([[maybe_unused]] wl_registry *registry, [[maybe_unused]] uint32_t id,
                       [[maybe_unused]] std::string_view type) {
#ifdef PRELUDE_EXT_BLUR
    if (type == "ext_background_effect_manager_v1" && !manager_) {
        const bool previously = available();
        clear();
        id_ = id;
        manager_ = static_cast<ext_background_effect_manager_v1 *>(
            wl_registry_bind(registry, id, &ext_background_effect_manager_v1_interface, 1));
        static const ext_background_effect_manager_v1_listener listener{
            [](void *p, ext_background_effect_manager_v1 *, uint32_t flags) {
                auto &self = *static_cast<PanelBlur *>(p);
                const bool blur = flags & EXT_BACKGROUND_EFFECT_MANAGER_V1_CAPABILITY_BLUR;
                if (std::exchange(self.capable_, blur) != blur) self.changed_();
            }};
        ext_background_effect_manager_v1_add_listener(manager_, &listener, this);
        if (previously) changed_();
    }
#endif
#ifdef PRELUDE_KWIN_BLUR
    if (type == "org_kde_kwin_blur_manager" && !kdeManager_) {
        kdeId_ = id;
        kdeManager_ = static_cast<org_kde_kwin_blur_manager *>(
            wl_registry_bind(registry, id, &org_kde_kwin_blur_manager_interface, 1));
        if (available()) changed_();
    }
#endif
}

void PanelBlur::remove([[maybe_unused]] uint32_t id) {
#ifdef PRELUDE_EXT_BLUR
    if (id == id_ && manager_) {
        clear();
        capable_ = false;
        ext_background_effect_manager_v1_destroy(std::exchange(manager_, nullptr));
        changed_();
    }
#endif
#ifdef PRELUDE_KWIN_BLUR
    if (id == kdeId_ && kdeManager_) {
        if (kdeEffect_) clear();
        org_kde_kwin_blur_manager_destroy(std::exchange(kdeManager_, nullptr));
        changed_();
    }
#endif
}

bool PanelBlur::available() const {
#ifdef PRELUDE_EXT_BLUR
    if (manager_) return capable_;
#endif
#ifdef PRELUDE_KWIN_BLUR
    return kdeManager_ != nullptr;
#else
    return false;
#endif
}

void PanelBlur::clear() {
#ifdef PRELUDE_EXT_BLUR
    if (effect_) ext_background_effect_surface_v1_destroy(std::exchange(effect_, nullptr));
#endif
#ifdef PRELUDE_KWIN_BLUR
    if (kdeEffect_) {
        org_kde_kwin_blur_manager_unset(kdeManager_, surface_);
        org_kde_kwin_blur_release(std::exchange(kdeEffect_, nullptr));
    }
#endif
    surface_ = nullptr;
}

void PanelBlur::apply(wl_compositor *compositor, wl_surface *surface, int width, int height, int radius) {
    if (!available() || !surface) return clear();
    if (surface_ != surface) clear();
    if (surface_ && width_ == width && height_ == height && radius_ == radius) return;
    // Use logical, surface-local units even when the backing buffer is scaled.
    auto *region = wl_compositor_create_region(compositor);
    wl_region_add(region, 0, radius, width, height - 2 * radius);
    for (int y = 0; y < radius; ++y) {
        const double d = radius - y - .5;
        const int x = std::ceil(radius - std::sqrt(radius * radius - d * d));
        wl_region_add(region, x, y, width - 2 * x, 1);
        wl_region_add(region, x, height - y - 1, width - 2 * x, 1);
    }
#ifdef PRELUDE_EXT_BLUR
    if (manager_) {
        if (!effect_) effect_ = ext_background_effect_manager_v1_get_background_effect(manager_, surface);
        ext_background_effect_surface_v1_set_blur_region(effect_, region);
    }
#endif
#ifdef PRELUDE_KWIN_BLUR
    if (kdeManager_
#ifdef PRELUDE_EXT_BLUR
        && !manager_
#endif
    ) {
        if (!kdeEffect_) kdeEffect_ = org_kde_kwin_blur_manager_create(kdeManager_, surface);
        org_kde_kwin_blur_set_region(kdeEffect_, region);
        org_kde_kwin_blur_commit(kdeEffect_);
    }
#endif
    wl_region_destroy(region);
    surface_ = surface;
    width_ = width;
    height_ = height;
    radius_ = radius;
}
} // namespace prelude
