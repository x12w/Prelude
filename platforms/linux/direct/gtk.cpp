// GTK 3 and GTK 4 differ in the client surface and event APIs. Both
// delegate dead keys, Compose and direct input to GtkIMContextSimple.
#include "client.h"
#include "client/prelude-gtk-popup.h"
#include <gtk/gtk.h>
#include <gtk/gtkimmodule.h>
#include <algorithm>
#include <cstring>
#include <utility>

namespace {
using namespace prelude::direct;
#if GTK_MAJOR_VERSION >= 4
using Target = GtkWidget;
using Event = GdkEvent;
#else
using Target = GdkWindow;
using Event = GdkEventKey;
#endif

struct State;
struct PreludeContext {
    GtkIMContextSimple parent;
    State *state;
};
struct PreludeContextClass { GtkIMContextSimpleClass parent; };
G_DEFINE_DYNAMIC_TYPE(PreludeContext, prelude_context, GTK_TYPE_IM_CONTEXT_SIMPLE)

GtkIMContextClass *base() { return GTK_IM_CONTEXT_CLASS(prelude_context_parent_class); }

struct State {
    GtkIMContext *context;
    Client client;
    Target *target = nullptr;
    GtkWidget *window = nullptr, *canvas = nullptr;
    GdkRectangle cursor{0, 0, 1, 1};
    guint timer = 0;
    bool focused = false, usePreedit = true;
    std::string draft;
    int caret = 0;

    explicit State(GtkIMContext *ic) : context(ic) {
        client.onTerminalFocus([this](Edit edit) {
            // Skip the popover fade when the TUI is already painting.
            g_object_ref(context);
            if (window) gtk_widget_set_visible(window, false);
            apply(std::move(edit));
            g_object_unref(context);
        });
    }
    ~State() { setTarget(nullptr, false); }

    void hide() {
        if (timer) g_source_remove(std::exchange(timer, 0));
        if (!window) return;
#if GTK_MAJOR_VERSION >= 4
        gtk_popover_popdown(GTK_POPOVER(window));
#else
        gtk_widget_hide(window);
#endif
    }
    void clearDraft(bool notify) {
        if (draft.empty()) return;
        draft.clear();
        caret = 0;
        // Handlers may query or reset us synchronously. Invalidate first
        // and never signal from GObject finalization.
        if (notify) {
            g_object_ref(context);
            g_signal_emit_by_name(context, "preedit-changed");
            g_signal_emit_by_name(context, "preedit-end");
            g_object_unref(context);
        }
    }
    void reset(bool notify = true) {
        client.reset();
        hide();
        clearDraft(notify);
    }
    void setTarget(Target *next, bool notify = true) {
        reset(notify);
        if (window) {
#if GTK_MAJOR_VERSION >= 4
            if (gtk_widget_get_parent(window)) gtk_widget_unparent(window);
#else
            gtk_widget_destroy(window);
#endif
            g_object_unref(window);
            canvas = window = nullptr;
        }
        auto **slot = reinterpret_cast<gpointer *>(&target);
        if (target) g_object_remove_weak_pointer(G_OBJECT(target), slot);
        target = next;
        if (target) g_object_add_weak_pointer(G_OBJECT(target), slot);
    }
    bool allowed() const {
        if (!target || !focused) return false;
        GtkInputPurpose purpose = GTK_INPUT_PURPOSE_FREE_FORM;
        GtkInputHints hints = GTK_INPUT_HINT_NONE;
        g_object_get(context, "input-purpose", &purpose, "input-hints", &hints, nullptr);
        if (purpose == GTK_INPUT_PURPOSE_PASSWORD || purpose == GTK_INPUT_PURPOSE_PIN) return false;
#if GTK_MAJOR_VERSION >= 4
        if (hints & GTK_INPUT_HINT_PRIVATE) return false;
        if (GTK_IS_TEXT(target) && !gtk_text_get_visibility(GTK_TEXT(target))) return false;
        if (GTK_IS_ENTRY(target) && !gtk_entry_get_visibility(GTK_ENTRY(target))) return false;
#else
        gpointer widget = nullptr;
        gdk_window_get_user_data(target, &widget);
        if (GTK_IS_ENTRY(widget) && !gtk_entry_get_visibility(GTK_ENTRY(widget))) return false;
#endif
        return true;
    }
    void motion(int x, int y) {
        if (client.hover(x, y)) gtk_widget_queue_draw(canvas);
    }

