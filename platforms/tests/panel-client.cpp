// Compare the toolkit adapter with the native panel, without starting a
// desktop session or using anyone's runtime directory or preferences.
#include "catalog.h"
#include "client/prelude-panel.h"
#include "client/prelude-popup.h"
#include "client/style.h"
#include "ribbon.h"
#include <cmath>
#include <cstdio>
#include <filesystem>
#include <vector>

#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "FAILED %d: %s\n", __LINE__, #x); std::exit(1); } } while (0)

using namespace prelude;

static void compare(ClientPanel &client, Ribbon &expected, int hover = Ribbon::None) {
    auto native = expected.record(hover);
    CHECK(client.width() == expected.width && client.height() == expected.height);
    CHECK(client.width() % 4 == 0 && client.height() % 4 == 0);
    for (auto &r : expected.hits)
        CHECK(client.hit(r.x + r.width / 2, r.y + r.height / 2) == r.index);
    const double scale = 1.5;
    const int w = std::ceil(expected.width * scale), h = std::ceil(expected.height * scale);
    std::vector<uint32_t> actual(w * h), wanted(w * h);
    CHECK(native.paint(wanted.data(), w, h, w * 4, scale));
    CHECK(client.paint(actual.data(), w, h, w * 4, scale));
    CHECK(actual == wanted);
    // GTK uses a Cairo context, Qt supplies the pixel buffer directly.
    auto *surface = cairo_image_surface_create_for_data(reinterpret_cast<unsigned char *>(actual.data()),
                                                       CAIRO_FORMAT_ARGB32, w, h, w * 4);
    auto *cr = cairo_create(surface);
    cairo_set_operator(cr, CAIRO_OPERATOR_CLEAR);
    cairo_paint(cr);
    cairo_scale(cr, scale, scale);
    client.paint(cr);
    cairo_destroy(cr);
    cairo_surface_flush(surface);
    CHECK(actual == wanted);
    cairo_surface_destroy(surface);
}

