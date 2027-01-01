#include "panel_scale.h"
#ifdef PRELUDE_FRACTIONAL
#include "fractional-client.h"
#include "viewporter-client.h"
#endif
#include <algorithm>
#include <cmath>
#include <utility>

namespace prelude {
PanelScale::PanelScale(std::function<void()> changed) : changed_(std::move(changed)) {}
PanelScale::~PanelScale() {
    clear();
#ifdef PRELUDE_FRACTIONAL
    if (manager_) wp_fractional_scale_manager_v1_destroy(manager_);
    if (porter_) wp_viewporter_destroy(porter_);
#endif
}

void PanelScale::global([[maybe_unused]] wl_registry *registry, [[maybe_unused]] uint32_t id,
                        [[maybe_unused]] std::string_view type) {
#ifdef PRELUDE_FRACTIONAL
    if (type == "wp_fractional_scale_manager_v1" && !manager_) {
        managerId_ = id;
        manager_ = static_cast<wp_fractional_scale_manager_v1 *>(
            wl_registry_bind(registry, id, &wp_fractional_scale_manager_v1_interface, 1));
    } else if (type == "wp_viewporter" && !porter_) {
        porterId_ = id;
        porter_ = static_cast<wp_viewporter *>(wl_registry_bind(registry, id, &wp_viewporter_interface, 1));
    }
#endif
}

void PanelScale::remove([[maybe_unused]] uint32_t id) {
#ifdef PRELUDE_FRACTIONAL
    if (id != managerId_ && id != porterId_) return;
    const bool active = viewport_ != nullptr;
    clear();
    if (id == managerId_ && manager_) wp_fractional_scale_manager_v1_destroy(std::exchange(manager_, nullptr));
    if (id == porterId_ && porter_) wp_viewporter_destroy(std::exchange(porter_, nullptr));
    if (active) changed_();
#endif
}

void PanelScale::attach([[maybe_unused]] wl_surface *surface) {
#ifdef PRELUDE_FRACTIONAL
    if (!manager_ || !porter_) return;
    scale_ = wp_fractional_scale_manager_v1_get_fractional_scale(manager_, surface);
    viewport_ = wp_viewporter_get_viewport(porter_, surface);
    if (!scale_ || !viewport_) { clear(); return; }
    static const wp_fractional_scale_v1_listener listener{
        [](void *data, wp_fractional_scale_v1 *, uint32_t numerator) {
            auto &self = *static_cast<PanelScale *>(data);
            if (numerator < 60 || numerator > 480) return;
            if (std::exchange(self.numerator_, numerator) != numerator) self.changed_();
        }};
    wp_fractional_scale_v1_add_listener(scale_, &listener, this);
#endif
}

bool PanelScale::available() const {
#ifdef PRELUDE_FRACTIONAL
    return manager_ && porter_;
#else
    return false;
#endif
}

bool PanelScale::hasPreferredScale() const {
#ifdef PRELUDE_FRACTIONAL
    return viewport_ && numerator_ != 0;
#else
    return false;
#endif
}

void PanelScale::clear() {
#ifdef PRELUDE_FRACTIONAL
    if (scale_) wp_fractional_scale_v1_destroy(std::exchange(scale_, nullptr));
    if (viewport_) wp_viewport_destroy(std::exchange(viewport_, nullptr));
    numerator_ = 0;
#endif
}

void PanelScale::integer(int32_t value) {
    const int next = std::clamp(value, 1, 4);
    if (std::exchange(fallback_, next) == next) return;
#ifdef PRELUDE_FRACTIONAL
    if (numerator_) return;
#endif
    changed_();
}

PanelScale::Pixels PanelScale::configure(wl_surface *surface, int width, int height) const {
#ifdef PRELUDE_FRACTIONAL
    if (viewport_ && numerator_) {
        // The protocol uses 120ths. The viewporter maps the rounded physical
        // buffer back to the original logical extent, including at 125/150%.
        const double ratio = numerator_ / 120.;
        wl_surface_set_buffer_scale(surface, 1);
        wp_viewport_set_destination(viewport_, width, height);
        return {int(std::lround(width * ratio)), int(std::lround(height * ratio)), ratio};
    }
#endif
    wl_surface_set_buffer_scale(surface, fallback_);
    return {width * fallback_, height * fallback_, double(fallback_)};
}
} // namespace prelude