    void create() {
        canvas = gtk_drawing_area_new();
#if GTK_MAJOR_VERSION >= 4
        window = gtk_popover_new();
        g_object_ref_sink(window);
        gtk_widget_set_focusable(window, false);
        gtk_popover_set_autohide(GTK_POPOVER(window), false);
        gtk_popover_set_has_arrow(GTK_POPOVER(window), false);
        gtk_widget_set_halign(window, GTK_ALIGN_START);
        gtk_widget_add_css_class(window, "prelude-input");
        auto *display = gtk_widget_get_display(target);
        if (!g_object_get_data(G_OBJECT(display), "prelude-input-css")) {
            auto *css = gtk_css_provider_new();
            const char *rule = "popover.prelude-input, popover.prelude-input > contents {"
                               "box-shadow:none; background:transparent; margin:0; padding:0; border:none; }";
#if GTK_CHECK_VERSION(4, 12, 0)
            gtk_css_provider_load_from_string(css, rule);
#else
            gtk_css_provider_load_from_data(css, rule, -1);
#endif
            gtk_style_context_add_provider_for_display(display, GTK_STYLE_PROVIDER(css),
                                                      GTK_STYLE_PROVIDER_PRIORITY_APPLICATION);
            g_object_set_data_full(G_OBJECT(display), "prelude-input-css", css, g_object_unref);
        }
        gtk_popover_set_child(GTK_POPOVER(window), canvas);
        gtk_widget_set_parent(window, target);
        gtk_drawing_area_set_draw_func(GTK_DRAWING_AREA(canvas),
            [](GtkDrawingArea *, cairo_t *cr, int, int, gpointer ptr) {
                static_cast<State *>(ptr)->client.paint(cr);
            }, this, nullptr);
        auto *move = gtk_event_controller_motion_new();
        g_signal_connect(move, "motion", G_CALLBACK(+[](GtkEventControllerMotion *, double x, double y, State *s) {
            s->motion(x, y);
        }), this);
        g_signal_connect(move, "leave", G_CALLBACK(+[](GtkEventControllerMotion *, State *s) {
            s->motion(-1, -1);
        }), this);
        gtk_widget_add_controller(canvas, move);
        auto *click = gtk_gesture_click_new();
        gtk_gesture_single_set_button(GTK_GESTURE_SINGLE(click), GDK_BUTTON_PRIMARY);
        g_signal_connect(click, "pressed", G_CALLBACK(+[](GtkGestureClick *, int, double x, double y, State *s) {
            s->client.press(x, y);
        }), this);
        g_signal_connect(click, "released", G_CALLBACK(+[](GtkGestureClick *, int, double x, double y, State *s) {
            if (s->allowed()) s->apply(s->client.click(x, y));
        }), this);
        gtk_widget_add_controller(canvas, GTK_EVENT_CONTROLLER(click));
        auto *scroll = gtk_event_controller_scroll_new(static_cast<GtkEventControllerScrollFlags>(
            GTK_EVENT_CONTROLLER_SCROLL_VERTICAL | GTK_EVENT_CONTROLLER_SCROLL_DISCRETE));
        g_signal_connect(scroll, "scroll", G_CALLBACK(+[](GtkEventControllerScroll *, double, double dy, State *s) -> gboolean {
            return dy && s->allowed() && s->apply(s->client.page(dy > 0));
        }), this);
        gtk_widget_add_controller(canvas, scroll);
#else
        window = gtk_window_new(GTK_WINDOW_POPUP);
        g_object_ref_sink(window);
        gtk_window_set_accept_focus(GTK_WINDOW(window), false);
        gtk_window_set_type_hint(GTK_WINDOW(window), GDK_WINDOW_TYPE_HINT_COMBO);
        gtk_widget_set_app_paintable(window, true);
        if (auto *visual = gdk_screen_get_rgba_visual(gtk_widget_get_screen(window)))
            gtk_widget_set_visual(window, visual);
        gtk_container_add(GTK_CONTAINER(window), canvas);
        gtk_widget_add_events(canvas, GDK_POINTER_MOTION_MASK | GDK_LEAVE_NOTIFY_MASK |
                              GDK_BUTTON_PRESS_MASK | GDK_BUTTON_RELEASE_MASK | GDK_SCROLL_MASK);
        g_signal_connect(canvas, "draw", G_CALLBACK(+[](GtkWidget *, cairo_t *cr, State *s) -> gboolean {
            prelude::gtk3Paint(s->window, cr, &s->client);
            return TRUE;
        }), this);
        g_signal_connect(canvas, "motion-notify-event", G_CALLBACK(+[](GtkWidget *, GdkEventMotion *e, State *s) -> gboolean {
            s->motion(e->x, e->y);
            return TRUE;
        }), this);
        g_signal_connect(canvas, "leave-notify-event", G_CALLBACK(+[](GtkWidget *, GdkEventCrossing *, State *s) -> gboolean {
            s->motion(-1, -1);
            return TRUE;
        }), this);
        g_signal_connect(canvas, "button-press-event", G_CALLBACK(+[](GtkWidget *, GdkEventButton *e, State *s) -> gboolean {
            return e->button == GDK_BUTTON_PRIMARY && s->client.press(e->x, e->y);
        }), this);
        g_signal_connect(canvas, "button-release-event", G_CALLBACK(+[](GtkWidget *, GdkEventButton *e, State *s) -> gboolean {
            return e->button == GDK_BUTTON_PRIMARY && s->allowed() && s->apply(s->client.click(e->x, e->y));
        }), this);
        g_signal_connect(canvas, "scroll-event", G_CALLBACK(+[](GtkWidget *, GdkEventScroll *e, State *s) -> gboolean {
            return s->allowed() && s->apply(s->client.page(e->direction == GDK_SCROLL_DOWN));
        }), this);
        gtk_widget_realize(window);
        gdk_window_set_transient_for(gtk_widget_get_window(window), target);
#endif
    }
    void position() {
        if (!window || !target) return;
        cursor.width = std::max(cursor.width, 1);
        cursor.height = std::max(cursor.height, 1);
#if GTK_MAJOR_VERSION >= 4
        prelude::gtkPlacePopup(window, target, cursor, client.width(), client.height());
        gtk_popover_set_pointing_to(GTK_POPOVER(window), &cursor);
        gtk_popover_popup(GTK_POPOVER(window));
#else
        prelude::gtkPlacePopup(window, target, cursor, client.width(), client.height(), [this] { display(); });
#endif
    }
    void display() {
        if (!allowed()) { hide(); return; }
        gboolean dark = false;
        g_object_get(gtk_settings_get_default(), "gtk-application-prefer-dark-theme", &dark, nullptr);
        if (!client.layout(prelude::gtkWorkArea(target).width, dark)) { hide(); return; }
        if (!window) create();
#if GTK_MAJOR_VERSION >= 4
        prelude::gtkSizePopup(window, canvas, client.width(), client.height(), client.indicator());
#else
        gtk_widget_set_size_request(canvas, client.width(), client.height());
#endif
        position();
        gtk_widget_queue_draw(canvas);
        if (!timer) timer = g_timeout_add(160, [](gpointer ptr) -> gboolean {
            auto *s = static_cast<State *>(ptr);
            g_object_ref(s->context);
            if (s->allowed()) s->apply(s->client.refresh());
            else s->reset();
            const bool active = s->timer != 0;
            g_object_unref(s->context);
            return active;
        }, this);
    }
    bool apply(std::optional<Edit> edit) {
        if (!edit || !allowed()) return false;
        if (!usePreedit) edit->preedit.clear();
        g_object_ref(context);
        const bool wasActive = !draft.empty();
        const int nextCaret = edit->preedit.empty() ? 0 : edit->caret;
        if (draft != edit->preedit || caret != nextCaret) {
            draft = edit->preedit;
            caret = nextCaret;
            if (!wasActive && !draft.empty()) g_signal_emit_by_name(context, "preedit-start");
            g_signal_emit_by_name(context, "preedit-changed");
            if (wasActive && draft.empty()) g_signal_emit_by_name(context, "preedit-end");
        }
        if (!edit->commit.empty() && allowed())
            g_signal_emit_by_name(context, "commit", edit->commit.c_str());
        display();
        g_object_unref(context);
        return edit->handled;
    }
};

State *state(GtkIMContext *ic) { return reinterpret_cast<PreludeContext *>(ic)->state; }

void prelude_context_init(PreludeContext *ic) {
    ic->state = new State(GTK_IM_CONTEXT(ic));
}
void prelude_context_class_finalize(PreludeContextClass *) {}

void prelude_context_class_init(PreludeContextClass *type) {
    auto *klass = GTK_IM_CONTEXT_CLASS(type);
    G_OBJECT_CLASS(type)->finalize = [](GObject *obj) {
        delete state(GTK_IM_CONTEXT(obj));
        G_OBJECT_CLASS(prelude_context_parent_class)->finalize(obj);
    };
#if GTK_MAJOR_VERSION >= 4
    klass->set_client_widget = [](GtkIMContext *ic, GtkWidget *widget) {
        state(ic)->setTarget(widget);
        if (base()->set_client_widget) base()->set_client_widget(ic, widget);
    };
#else
    klass->set_client_window = [](GtkIMContext *ic, GdkWindow *window) {
        state(ic)->setTarget(window);
        if (base()->set_client_window) base()->set_client_window(ic, window);
    };
#endif
    klass->focus_in = [](GtkIMContext *ic) {
        state(ic)->focused = true;
        if (base()->focus_in) base()->focus_in(ic);
    };
    klass->focus_out = [](GtkIMContext *ic) {
        state(ic)->focused = false;
        state(ic)->reset();
        if (base()->focus_out) base()->focus_out(ic);
    };
    klass->reset = [](GtkIMContext *ic) {
        state(ic)->reset();
        if (base()->reset) base()->reset(ic);
    };
    klass->set_use_preedit = [](GtkIMContext *ic, gboolean enabled) {
        state(ic)->usePreedit = enabled;
        if (!enabled) state(ic)->clearDraft(true);
        if (base()->set_use_preedit) base()->set_use_preedit(ic, enabled);
    };
    klass->set_cursor_location = [](GtkIMContext *ic, GdkRectangle *area) {
        auto *s = state(ic);
        if (area && std::memcmp(area, &s->cursor, sizeof(*area))) {
            s->cursor = *area;
            if (s->timer) s->position();
        }
    };
    klass->get_preedit_string = [](GtkIMContext *ic, gchar **str, PangoAttrList **attrs, gint *cursor) {
        const auto *s = state(ic);
        if (s->draft.empty()) {
            base()->get_preedit_string(ic, str, attrs, cursor);
            return;
        }
        if (str) *str = g_strdup(s->draft.c_str());
        if (cursor) *cursor = s->caret;
        if (attrs) {
            *attrs = pango_attr_list_new();
            pango_attr_list_insert(*attrs, pango_attr_underline_new(PANGO_UNDERLINE_SINGLE));
        }
    };
    klass->filter_keypress = [](GtkIMContext *ic, Event *e) -> gboolean {
        auto *s = state(ic);
        if (s->allowed()) {
#if GTK_MAJOR_VERSION >= 4
            auto sym = gdk_key_event_get_keyval(e);
            auto mask = gdk_event_get_modifier_state(e);
            bool release = gdk_event_get_event_type(e) == GDK_KEY_RELEASE;
#else
            auto sym = e->keyval;
            auto mask = e->state;
            bool release = e->type == GDK_KEY_RELEASE;
#endif
            gchar *pending = nullptr;
            base()->get_preedit_string(ic, &pending, nullptr, nullptr);
            bool compose = pending && *pending;
            g_free(pending);
            if (!compose && s->apply(s->client.key(sym, mask, release))) return TRUE;
        } else s->reset();
        return base()->filter_keypress(ic, e);
    };
}
} // namespace

