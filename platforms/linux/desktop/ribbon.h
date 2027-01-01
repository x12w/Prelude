#pragma once
#include "prelude_style.h"
#include <cairo.h>
#include <memory>
#include <string>
#include <vector>

namespace prelude {
struct Ribbon {
    struct Item { std::string label, text; };
    struct Hit { int x, y, width, height, index; };
    static constexpr int None = -1, Previous = -2, Next = -3;
    std::string title;
    int caret = -1; // UTF-8 byte offset in title, negative for an ordinary label
    std::vector<Item> items;
    int selected = 0, page = 0, pages = 1, fontSize = 13;
    PreKeyStyle custom{};
    int style = 0, accent = 0, maxWidth = 752;
    bool dark = false, vertical = false, translucent = false, quiet = false;
    bool pageCountKnown = true;
    void pagination(int current, int total, bool previous, bool next);

    int width = 0, height = 0;
    std::vector<Hit> hits;
    int hit(int x, int y) const;
    // The keyboard hints and hit regions are identical in the preview and IM.
    struct Recording {
        std::unique_ptr<cairo_surface_t, decltype(&cairo_surface_destroy)> surface{nullptr, cairo_surface_destroy};
        bool paint(void *pixels, int width, int height, int stride, double scale) const;
    };
    Recording record(int hovered = None, int pressed = None);
private:
    void draw(cairo_t *context, int hovered, int pressed);
};
} // namespace prelude
