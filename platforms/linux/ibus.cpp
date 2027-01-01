#include <ibus.h>
#include <glib-unix.h>
#include <algorithm>
#include <cstdio>
#include <memory>
#define XK(name) IBUS_KEY_##name
#include "keys.h"
#include "terminal_focus.h"

namespace {
constexpr char SERVICE[] = "org.freedesktop.IBus.Prelude";
PreludeResources *resources = nullptr;

struct State {
    PreludeSession *session = prelude_create(resources, 0);
    LinuxKeys keys;
    EnglishAnchor english;
    uint64_t shown = 0;
    int privacy = PRE_NORMAL;
    bool focused = false;
    bool terminal = false;
    bool sentInline = false;
    guint timeout = 0;
    guint prediction = 0;
    guint terminalEvent = 0;
    std::unique_ptr<TerminalFocusWatch> watch;
    void stopWatch() {
        if (terminalEvent) { g_source_remove(terminalEvent); terminalEvent = 0; }
        watch.reset();
    }
    void stopPrediction() {
        if (prediction) {
            g_source_remove(prediction);
            prediction = 0;
            prelude_unwatch_predictions(session);
        }
    }
    void stopNotice() {
        if (timeout) { g_source_remove(timeout); timeout = 0; }
    }
    ~State() { stopWatch(); stopPrediction(); stopNotice(); prelude_destroy(session); }
};

struct PreludeEngine { IBusEngine parent; State *state; };
struct PreludeEngineClass { IBusEngineClass parent; };
G_DEFINE_TYPE(PreludeEngine, prelude_engine, IBUS_TYPE_ENGINE)

State &get(IBusEngine *engine) {
    return *reinterpret_cast<PreludeEngine *>(engine)->state;
}

Surrounding surrounding(IBusEngine *engine) {
    auto &state = get(engine);
    if (state.privacy != PRE_NORMAL || !prelude_can_context(state.session) || !(engine->client_capabilities & IBUS_CAP_SURROUNDING_TEXT)) return {};
    IBusText *text = nullptr;
    guint cursor = 0, anchor = 0;
    ibus_engine_get_surrounding_text(engine, &text, &cursor, &anchor);
    if (!text || !text->text) return {};
    const guint end = std::min(cursor, anchor);
    if (end > ibus_text_get_length(text)) return {};
    const char *first = g_utf8_offset_to_pointer(text->text, end > 64 ? end-64 : 0);
    const char *last = g_utf8_offset_to_pointer(first, std::min(end, 64u));
    return {std::string(first, last), end, true, cursor != anchor};
}

void render(IBusEngine *engine, bool deliver, bool modeChanged = false, bool resultsOnly = false) {
    auto &state = get(engine);
    state.stopNotice();
    PreludeView v{};
    prelude_view(state.session, &v);
    const bool pending = prelude_prediction_pending(state.session);
    if (!pending) state.shown = v.revision;
    if (deliver && *v.commit) {
        auto revision = v.revision;
        const char *raw = nullptr;
        const int change = prelude_english_edit(state.session, &raw);
        if (change >= PRE_EN_APPEND && *raw) {
            const std::string prefix(raw);
            const bool replace = change == PRE_EN_REPLACE;
            if (!state.focused || !state.english.matches(surrounding(engine), prefix, replace)) {
                prelude_reset(state.session);
                render(engine, false);
                return;
            }
            if (replace) {
                ibus_engine_delete_surrounding_text(engine, -int(prefix.size()), prefix.size());
                if (!prelude_view(state.session, &v) || v.revision != revision) return;
            }
        }
        ibus_engine_commit_text(engine, ibus_text_new_from_string(v.commit));
        if (!prelude_view(state.session, &v) || v.revision != revision) return;
        prelude_acknowledge(state.session,revision);
    }
    const int pageSize = prelude_page_size(state.session);
    const bool inPanel = v.composing && prelude_panel_preedit(state.session);
    const bool showInline = v.composing && !inPanel;
    if (state.sentInline != showInline || (showInline && !resultsOnly)) {
        state.sentInline = showInline;
        auto *preedit = ibus_text_new_from_string(showInline ? v.preedit : "");
        if (showInline)
            ibus_text_append_attribute(preedit, IBUS_ATTR_TYPE_UNDERLINE, IBUS_ATTR_UNDERLINE_SINGLE, 0, -1);
        ibus_engine_update_preedit_text_with_mode(engine, preedit, showInline ? v.cursor : 0,
                                                  showInline, IBUS_ENGINE_PREEDIT_CLEAR);
    }
    if (inPanel && !prelude_choosing_method(state.session)) {
        std::string title(v.preedit);
        title.insert(g_utf8_offset_to_pointer(v.preedit, v.cursor) - v.preedit, "│");
        if (!pending && v.total > pageSize)
            title += "  " + std::to_string(v.page+1) + "/" + std::to_string((v.total+pageSize-1)/pageSize);
        ibus_engine_update_auxiliary_text(engine, ibus_text_new_from_string(title.c_str()), TRUE);
    }
    // Retain the previous lookup table without changing its click revision.
    if (pending) return;
    if (v.count) {
        auto *table = ibus_lookup_table_new(pageSize, v.highlighted, TRUE, FALSE);
        ibus_lookup_table_set_orientation(table, IBUS_ORIENTATION_HORIZONTAL);
        for (int i = 0; i < v.count; ++i) {
            if (v.mode == PRE_ENGLISH_PREDICT && !prelude_choosing_method(state.session))
                ibus_lookup_table_append_label(table, ibus_text_new_from_string(""));
            ibus_lookup_table_append_candidate(table, ibus_text_new_from_string(label(v, i).c_str()));
        }
        ibus_engine_update_lookup_table(engine, table, TRUE);
    } else {
        ibus_engine_hide_lookup_table(engine);
    }
    if (prelude_choosing_method(state.session)) {
        std::string title = panelLabel(state.session, "全部输入法");
        if (v.total > pageSize) title += "  " + std::to_string(v.page+1) + "/" +
            std::to_string((v.total+pageSize-1)/pageSize);
        ibus_engine_update_auxiliary_text(engine, ibus_text_new_from_string(title.c_str()), TRUE);
    } else if (inPanel) {
        return;
    } else if (v.total > pageSize) {
        std::string page = std::to_string(v.page+1) + "/" +
                           std::to_string((v.total+pageSize-1)/pageSize);
        ibus_engine_update_auxiliary_text(engine, ibus_text_new_from_string(page.c_str()), TRUE);
    } else if (modeChanged && !v.composing) {
        ibus_engine_update_auxiliary_text(engine, ibus_text_new_from_string(modeName(v, state.session).c_str()), TRUE);
        state.timeout = g_timeout_add(750, [](gpointer user) -> gboolean {
            auto *engine = IBUS_ENGINE(user);
            get(engine).timeout = 0;
            ibus_engine_hide_auxiliary_text(engine);
            return G_SOURCE_REMOVE;
        }, engine);
    } else {
        ibus_engine_hide_auxiliary_text(engine);
    }
}

void watchPrediction(IBusEngine *engine) {
    auto &state = get(engine);
    if (state.prediction || !state.focused) return;
    int fd = prelude_watch_predictions(resources, state.session);
    if (fd < 0) return;
    state.prediction = g_unix_fd_add(fd, G_IO_IN, [](int, GIOCondition, gpointer data) -> gboolean {
        auto *engine = IBUS_ENGINE(data);
        auto &state = get(engine);
        if (state.focused && state.privacy != PRE_SECURE && prelude_collect_prediction(state.session))
            render(engine, false, false, true);
        return G_SOURCE_CONTINUE;
    }, engine);
    if (!state.prediction) prelude_unwatch_predictions(state.session);
}

void reset(IBusEngine *engine) {
    auto &state = get(engine);
    state.keys = {};
    prelude_reset(state.session);
    render(engine, false);
}

void contentType(IBusEngine *engine, guint purpose, guint hints) {
    auto &state = get(engine);
    const bool secure = purpose == IBUS_INPUT_PURPOSE_PASSWORD || purpose == IBUS_INPUT_PURPOSE_PIN ||
                        purpose == IBUS_INPUT_PURPOSE_DIGITS || purpose == IBUS_INPUT_PURPOSE_NUMBER ||
                        purpose == IBUS_INPUT_PURPOSE_PHONE;
    const int privacy = secure ? PRE_SECURE : (hints & IBUS_INPUT_HINT_PRIVATE) ? PRE_PRIVATE : PRE_NORMAL;
    if (state.privacy != privacy) {
        state.privacy = privacy;
        state.keys = {};
        prelude_privacy(state.session, privacy);
        state.stopPrediction();
        render(engine, false);
    }
}

gboolean keyEvent(IBusEngine *engine, guint sym, guint, guint mask) {
    auto &state = get(engine);
    if (prelude_tui_focused()) {
        if (!state.terminal) reset(engine);
        state.terminal = true;
        return FALSE;
    }
    state.terminal = false;
    if (state.privacy == PRE_SECURE) return FALSE;
    const bool release = mask & IBUS_RELEASE_MASK;
    if (release && sym != IBUS_KEY_Shift_L && sym != IBUS_KEY_Shift_R) return FALSE;
    prelude_privacy(state.session,state.privacy);
#ifdef PRELUDE_GUI
    if (!release && sym==IBUS_KEY_F10 && (mask & ~0x12u)==5u) {
        state.keys.shift=0;
        gchar path[]=PRELUDE_GUI;
        gchar *args[]={path,nullptr};
        return g_spawn_async(nullptr,args,nullptr,G_SPAWN_DEFAULT,nullptr,nullptr,nullptr,nullptr);
    }
#endif
    PreludeView before{};
    prelude_view(state.session, &before);
    if (before.mode == PRE_PINYIN && sym >= IBUS_KEY_a && sym <= IBUS_KEY_z) watchPrediction(engine);
    bool typing = prelude_english_edit(state.session, nullptr) == PRE_EN_TYPING;
    prepareContext(state.session, state.english, sym, mask, release, [engine] { return surrounding(engine); });
    if (!state.keys.dispatch(state.session, sym, mask & ~IBUS_RELEASE_MASK, release)) {
        if (typing && !release && state.focused && sym == IBUS_KEY_BackSpace && !(mask & ~0x12u) &&
            state.english.erased(state.session, surrounding(engine))) {
            // Forwarding the raw key makes GTK reset the input method.
            // Ask for the one verified ASCII deletion and consume the key.
            ibus_engine_delete_surrounding_text(engine, -1, 1);
            render(engine, false);
            return TRUE;
        }
        if (!release && !before.composing &&
            !(sym >= IBUS_KEY_Shift_L && sym <= IBUS_KEY_Hyper_R)) reset(engine);
        return FALSE;
    }
    PreludeView now{};
    prelude_view(state.session, &now);
    render(engine, true, now.mode != before.mode || now.punctuation != before.punctuation);
    return TRUE;
}

template<unsigned key> void navigate(IBusEngine *engine) {
    // These events belong to the visible table. Hardware navigation keys
    // instead go through keyEvent and can wait for the new spelling.
    auto &state = get(engine);
    if (!prelude_prediction_pending(state.session) && prelude_key(state.session, key, 0))
        render(engine, false);
}

void prelude_engine_init(PreludeEngine *self) { self->state = new State; }

void prelude_engine_class_init(PreludeEngineClass *cls) {
    G_OBJECT_CLASS(cls)->finalize = [](GObject *object) {
        delete reinterpret_cast<PreludeEngine *>(object)->state;
        G_OBJECT_CLASS(prelude_engine_parent_class)->finalize(object);
    };
    auto *base = IBUS_ENGINE_CLASS(cls);
    base->process_key_event = keyEvent;
    base->set_content_type = contentType;
    base->enable = [](IBusEngine *engine) {
        if (get(engine).privacy == PRE_NORMAL && prelude_can_context(get(engine).session))
            ibus_engine_get_surrounding_text(engine, nullptr, nullptr, nullptr);
    };
    base->disable = [](IBusEngine *engine) {
        auto &state = get(engine);
        if (state.focused && state.privacy == PRE_NORMAL && prelude_key(state.session, PRE_CLOSE, 0))
            render(engine, true);
        state.stopPrediction();
        reset(engine);
    };
    base->reset = reset;
    base->focus_out = [](IBusEngine *engine) {
        auto &state = get(engine);
        state.focused = false;
        state.stopWatch();
        state.stopPrediction();
        reset(engine);
    };
    base->focus_in = [](IBusEngine *engine) {
        guint purpose = 0, hints = 0;
        ibus_engine_get_content_type(engine, &purpose, &hints);
        contentType(engine, purpose, hints);
        reset(engine);
        auto &state = get(engine);
        state.focused = true;
        if (!state.watch) {
            state.watch = std::make_unique<TerminalFocusWatch>();
            if (state.watch->fd() >= 0) {
                state.terminalEvent = g_unix_fd_add(state.watch->fd(), G_IO_IN,
                    [](int, GIOCondition, gpointer data) -> gboolean {
                        auto *engine = IBUS_ENGINE(data);
                        auto &state = get(engine);
                        if (state.watch->claimed() && state.focused) reset(engine);
                        return G_SOURCE_CONTINUE;
                    }, engine);
            }
        }
    };
    base->page_up = navigate<PRE_PAGE_UP>;
    base->page_down = navigate<PRE_PAGE_DOWN>;
    base->cursor_up = navigate<PRE_UP>;
    base->cursor_down = navigate<PRE_DOWN>;
    base->candidate_clicked = [](IBusEngine *engine, guint index, guint button, guint) {
        auto &state = get(engine);
        if (button == 1 && index < PRE_PAGE_SIZE &&
            prelude_choose(state.session, state.shown, index)) render(engine, true);
    };
}
} // namespace

int main() {
    ibus_init();
    std::unique_ptr<PreludeResources, decltype(&prelude_unload)> data(prelude_load_user(PRELUDE_DATA_DIR,nullptr), prelude_unload);
    if (!data) {
        std::fprintf(stderr, "Cannot load Prelude resources in %s\n", PRELUDE_DATA_DIR);
        return 1;
    }
    resources = data.get();
    auto *bus = ibus_bus_new();
    if (!ibus_bus_is_connected(bus)) { g_object_unref(bus); return 1; }
    g_signal_connect(bus, "disconnected", G_CALLBACK(ibus_quit), nullptr);
    auto *factory = ibus_factory_new(ibus_bus_get_connection(bus));
    ibus_factory_add_engine(factory, "prelude", prelude_engine_get_type());
    const auto result = ibus_bus_request_name(bus, SERVICE, IBUS_BUS_NAME_FLAG_DO_NOT_QUEUE);
    if (result == IBUS_BUS_REQUEST_NAME_REPLY_PRIMARY_OWNER) ibus_main();
    g_object_unref(factory);
    g_object_unref(bus);
    return result == IBUS_BUS_REQUEST_NAME_REPLY_PRIMARY_OWNER ? 0 : 1;
}