extern "C" {
#if GTK_MAJOR_VERSION >= 4
G_MODULE_EXPORT void g_io_im_prelude_load(GIOModule *module) {
    g_type_module_use(G_TYPE_MODULE(module));
    prelude_context_register_type(G_TYPE_MODULE(module));
    g_io_extension_point_implement(GTK_IM_MODULE_EXTENSION_POINT_NAME, prelude_context_get_type(),
                                   "prelude-local", 0);
}
G_MODULE_EXPORT void g_io_im_prelude_unload(GIOModule *module) { g_type_module_unuse(G_TYPE_MODULE(module)); }
#else
G_MODULE_EXPORT void im_module_init(GTypeModule *module) {
    g_type_module_use(module);
    prelude_context_register_type(module);
}
G_MODULE_EXPORT void im_module_exit() {}
G_MODULE_EXPORT GtkIMContext *im_module_create(const gchar *name) {
    if (g_strcmp0(name, "prelude-local") != 0) return nullptr;
    return GTK_IM_CONTEXT(g_object_new(prelude_context_get_type(), nullptr));
}
G_MODULE_EXPORT void im_module_list(const GtkIMContextInfo ***contexts, gint *count) {
    static const GtkIMContextInfo info{"prelude-local", "Prelude", "", "", ""};
    static const GtkIMContextInfo *items[]{&info};
    *contexts = items;
    *count = G_N_ELEMENTS(items);
}
#endif
}
