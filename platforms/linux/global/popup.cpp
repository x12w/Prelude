#include "popup.h"
#include "input-method-client.h"
#include "input-method-unstable-v2-client.h"
// A layer-shell protocol parameter is named "namespace".
#define namespace scope
#include "layer-shell-client.h"
#undef namespace
#include <algorithm>
#include <cstdlib>
#include <utility>

namespace prelude::global {
Popup::Popup(Client &client, Changed changed) : client_(client), changed_(std::move(changed)) {
    const auto *version = std::getenv("KDE_SESSION_VERSION");
    legacyKWin_ = version && std::string_view(version) == "5";
}
void Popup::global(wl_registry *registry, uint32_t id, std::string_view type) {
    scale_.global(registry, id, type);
    if (type == "zwlr_layer_shell_v1" && !shell_) {
        shell_ = static_cast<zwlr_layer_shell_v1 *>(wl_registry_bind(registry, id, &zwlr_layer_shell_v1_interface, 1));
        shellId_ = id;
    }
}
void Popup::remove(uint32_t id) {
    scale_.remove(id);
    if (shell_ && id == shellId_) {
        if (layer_) hide();
        zwlr_layer_shell_v1_destroy(std::exchange(shell_, nullptr));
        placement_ = Placement::Probing;
    }
}

// Older compositors may accept a popup but never map it. A bottom layer
// must never take keyboard focus. Only try it if neither the caret rectangle
// nor an output event arrived.
bool Popup::needsFallback() {
    if (!popup_ || !shell_ || placement_ != Placement::Probing || Clock::now() - requested_ < 280ms)
        return false;
    placement_ = Placement::Bottom;
    hide();
    return true;
}
void Popup::listen(wl_seat *seat) { input_.listen(seat); }
void Popup::clear() {
    hide();
    input_.clear();
    if (shell_) zwlr_layer_shell_v1_destroy(std::exchange(shell_, nullptr));
}

void Popup::hide() {
    pending_ = false;
    input_.hide();
    scale_.clear();
    configured_ = false;
    if (layer_) zwlr_layer_surface_v1_destroy(std::exchange(layer_, nullptr));
    if (overlay_) zwp_input_panel_surface_v1_destroy(std::exchange(overlay_, nullptr));
    if (popup_) zwp_input_popup_surface_v2_destroy(std::exchange(popup_, nullptr));
    if (surface_) wl_surface_destroy(std::exchange(surface_, nullptr));
    for (auto &frame : frames_) if (!frame.busy) frame.reset();
}

void Popup::show(wl_compositor *compositor, wl_shm *shm, zwp_input_panel_v1 *panel, zwp_input_method_v2 *method) {
    if (!client_.layout(752, false)) return hide();
    // KWin 5.27 flips a tall v1 overlay above the caret even when it
    // extends past the top of the screen. v1 supplies no cursor geometry
    // to the IME. Keep vertical lists fully visible on a non-focusable
    // layer, leaving switch notices and horizontal lists at the caret.
    const bool bottom = shell_ && (placement_ == Placement::Bottom ||
                                   (panel && legacyKWin_ && client_.verticalList()));
    if (surface_ && bottom != (layer_ != nullptr)) hide();
    if (!surface_) {
        shm_ = shm;
        surface_ = wl_compositor_create_surface(compositor);
        static const wl_surface_listener listener{
            [](void *p, wl_surface *, wl_output *) {
                auto &self = *static_cast<Popup *>(p);
                if (self.popup_) self.placement_ = Placement::Caret;
            },
            [](void *, wl_surface *, wl_output *) {},
            [](void *data, wl_surface *, int32_t value) { static_cast<Popup *>(data)->scale_.integer(value); },
            [](void *, wl_surface *, uint32_t) {}};
        wl_surface_add_listener(surface_, &listener, this);
        input_.show(surface_, compositor, shm);
        scale_.attach(surface_);
        if (panel && !bottom) {
            overlay_ = zwp_input_panel_v1_get_input_panel_surface(panel, surface_);
            zwp_input_panel_surface_v1_set_overlay_panel(overlay_);
        } else if (bottom) {
            layer_ = zwlr_layer_shell_v1_get_layer_surface(shell_, surface_, nullptr,
                ZWLR_LAYER_SHELL_V1_LAYER_OVERLAY, "prelude");
            static const zwlr_layer_surface_v1_listener layerListener{
                [](void *p, zwlr_layer_surface_v1 *layer, uint32_t serial, uint32_t, uint32_t) {
                    auto &self = *static_cast<Popup *>(p);
                    zwlr_layer_surface_v1_ack_configure(layer, serial);
                    if (!std::exchange(self.configured_, true)) self.paint();
                },
                [](void *p, zwlr_layer_surface_v1 *) { static_cast<Popup *>(p)->hide(); }};
            zwlr_layer_surface_v1_add_listener(layer_, &layerListener, this);
            zwlr_layer_surface_v1_set_anchor(layer_, ZWLR_LAYER_SURFACE_V1_ANCHOR_BOTTOM);
            zwlr_layer_surface_v1_set_margin(layer_, 0, 0, 48, 0);
            zwlr_layer_surface_v1_set_size(layer_, client_.width(), client_.height());
            wl_surface_commit(surface_);
            return;
        } else {
            requested_ = Clock::now();
            popup_ = zwp_input_method_v2_get_input_popup_surface(method, surface_);
            // Positioning and keeping the popup in the work area are compositor duties.
            static const zwp_input_popup_surface_v2_listener popupListener{
                [](void *p, zwp_input_popup_surface_v2 *, int32_t, int32_t, int32_t, int32_t) {
                    static_cast<Popup *>(p)->placement_ = Placement::Caret;
                }};
            zwp_input_popup_surface_v2_add_listener(popup_, &popupListener, this);
        }
    }
    paint();
}

void Popup::paint() {
    if (!surface_ || (layer_ && !configured_)) return;
    if (layer_) zwlr_layer_surface_v1_set_size(layer_, client_.width(), client_.height());
    auto frame = std::ranges::find_if(frames_, [](auto &f) { return !f.busy; });
    pending_ = frame == frames_.end();
    if (pending_) return;
    const auto [w, h, scale] = scale_.configure(surface_, client_.width(), client_.height());
    if (!frame->allocate(this, shm_, w, h) || !client_.paint(frame->pixels, w, h, w * 4, scale)) return hide();
    frame->present(surface_);
}

void Popup::released(PanelBuffer<Popup> &frame) {
    frame.busy = false;
    if (pending_) paint();
    else if (!visible()) frame.reset();
}
void Popup::motion(int x, int y) {
    if (!pending_ && visible() && client_.hover(x, y)) paint();
}
bool Popup::press(int x, int y) { return !pending_ && client_.press(x, y); }
void Popup::release(int x, int y) { changed_(client_.click(pending_ ? -1 : x, y)); }
void Popup::page(bool next) { if (!pending_) changed_(client_.page(next)); }
} // namespace prelude::global
