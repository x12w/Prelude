#include "prelude-panel.h"
#include "style.h"
#include "../ribbon.h"
#include "catalog.h"
#include <charconv>
#include <string_view>

namespace prelude {
struct ClientPanel::Data {
    Ribbon ribbon;
    Ribbon::Recording frame;
    int hover = Ribbon::None;
};

ClientPanel::~ClientPanel() { clear(); }
void ClientPanel::clear() {
    delete data_;
    data_ = nullptr;
}

bool ClientPanel::begin(const char *text, int cursor, const char *above, const char *below,
                        int selected, bool previous, bool next) {
    ClientStyle style;
    PreKeyStyle custom{};
    if (!readStyle(style, custom) || style.style >= looks::materials.size() || style.accent >= looks::accents.size() ||
        style.fontSize < 10 || style.fontSize > 22) {
        clear();
        return false;
    }
    if (!data_) data_ = new Data;
    data_->hover = Ribbon::None;
    auto &r = data_->ribbon;
    r = {};
    r.style = style.style;
    r.custom = custom;
    r.accent = style.accent;
    r.fontSize = style.fontSize;
    r.dark = style.dark;
    r.vertical = style.vertical;
    r.quiet = style.quiet;
    r.selected = selected;
    if (above) r.title = above;
    if (text && *text) {
        if (cursor >= 0) r.caret = int(r.title.size()) + cursor;
        r.title += text;
    }
    // Other engines may give us only the two page directions.
    r.pagination(-1, -1, previous, next);
    if (below && *below) {
        const char *end = below + std::char_traits<char>::length(below);
        int page = 0, pages = 0;
        const auto first = std::from_chars(below, end, page);
        if (first.ec == std::errc{} && first.ptr != end && *first.ptr == '/') {
            const auto last = std::from_chars(first.ptr + 1, end, pages);
            if (last.ec == std::errc{} && last.ptr == end && page > 0 && page <= pages &&
                previous == (page > 1) && next == (page < pages)) {
                r.pagination(page - 1, pages, previous, next);
                return true;
            }
        }
        if (!r.title.empty()) r.title += "  ";
        r.title += below;
    }
    return true;
}

void ClientPanel::add(const char *label, const char *text) {
    std::string_view key(label ? label : "");
    while (!key.empty() && (key.back() == '.' || key.back() == ' ')) key.remove_suffix(1);
    data_->ribbon.items.push_back({std::string(key), text ? text : ""});
}
void ClientPanel::layout(int availableWidth) {
    auto &r = data_->ribbon;
    if (r.title.empty()) r.title = "Prelude";
    r.maxWidth = availableWidth;
    data_->frame = r.record();
}
int ClientPanel::width() const { return data_->ribbon.width; }
int ClientPanel::height() const { return data_->ribbon.height; }
bool ClientPanel::indicator() const { return data_->ribbon.items.empty() && data_->ribbon.caret < 0; }
int ClientPanel::hit(int x, int y) const { return data_->ribbon.hit(x, y); }
bool ClientPanel::hover(int x, int y) {
    const auto h = hit(x, y);
    if (data_->hover == h) return false;
    data_->hover = h;
    data_->frame = data_->ribbon.record(h);
    return true;
}
void ClientPanel::paint(cairo_t *cr) const {
    if (!data_->frame.surface) return;
    cairo_save(cr);
    cairo_set_operator(cr, CAIRO_OPERATOR_SOURCE);
    cairo_set_source_surface(cr, data_->frame.surface.get(), 0, 0);
    cairo_paint(cr);
    cairo_restore(cr);
}
bool ClientPanel::paint(void *pixels, int w, int h, int stride, double scale) const {
    return data_->frame.paint(pixels, w, h, stride, scale);
}
} // namespace prelude
