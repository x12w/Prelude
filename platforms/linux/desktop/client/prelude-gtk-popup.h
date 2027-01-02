#pragma once
#include "prelude-popup.h"
#include <gtk/gtk.h>
#include <functional>
#include <utility>

namespace prelude {
#if GTK_MAJOR_VERSION >= 4
using GtkTarget = GtkWidget;
#else
using GtkTarget = GdkWindow;
#ifdef PRELUDE_FRACTIONAL
using Gtk3Painter = std::function<bool(void *, int, int, int, double)>;
bool gtk3Layer(GtkWidget *popup, int width, int height, const Gtk3Painter &paint);
#endif

// Both a direct client and a compatibility panel provide the same two
// drawing operations. A null panel releases our layer before GTK draws
// a different engine. The callback is consumed within the draw signal.
template<class Panel>
bool gtk3Paint(GtkWidget *popup, cairo_t *cr, const Panel *panel) {
#ifdef PRELUDE_FRACTIONAL
    if (!panel) {
        gtk3Layer(popup, 0, 0, {});
        return false;
    }
    if (gtk3Layer(popup, panel->width(), panel->height(),
                  [panel](void *pixels, int w, int h, int stride, double ratio) {
                      return panel->paint(pixels, w, h, stride, ratio);
                  })) {
        cairo_set_operator(cr, CAIRO_OPERATOR_CLEAR);
        cairo_paint(cr);
        return true;
    }
#else
    (void)popup;
    if (!panel) return false;
#endif
    panel->paint(cr);
    return true;
}
#endif

inline Extent gtkWorkArea(GtkTarget *target) {
    GdkRectangle area{0, 0, 752, 0};
#if GTK_MAJOR_VERSION >= 4
    auto *native = target ? gtk_widget_get_native(target) : nullptr;
    if (auto *surface = native ? gtk_native_get_surface(native) : nullptr) {
        if (auto *monitor = gdk_display_get_monitor_at_surface(gdk_surface_get_display(surface), surface))
            gdk_monitor_get_geometry(monitor, &area);
    }
#else
    if (target) {
        if (auto *monitor = gdk_display_get_monitor_at_window(gdk_window_get_display(target), target))
            gdk_monitor_get_workarea(monitor, &area);
    }
#endif
    return {area.width, area.height};
}

#if GTK_MAJOR_VERSION >= 4
inline void gtkSizePopup(GtkWidget *popup, GtkWidget *child, int width, int height, bool indicator) {
    // GTK can still have a pending allocation for the previous overlay.
    // Invalidate the child *before* the next popup, including on a short
    // English -> Chinese switch where the height stays exactly the same.
    int oldWidth, oldHeight;
    gtk_widget_get_size_request(child, &oldWidth, &oldHeight);
    if (oldWidth == width && oldHeight == height) return;
    gtk_widget_set_size_request(child, width, height);
    if (indicator) {
        gtk_widget_queue_resize(popup);
        if (gtk_widget_get_mapped(popup)) gtk_popover_present(GTK_POPOVER(popup));
    }
}

inline void gtkPlacePopup(GtkWidget *popup, GtkTarget *target, const GdkRectangle &caret,
                          int width, int height) {
    // GtkPopover slides perpendicular to the preferred direction.
    const bool side = besideCaret({width, height}, {caret.width, caret.height}, gtkWorkArea(target));
    gtk_popover_set_position(GTK_POPOVER(popup), side ? GTK_POS_RIGHT : GTK_POS_BOTTOM);
}
#else
inline void gtkPlacePopup(GtkWidget *popup, GtkTarget *target, const GdkRectangle &caret,
                          int width, int height, std::function<void()> refresh) {
    auto *surface = gtk_widget_get_window(popup);
    if (!surface) return;
    // GTK 3 keeps the initial popup positioner's slide offset. Changing
    // the scale can shrink the screen without moving the editor's caret.
    // Recompute both layout and anchor even when no key event arrives.
    struct Placement {
        GdkRectangle last{};
        std::function<void()> refresh;
    };
    constexpr auto key = "prelude-gtk3-placement";
    auto *state = static_cast<Placement *>(g_object_get_data(G_OBJECT(popup), key));
    if (!state) {
        state = new Placement{{}, std::move(refresh)};
        g_object_set_data_full(G_OBJECT(popup), key, state, [](gpointer p) { delete static_cast<Placement *>(p); });
        g_signal_connect_object(gtk_widget_get_screen(popup), "monitors-changed",
            G_CALLBACK(+[](GdkScreen *, GtkWidget *widget) {
                if (!gtk_widget_get_mapped(widget)) return;
                auto *p = static_cast<Placement *>(g_object_get_data(G_OBJECT(widget), key));
                p->last = {};
                p->refresh();
            }), popup, GConnectFlags{});
    }
    if (gtk_widget_get_mapped(popup)) {
        if (gdk_rectangle_equal(&caret, &state->last) && gdk_window_get_width(surface) == width &&
            gdk_window_get_height(surface) == height) return;
        gtk_widget_hide(popup);
    }
    state->last = caret;
    const bool side = besideCaret({width, height}, {caret.width, caret.height}, gtkWorkArea(target));
    const auto flip = side ? GDK_ANCHOR_FLIP_X : GDK_ANCHOR_FLIP_Y;
    gtk_window_resize(GTK_WINDOW(popup), width, height);
    gdk_window_move_to_rect(surface, &caret,
                            side ? GDK_GRAVITY_EAST : GDK_GRAVITY_SOUTH_WEST,
                            side ? GDK_GRAVITY_WEST : GDK_GRAVITY_NORTH_WEST,
                            static_cast<GdkAnchorHints>(flip | GDK_ANCHOR_SLIDE_X | GDK_ANCHOR_SLIDE_Y),
                            0, 0);
    gtk_widget_show_all(popup);
}
#endif
} // namespace prelude