int main() {
    // Nine 22 pt rows on a short screen, versus a monitor with room to flip.
    static_assert(prelude::besideCaret({257, 488}, {1, 20}, {1280, 800}));
    static_assert(prelude::reanchorPopup({72, 36}, {112, 36}, true));
    static_assert(prelude::reanchorPopup({112, 36}, {72, 36}, true));
    static_assert(!prelude::reanchorPopup({112, 36}, {112, 36}, true));
    static_assert(!prelude::reanchorPopup({324, 80}, {536, 80}, false));
    static_assert(prelude::reanchorPopup({112, 36}, {536, 80}, false));
    static_assert(!prelude::besideCaret({257, 488}, {1, 20}, {1920, 1080}));
    static_assert(!prelude::besideCaret({257, 488}, {1, 20}, {480, 800}));
    static_assert(!prelude::besideCaret({732, 80}, {1, 20}, {1280, 800}));
    static_assert(!prelude::besideCaret({257, 488}, {1, 20}, {752, 0}));
    char runtime[] = "/tmp/prelude-style-XXXXXX";
    CHECK(mkdtemp(runtime) && setenv("XDG_RUNTIME_DIR", runtime, 1) == 0);
    ClientPanel client;
    auto update = [&] { return client.begin("你hao", 4, "", "2/50", 1, true, true); };
    CHECK(!update());
    {
        StylePublisher publisher;
        for (int i = 0; i < int(looks::materials.size()); ++i) {
            Ribbon r;
            r.title = "你hao";
            r.caret = 4;
            r.style = i;
            r.accent = i % looks::accents.size();
            r.vertical = i % 2;
            r.dark = i % 3;
            r.quiet = i % 4;
            r.fontSize = 11 + i % 12;
            r.page = 1;
            r.pages = 50;
            r.selected = 1;
            r.items = {{"1", "好"}, {"2", "号"}, {"3", "豪"}};
            publisher.publish({1, uint8_t(i), uint8_t(r.accent), uint8_t(r.fontSize),
                               uint8_t(r.dark), uint8_t(r.vertical), uint8_t(r.quiet), 1});
            CHECK(update());
            for (const auto &item : r.items) client.add((item.label + ". ").c_str(), item.text.c_str());
            client.layout();
            compare(client, r);
            const auto hit = r.hits.front();
            CHECK(client.hover(hit.x + 1, hit.y + 1));
            compare(client, r, 0);
            // Two palettes, three border widths, all built-in materials,
            // and no retained custom state after a lease is dropped.
            r.custom = {1, {0xe5eee9, 0xffffff, 0xc9eee2, 0x091119, 0x136443, 0xffffff},
                         {0x0b1618, 0x102120, 0x263b38, 0xf2fdf8, 0x85e9bf, 0x13241b},
                         uint32_t(i % 12 * 2), uint32_t(i % 3)};
            publisher.publish({1, uint8_t(i), uint8_t(r.accent), uint8_t(r.fontSize),
                               uint8_t(r.dark), uint8_t(r.vertical), uint8_t(r.quiet), 1}, r.custom);
            CHECK(update());
            for (const auto &item : r.items) client.add((item.label + ". ").c_str(), item.text.c_str());
            client.layout();
            compare(client, r);
        }
        publisher.publish({1, 0, 0, 13, 0, 0, 0, 1});
        Ribbon notice;
        notice.title = "en";
        CHECK(client.begin("", -1, "en", "", -1, false, false));
        client.layout();
        compare(client, notice);
        CHECK(client.indicator());
        CHECK(notice.hits.empty() && notice.width < 120 && notice.height < 60);
        notice.title = "弦 (拼音。)";
        CHECK(client.begin("", -1, notice.title.c_str(), "", -1, false, false));
        client.layout();
        compare(client, notice);
        CHECK(client.indicator() && notice.width > 72);
        Ribbon draft;
        draft.title = "已选" + std::string(128, 'a');
        for (int cursor : {0, 10, int(draft.title.size())}) {
            draft.caret = cursor;
            CHECK(client.begin(draft.title.c_str(), cursor, "", "", 0, false, false));
            client.layout();
            compare(client, draft);
            CHECK(!client.indicator());
            CHECK(draft.hits.empty() && draft.height < 60);
        }
        CHECK(client.begin("", -1, "ni hao", "", 0, false, true));
        client.add("1. ", "你好");
        client.layout();
        Ribbon unknown;
        unknown.title = "ni hao";
        unknown.items = {{"1", "你好"}};
        unknown.pagination(-1, -1, false, true);
        CHECK(!unknown.pageCountKnown);
        compare(client, unknown);
        // The compatibility engine can number pages even when the client
        // protocol only carries previous / next. Match its native window.
        CHECK(client.begin("ni hao", 6, "", "1/28", 0, false, true));
        client.add("1. ", "你好");
        client.layout();
        Ribbon known;
        known.title = "ni hao";
        known.caret = 6;
        known.items = unknown.items;
        known.pagination(0, 28, false, true);
        CHECK(known.pageCountKnown && known.pages == 28);
        compare(client, known);
        // A narrow or high-DPI monitor must still allow paging and selection.
        for (int i = 2; i <= 9; i++) {
            known.items.push_back({std::to_string(i), "下一条候选"});
            client.add(known.items.back().label.c_str(), "下一条候选");
        }
        known.maxWidth = 352;
        client.layout(known.maxWidth);
        compare(client, known);
        CHECK(known.width <= known.maxWidth && known.hits.size() == 10);
        for (const auto &r : known.hits) CHECK(r.x >= 0 && r.x + r.width <= known.maxWidth);
        // Don't discard actual auxiliary text that resembles a page number.
        CHECK(client.begin(nullptr, -1, "ni hao", "1/1", 0, false, true));
        client.add("1", "你好");
        client.layout();
        unknown.title += "  1/1";
        compare(client, unknown);
        publisher.publish({1, 255, 0, 13, 0, 0, 0, 1});
        CHECK(!update() && !client);
        publisher.publish({});
        CHECK(!update());
        publisher.publish({1, 1, 2, 14, 0, 0, 0, 1});
        CHECK(update());
    }
    // A stale file after a service exit must never change an ordinary IM.
    CHECK(!update() && !client);
    {
        StylePublisher restart;
        restart.publish({1, 0, 0, 13, 0, 0, 0, 1});
        StylePublisher second;
        second.publish({});
        CHECK(update());
    }
    CHECK(!update());
    const auto file = ClientStyle::path();
    std::filesystem::resize_file(file, 0);
    {
        StylePublisher recovery;
        recovery.publish({1, 1, 0, 13, 0, 0, 0, 1});
        CHECK(update());
        std::filesystem::remove(file);
        CHECK(!update());
        recovery.publish({1, 1, 0, 13, 0, 0, 0, 1});
        CHECK(update());
        std::filesystem::rename(file, file + ".old");
        recovery.publish({1, 1, 0, 13, 0, 0, 0, 1});
        CHECK(update());
    }
    CHECK(!update());
    std::filesystem::resize_file(file, 4);
    StylePublisher conflict;
    conflict.publish({1, 0, 0, 13, 0, 0, 0, 1});
    CHECK(!update() && std::filesystem::file_size(file) == 4);
    std::filesystem::rename(file, file + ".target");
    std::filesystem::create_symlink(file + ".target", file);
    conflict.publish({1, 0, 0, 13, 0, 0, 0, 1});
    CHECK(!update() && std::filesystem::file_size(file + ".target") == 4);
    std::filesystem::remove_all(runtime);
}
