// Execute only via ibus-test.sh on an isolated session bus.
#include <ibus.h>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <string>
#include <fstream>
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr,"FAILED %d: %s\n",__LINE__,#x); std::exit(1); } } while (0)

namespace {
std::string committed, first;
std::string auxiliary;
int inlineUpdates = 0;
void draft(IBusInputContext *, IBusText *text, guint, gboolean visible, gpointer) {
    if (visible && *text->text) ++inlineUpdates;
}
void aux(IBusInputContext *, IBusText *text, gboolean visible, gpointer) {
    auxiliary = visible ? text->text : "";
}
void commit(IBusInputContext *, IBusText *text, gpointer) { committed += text->text; }
void update(IBusInputContext *, IBusLookupTable *table, gboolean visible, gpointer) {
    if (visible && ibus_lookup_table_get_number_of_candidates(table)) {
        first = ibus_lookup_table_get_candidate(table, 0)->text;
    }
}
void dispatch() { while (g_main_context_iteration(nullptr, FALSE)) {} }
template<typename F> bool await(F ok) {
    for (int i=0; i<200; i++) {
        dispatch();
        if (ok()) return true;
        g_usleep(10000);
    }
    return false;
}
} // namespace

int main() {
    ibus_init();
    const char *socket = std::getenv("PRELUDE_TEST_BUS");
    CHECK(socket && *socket && ibus_get_address() && std::strstr(ibus_get_address(), socket));
    auto *bus = ibus_bus_new();
    CHECK(ibus_bus_is_connected(bus));
    auto *ic = ibus_bus_create_input_context(bus, "prelude-test");
    CHECK(ic);
    g_signal_connect(ic, "commit-text", G_CALLBACK(commit), nullptr);
    g_signal_connect(ic, "update-preedit-text", G_CALLBACK(draft), nullptr);
    g_signal_connect(ic, "update-auxiliary-text", G_CALLBACK(aux), nullptr);
    g_signal_connect(ic, "update-lookup-table", G_CALLBACK(update), nullptr);
    ibus_input_context_set_capabilities(ic, IBUS_CAP_FOCUS | IBUS_CAP_PREEDIT_TEXT |
        IBUS_CAP_LOOKUP_TABLE | IBUS_CAP_AUXILIARY_TEXT | IBUS_CAP_SURROUNDING_TEXT);
    ibus_input_context_focus_in(ic);
    CHECK(ibus_bus_set_global_engine(bus, "prelude"));
    ibus_input_context_set_engine(ic, "prelude");
    CHECK(await([&] {
        auto *engine=ibus_input_context_get_engine(ic);
        return engine && std::strcmp(ibus_engine_desc_get_name(engine), "prelude")==0;
    }));
    auto send=[&](unsigned sym, unsigned mods=0) {
        bool result=ibus_input_context_process_key_event(ic,sym,0,mods);
        dispatch();
        return result;
    };
    for (auto c : std::string("nihao")) CHECK(send(c));
    CHECK(await([] {return first=="你好";}));
    CHECK(send(' '));
    CHECK(await([] {return committed=="你好";}));
    CHECK(!send('c',IBUS_CONTROL_MASK));
    for (auto c : std::string("beijing")) CHECK(send(c));
    CHECK(send(IBUS_KEY_Return));
    CHECK(await([] {return committed=="你好beijing";}));
    CHECK(send('n'));
    ibus_input_context_set_content_type(ic,IBUS_INPUT_PURPOSE_PASSWORD,0);
    CHECK(!send('w'));
    ibus_input_context_set_content_type(ic,IBUS_INPUT_PURPOSE_FREE_FORM,IBUS_INPUT_HINT_PRIVATE);
    CHECK(!send(' ',0));
    CHECK(!send(';',IBUS_CONTROL_MASK));
    CHECK(send('n') && send('h') && send(' '));
    CHECK(await([] {return committed=="你好beijing你好";}));
    ibus_input_context_set_content_type(ic,IBUS_INPUT_PURPOSE_FREE_FORM,0);
    send(IBUS_KEY_Shift_L);
    send(IBUS_KEY_Shift_L,IBUS_RELEASE_MASK|IBUS_SHIFT_MASK);
    CHECK(!send('w'));
    send(IBUS_KEY_Shift_L);
    send(IBUS_KEY_Shift_L,IBUS_RELEASE_MASK|IBUS_SHIFT_MASK);
    CHECK(send('w'));
    CHECK(send(IBUS_KEY_Escape));
    CHECK(inlineUpdates > 0);
    const auto shown = inlineUpdates;
    const auto path = std::string(std::getenv("XDG_DATA_HOME")) + "/prelude/desktop-v1.json";
    std::ofstream(path) << R"({"version":1,"modes":["pinyin"],"default":"pinyin","panelPreedit":1})";
    for (auto c : std::string("nihao")) CHECK(send(c));
    CHECK(await([] {return auxiliary.starts_with("nihao│");}));
    CHECK(send(IBUS_KEY_Left));
    CHECK(await([] {return auxiliary.starts_with("niha│o");}));
    CHECK(send(IBUS_KEY_Return));
    CHECK(await([] {return committed=="你好beijing你好nihao";}));
    CHECK(inlineUpdates == shown);
    ibus_input_context_focus_out(ic);
    g_object_unref(ic);
    g_object_unref(bus);
    std::puts("OK: IBus loaded Prelude, delivered the lookup table, commits and password bypass");
}
