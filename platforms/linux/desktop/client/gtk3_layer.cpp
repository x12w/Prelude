#ifdef PRELUDE_FRACTIONAL
#include "prelude-gtk-popup.h"
#include <memory>
#include "panel_buffer.h"
#include "panel_scale.h"
#include <gdk/gdkwayland.h>
#include <algorithm>
#include <array>

namespace prelude {
namespace {
// The GTK 3 renderer picks an integer buffer scale. Resampling its text
// in the compositor blurs the panel. Never put a viewport on a GDK-owned
// surface, which would change the meaning of every buffer GTK submits.
struct Surface {
    GtkWidget *widget;
    wl_surface *parent;
    wl_registry *registry;
    wl_compositor *compositor = nullptr;
    wl_subcompositor *children = nullptr;
    wl_shm *shm = nullptr;
    wl_surface *layer = nullptr;
    wl_subsurface *child = nullptr;
    PanelScale scale{[this] { redraw(); }};
    std::array<PanelBuffer<Surface>, 3> frames;
    bool shown = false, pending = false;

    Surface(GtkWidget *popup, wl_surface *window, wl_display *display)
        : widget(popup), parent(window), registry(wl_display_get_registry(display)) {
        // GDK dispatches the default queue. Do not roundtrip or dispatch
        // nested application events while handling a key or a draw signal.
        static const wl_registry_listener listener{
            [](void *p, wl_registry *r, uint32_t id, const char *type, uint32_t version) {
                static_cast<Surface *>(p)->bind(r, id, type, version);
            },
            [](void *p, wl_registry *, uint32_t id) { static_cast<Surface *>(p)->scale.remove(id); }};
        wl_registry_add_listener(registry, &listener, this);
    }
    ~Surface() {
        scale.clear();
        if (child) wl_subsurface_destroy(child);
        if (layer) wl_surface_destroy(layer);
        if (shm) wl_shm_destroy(shm);
        if (children) wl_subcompositor_destroy(children);
        if (compositor) wl_compositor_destroy(compositor);
        wl_registry_destroy(registry);
    }
    void bind(wl_registry *r, uint32_t id, std::string_view type, uint32_t version) {
        if (type == "wl_compositor" && !compositor && version >= 4)
            compositor = static_cast<wl_compositor *>(wl_registry_bind(r, id, &wl_compositor_interface, 4));
        else if (type == "wl_shm" && !shm)
            shm = static_cast<wl_shm *>(wl_registry_bind(r, id, &wl_shm_interface, 1));
        else if (type == "wl_subcompositor" && !children)
            children = static_cast<wl_subcompositor *>(wl_registry_bind(r, id, &wl_subcompositor_interface, 1));
        else scale.global(r, id, type);
        if (layer || !compositor || !children || !shm || !scale.available()) return;
        layer = wl_compositor_create_surface(compositor);
        child = wl_subcompositor_get_subsurface(children, layer, parent);
        // Default synchronized mode swaps the two images atomically with
        // GTK's next commit. An empty input region leaves all events to GTK.
        auto *empty = wl_compositor_create_region(compositor);
        wl_surface_set_input_region(layer, empty);
        wl_region_destroy(empty);
        scale.attach(layer);
        // wlroots only publishes a preferred scale after a subsurface is
        // mapped. A transparent pixel keeps GTK's fallback visible until then.
        if (frames[0].allocate(this, shm, 1, 1)) frames[0].present(layer);
        else wl_surface_commit(layer);
        redraw();
    }
    void redraw() { gtk_widget_queue_draw(widget); }
    void released(PanelBuffer<Surface> &frame) {
        frame.busy = false;
        if (pending) redraw();
    }
    bool paint(int width, int height, const Gtk3Painter &render) {
        pending = false;
        // Stay mapped at integer ratios as well, so the next output
        // change still reaches us when the panel crosses monitors.
        if (scale.hasPreferredScale()) {
            auto frame = std::ranges::find_if(frames, [](auto &f) { return !f.busy; });
            if (frame == frames.end()) {
                pending = true;
                return shown;
            }
            const auto [w, h, ratio] = scale.configure(layer, width, height);
            if (frame->allocate(this, shm, w, h) && render(frame->pixels, w, h, w * 4, ratio)) {
                frame->present(layer);
                shown = true;
                return true;
            }
        }
        if (shown) {
            wl_surface_attach(layer, nullptr, 0, 0);
            wl_surface_commit(layer);
            shown = false;
        }
        return false;
    }
};

} // namespace

bool gtk3Layer(GtkWidget *popup, int width, int height, const Gtk3Painter &paint) {
    // A GTK 3 popup may remap with a different wl_surface whenever its
    // anchor or size changes. Keep the listener lifetime tied to the map.
    using Layer = std::unique_ptr<Surface>;
    constexpr auto key = "prelude-gtk3-layer";
    auto *slot = static_cast<Layer *>(g_object_get_data(G_OBJECT(popup), key));
    if (!paint) {
        if (slot) slot->reset();
        return false;
    }
    auto *window = gtk_widget_get_window(popup);
    if (!window || !GDK_IS_WAYLAND_WINDOW(window)) return false;
    auto *parent = gdk_wayland_window_get_wl_surface(window);
    if (!parent) return false;
    if (!slot) {
        slot = new Layer;
        g_object_set_data_full(G_OBJECT(popup), key, slot, [](gpointer p) { delete static_cast<Layer *>(p); });
        g_signal_connect(popup, "unmap", G_CALLBACK(+[](GtkWidget *, Layer *layer) { layer->reset(); }), slot);
    }
    if (!*slot || (*slot)->parent != parent)
        *slot = std::make_unique<Surface>(popup, parent,
            gdk_wayland_display_get_wl_display(gdk_window_get_display(window)));
    return (*slot)->paint(width, height, paint);
}
} // namespace prelude
#endif
