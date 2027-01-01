// A thin IBus engine for desktops that only accept IBus, GNOME above all.
// The shell draws the candidates. The words come from prelude-local.
#include "client.h"
#include <ibus.h>
#include <algorithm>
#include <cstdio>
#include <memory>
#include <utility>

namespace prelude::direct {
namespace {
constexpr char Service[] = "org.freedesktop.IBus.PreludeLocal";

struct Engine { IBusEngine parent; };
struct EngineClass { IBusEngineClass parent; };
G_DEFINE_TYPE(Engine, engine, IBUS_TYPE_ENGINE)

// IBus makes one engine per field or one for all, as configured. Only the
// focused one receives keys, so a single session and connection is enough.
struct Session {
    Client client{true};
    IBusEngine *focus = nullptr;
    std::string draft, before;
    int caret = 0;
    bool secret = false, discreet = false, fresh = true, table = false, note = false;
    guint timer = 0;
    Session() { client.onTerminalFocus([this](const Edit &edit) { apply(edit); }); }

    void hide() {
        if (timer) g_source_remove(std::exchange(timer, 0));
        if (!focus) return;
        if (std::exchange(table, false)) ibus_engine_hide_lookup_table(focus);
        if (std::exchange(note, false)) ibus_engine_hide_auxiliary_text(focus);
    }
    void clear() {
        client.clear();
        hide();
        if (focus && !draft.empty()) ibus_engine_hide_preedit_text(focus);
        draft.clear();
        caret = 0;
        fresh = true;
    }
    void enter(IBusEngine *engine) {
        if (focus == engine) return;
        leave(focus);
        focus = engine;
        before.clear();
        guint purpose = 0, hints = 0;
        ibus_engine_get_content_type(engine, &purpose, &hints);
        content(purpose, hints);
        // Ask the field to report its text from now on.
        ibus_engine_get_surrounding_text(engine, nullptr, nullptr, nullptr);
    }
    void leave(IBusEngine *engine) {
        if (!engine || focus != engine) return;
        clear();
        focus = nullptr;
    }
    void content(guint purpose, guint hints) {
        const bool hidden = purpose == IBUS_INPUT_PURPOSE_PASSWORD || purpose == IBUS_INPUT_PURPOSE_PIN;
        if (hidden && !secret) clear();
        secret = hidden;
        discreet = hints & IBUS_INPUT_HINT_PRIVATE;
    }
    std::string surrounding() const {
        if (discreet || !(focus->client_capabilities & IBUS_CAP_SURROUNDING_TEXT)) return {};
        IBusText *text = nullptr;
        guint cursor = 0, anchor = 0;
        ibus_engine_get_surrounding_text(focus, &text, &cursor, &anchor);
        std::string result;
        const guint end = std::min(cursor, anchor);
        if (text && text->text && end <= ibus_text_get_length(text)) {
            const char *first = g_utf8_offset_to_pointer(text->text, end > 200 ? end - 200 : 0);
            const char *last = g_utf8_offset_to_pointer(first, std::min(end, 200u));
            result.assign(first, last);
            if (const auto line = result.rfind('\n'); line != result.npos) result.erase(0, line + 1);
        }
        return result;
    }
    bool key(IBusEngine *engine, guint sym, guint mask) {
        enter(engine);
        if (secret) return false;
        const bool release = mask & IBUS_RELEASE_MASK;
        if (!release && draft.empty() && sym > 32 && sym < 127) {
            auto text = surrounding();
            if (fresh || text != before) client.context(text);
            before = std::move(text);
            fresh = false;
        }
        const auto edit = client.key(sym, mask & 0x1c0000ff, release);
        if (!edit) return false;
        apply(*edit);
        // A lone Shift changes mode on release, but its press reached the
        // application. Other handled releases belong to the client.
        if (release && (sym == IBUS_KEY_Shift_L || sym == IBUS_KEY_Shift_R)) return false;
        return edit->handled;
    }
    void apply(const Edit &edit) {
        if (!focus) return;
        if (!edit.commit.empty()) {
            ibus_engine_commit_text(focus, ibus_text_new_from_string(edit.commit.c_str()));
            fresh = true;
        }
        if (edit.preedit != draft || edit.caret != caret) {
            draft = edit.preedit;
            caret = edit.caret;
            auto *text = ibus_text_new_from_string(draft.c_str());
            if (!draft.empty()) ibus_text_append_attribute(text, IBUS_ATTR_TYPE_UNDERLINE, IBUS_ATTR_UNDERLINE_SINGLE, 0, -1);
            ibus_engine_update_preedit_text_with_mode(focus, text, guint(caret), !draft.empty(), IBUS_ENGINE_PREEDIT_CLEAR);
        }
        if (!edit.commit.empty() && !discreet) client.delivered();
        show();
    }
    void show() {
        if (!client.layout(1 << 14, false)) return hide();
        const auto list = client.listing();
        if (!list.items.empty()) {
            auto *table = ibus_lookup_table_new(guint(std::clamp(int(list.items.size()), 1, 16)), 0, TRUE, FALSE);
            ibus_lookup_table_set_orientation(table, list.vertical ? IBUS_ORIENTATION_VERTICAL : IBUS_ORIENTATION_HORIZONTAL);
            for (const auto &item : list.items) {
                ibus_lookup_table_append_label(table, ibus_text_new_from_string(item.label.c_str()));
                ibus_lookup_table_append_candidate(table, ibus_text_new_from_string(item.text.c_str()));
            }
            ibus_lookup_table_set_cursor_pos(table, guint(std::clamp(list.selected, 0, int(list.items.size()) - 1)));
            ibus_engine_update_lookup_table(focus, table, TRUE);
            this->table = true;
        } else if (std::exchange(this->table, false)) {
            ibus_engine_hide_lookup_table(focus);
        }
        // The field already shows the spelling when it is drawn in place.
        std::string title = draft.empty() ? list.title : "";
        if (!title.empty() && list.caret >= 0) title.insert(std::min(size_t(list.caret), title.size()), "│");
        if (list.pages > 1) title += (title.empty() ? "" : "  ") + std::to_string(list.page + 1) + "/" + std::to_string(list.pages);
        if (!title.empty()) {
            ibus_engine_update_auxiliary_text(focus, ibus_text_new_from_string(title.c_str()), TRUE);
            note = true;
        } else if (std::exchange(note, false)) {
            ibus_engine_hide_auxiliary_text(focus);
        }
        if (!timer) timer = g_timeout_add(160, [](gpointer self) -> gboolean {
            auto &s = *static_cast<Session *>(self);
            if (const auto edit = s.client.refresh()) s.apply(*edit);
            return G_SOURCE_CONTINUE;
        }, this);
    }
};
Session *session = nullptr;

void act(IBusEngine *engine, std::optional<Edit> edit) {
    if (edit && session->focus == engine) session->apply(*edit);
}

void engine_init(Engine *) {}
void engine_class_init(EngineClass *type) {
    G_OBJECT_CLASS(type)->dispose = [](GObject *object) {
        session->leave(IBUS_ENGINE(object));
        G_OBJECT_CLASS(engine_parent_class)->dispose(object);
    };
    auto *base = IBUS_ENGINE_CLASS(type);
    base->process_key_event = [](IBusEngine *engine, guint sym, guint, guint mask) -> gboolean {
        return session->key(engine, sym, mask);
    };
    base->set_content_type = [](IBusEngine *engine, guint purpose, guint hints) {
        if (session->focus == engine) session->content(purpose, hints);
    };
    base->focus_in = [](IBusEngine *engine) { session->enter(engine); };
    base->focus_out = [](IBusEngine *engine) { session->leave(engine); };
    base->enable = [](IBusEngine *engine) { ibus_engine_get_surrounding_text(engine, nullptr, nullptr, nullptr); };
    base->disable = [](IBusEngine *engine) { session->leave(engine); };
    base->reset = [](IBusEngine *engine) { if (session->focus == engine) session->clear(); };
    base->page_up = [](IBusEngine *engine) { act(engine, session->client.page(false)); };
    base->page_down = [](IBusEngine *engine) { act(engine, session->client.page(true)); };
    base->cursor_up = [](IBusEngine *engine) { act(engine, session->client.key(IBUS_KEY_Up, 0, false)); };
    base->cursor_down = [](IBusEngine *engine) { act(engine, session->client.key(IBUS_KEY_Down, 0, false)); };
    base->candidate_clicked = [](IBusEngine *engine, guint index, guint button, guint) {
        if (button == 1) act(engine, session->client.choose(int(index)));
    };
}
} // namespace

int run() {
    ibus_init();
    auto *bus = ibus_bus_new();
    if (!ibus_bus_is_connected(bus)) {
        std::fputs("prelude-ibus: IBus is not running\n", stderr);
        return 1;
    }
    g_signal_connect(bus, "disconnected", G_CALLBACK(ibus_quit), nullptr);
    Session only;
    session = &only;
    auto *factory = ibus_factory_new(ibus_bus_get_connection(bus));
    ibus_factory_add_engine(factory, "prelude-local", engine_get_type());
    if (ibus_bus_request_name(bus, Service, IBUS_BUS_NAME_FLAG_DO_NOT_QUEUE) != IBUS_BUS_REQUEST_NAME_REPLY_PRIMARY_OWNER) return 1;
    ibus_main();
    // The process ends here. IBus has already dropped its engines.
    only.focus = nullptr;
    return 0;
}
} // namespace prelude::direct

int main() { return prelude::direct::run(); }
