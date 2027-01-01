#include "ribbon.h"
#include "catalog.h"
#include "prelude_art.h"
#include <pango/pangocairo.h>
#include <algorithm>
#include <cmath>
#include <numbers>

namespace prelude {
namespace {
void color(cairo_t *c, unsigned rgb, double alpha = 1.) {
    cairo_set_source_rgba(c, (rgb >> 16) / 255., ((rgb >> 8) & 255) / 255., (rgb & 255) / 255., alpha);
}

void pill(cairo_t *c, double x, double y, double w, double h, double radius) {
    if (radius <= 0) {
        cairo_rectangle(c, x, y, w, h);
        return;
    }
    radius = std::min({radius, w / 2, h / 2});
    constexpr auto quarter = std::numbers::pi / 2;
    cairo_new_sub_path(c);
    cairo_arc(c, x + w - radius, y + radius, radius, -quarter, 0);
    cairo_arc(c, x + w - radius, y + h - radius, radius, 0, quarter);
    cairo_arc(c, x + radius, y + h - radius, radius, quarter, 2 * quarter);
    cairo_arc(c, x + radius, y + radius, radius, 2 * quarter, 3 * quarter);
    cairo_close_path(c);
}

void mark(void *ctx, PreMark m) {
    auto *cr = static_cast<cairo_t *>(ctx);
    if (m.dots) {
        for (double y = m.y; y < m.y + m.h; y += double(PRE_DOT_PITCH))
            for (double x = m.x; x < m.x + m.w; x += double(PRE_DOT_PITCH))
                cairo_rectangle(cr, x, y, 1, 1);
        color(cr, m.color);
        cairo_fill(cr);
        return;
    }
    pill(cr, m.x, m.y, m.w, m.h, m.r);
    if (m.color != m.end) {
        auto *g = cairo_pattern_create_linear(m.x, m.y, m.x + m.w, m.y);
        auto stop = [g](double at, unsigned rgb) {
            cairo_pattern_add_color_stop_rgb(g, at, (rgb >> 16) / 255., ((rgb >> 8) & 255) / 255., (rgb & 255) / 255.);
        };
        stop(0., m.color);
        stop(.5, m.middle);
        stop(1., m.end);
        cairo_set_source(cr, g);
        cairo_pattern_destroy(g);
    } else color(cr, m.color);
    if (m.stroke > 0) {
        cairo_set_line_width(cr, m.stroke);
        cairo_stroke(cr);
    } else cairo_fill(cr);
}

void trace(void *ctx, const PrePath *p) {
    auto *cr = static_cast<cairo_t *>(ctx);
    const double *v = p->points;
    cairo_new_path(cr);
    for (int i = 0; i < p->count; ++i) switch (p->ops[i]) {
    case 'M': cairo_move_to(cr, v[0], v[1]); v += 2; break;
    case 'L': cairo_line_to(cr, v[0], v[1]); v += 2; break;
    case 'C': cairo_curve_to(cr, v[0], v[1], v[2], v[3], v[4], v[5]); v += 6; break;
    default: cairo_close_path(cr);
    }
    if (p->stops) {
        auto *g = cairo_pattern_create_linear(p->x0, p->y0, p->x1, p->y1);
        for (int i = 0; i < p->stops; ++i) {
            const unsigned c = p->colors[i];
            cairo_pattern_add_color_stop_rgba(g, p->at[i], ((c >> 16) & 255) / 255., ((c >> 8) & 255) / 255.,
                (c & 255) / 255., (c >> 24) / 255.);
        }
        cairo_set_source(cr, g);
        cairo_pattern_destroy(g);
    } else color(cr, p->color & 0xffffff, (p->color >> 24) / 255.);
    if (p->stroke > 0) {
        cairo_set_line_cap(cr, p->butt ? CAIRO_LINE_CAP_BUTT : CAIRO_LINE_CAP_ROUND);
        cairo_set_line_join(cr, CAIRO_LINE_JOIN_ROUND);
        cairo_set_line_width(cr, p->stroke);
        cairo_stroke(cr);
        cairo_set_line_cap(cr, CAIRO_LINE_CAP_BUTT);
        cairo_set_line_join(cr, CAIRO_LINE_JOIN_MITER);
    } else cairo_fill(cr);
}

const char *family(int style) {
    if (pre_is_preset(style)) {
        const char *const names[] = {"Sans", "Serif", "Monospace", "Nunito, Sans", "Sans"};
        return names[pre_preset(style)->font];
    }
    return style == PRE_PIXEL ? "Monospace" :
        style == PRE_LETTER || style == PRE_PORCELAIN || style == PRE_TYPEWRITER ? "Serif" : "Sans";
}

// Confine highlights to the glass surface and leave the text untouched.
void sheen(cairo_t *cr, double y, double height, bool liquid, bool dark) {
    auto *gradient = cairo_pattern_create_linear(0, y, 0, y + height);
    const double light = dark ? .16 : .32;
    cairo_pattern_add_color_stop_rgba(gradient, 0, 1, 1, 1, light);
    cairo_pattern_add_color_stop_rgba(gradient, liquid ? .46 : 1., 1, 1, 1, 0);
    if (liquid) cairo_pattern_add_color_stop_rgba(gradient, 1, .47, .66, 1, .15);
    cairo_set_source(cr, gradient);
    cairo_fill_preserve(cr);
    cairo_pattern_destroy(gradient);
}

class Type {
    cairo_t *cr_;
    PangoLayout *layout_;
    PangoFontDescription *font_;
public:
    Type(cairo_t *cr, int style) : cr_(cr), layout_(pango_cairo_create_layout(cr)),
                                font_(pango_font_description_from_string(family(style))) {
        pango_layout_set_single_paragraph_mode(layout_, true);
        pango_layout_set_ellipsize(layout_, PANGO_ELLIPSIZE_END);
    }
    ~Type() {
        pango_font_description_free(font_);
        g_object_unref(layout_);
    }
    int prepare(const std::string &value, int px, int maxWidth = -1, bool bold = false) {
        pango_font_description_set_weight(font_, bold ? PANGO_WEIGHT_BOLD : PANGO_WEIGHT_NORMAL);
        pango_font_description_set_absolute_size(font_, px * PANGO_SCALE);
        pango_layout_set_font_description(layout_, font_);
        pango_layout_set_width(layout_, maxWidth > 0 ? maxWidth * PANGO_SCALE : -1);
        pango_layout_set_text(layout_, value.c_str(), int(value.size()));
        int width;
        pango_layout_get_pixel_size(layout_, &width, nullptr);
        return width;
    }
    void paint(int x, int centerY, unsigned rgb) {
        int h;
        pango_layout_get_pixel_size(layout_, nullptr, &h);
        color(cr_, rgb);
        cairo_move_to(cr_, x, centerY - h / 2);
        pango_cairo_show_layout(cr_, layout_);
    }
    void spelling(int left, int centerY, int available, int caret, unsigned ink, unsigned accent) {
        // Keep the insertion point visible instead of ellipsizing the part
        // being edited. Pango indices refer to bytes, including a Han prefix.
        PangoRectangle pos{};
        pango_layout_get_cursor_pos(layout_, caret, &pos, nullptr);
        const int x = PANGO_PIXELS(pos.x);
        int width, height;
        pango_layout_get_pixel_size(layout_, &width, &height);
        const int shift = std::clamp(x - available * 3 / 4, 0, std::max(0, width + 3 - available));
        cairo_save(cr_);
        cairo_rectangle(cr_, left, centerY - height / 2 - 2, available, height + 4);
        cairo_clip(cr_);
        paint(left + 1 - shift, centerY, ink);
        color(cr_, accent);
        cairo_rectangle(cr_, left + x - shift, centerY - height / 2, 2, height);
        cairo_fill(cr_);
        cairo_restore(cr_);
    }
};
} // namespace

int Ribbon::hit(int x, int y) const {
    for (const auto &r : hits)
        if (x >= r.x && x < r.x + r.width && y >= r.y && y < r.y + r.height) return r.index;
    return None;
}

void Ribbon::pagination(int current, int total, bool previous, bool next) {
    pageCountKnown = current >= 0 && current < total && previous == (current > 0) &&
                     next == (current + 1 < total);
    page = pageCountKnown ? current : int(previous);
    pages = pageCountKnown ? total : page + 1 + int(next);
}

Ribbon::Recording Ribbon::record(int hovered, int pressed) {
    Recording recording;
    recording.surface.reset(cairo_recording_surface_create(CAIRO_CONTENT_COLOR_ALPHA, nullptr));
    auto *cr = cairo_create(recording.surface.get());
    draw(cr, hovered, pressed);
    if (cairo_status(cr) != CAIRO_STATUS_SUCCESS) recording.surface.reset();
    cairo_destroy(cr);
    return recording;
}

bool Ribbon::Recording::paint(void *pixels, int width, int height, int stride, double scale) const {
    if (!pixels || !surface || cairo_surface_status(surface.get()) != CAIRO_STATUS_SUCCESS) return false;
    auto *image = cairo_image_surface_create_for_data(static_cast<unsigned char *>(pixels),
        CAIRO_FORMAT_ARGB32, width, height, stride);
    auto *cr = cairo_create(image);
    cairo_scale(cr, scale, scale);
    cairo_set_operator(cr, CAIRO_OPERATOR_SOURCE);
    cairo_set_source_surface(cr, surface.get(), 0, 0);
    cairo_paint(cr);
    const bool ok = cairo_status(cr) == CAIRO_STATUS_SUCCESS;
    cairo_destroy(cr);
    cairo_surface_destroy(image);
    return ok;
}

// Layout, hit regions and paint use logical coordinates. The Qt view can be
// narrower than a desktop panel. Never shrink the font to squeeze in a row.
void Ribbon::draw(cairo_t *cr, int hovered, int pressed) {
    auto art = pre_with_style(pre_art(cr, mark, style, accent, dark, quiet), &custom);
    art.path = trace;
    const bool preset = pre_is_preset(art.style);
    auto material = looks::materials.at(custom.enabled ? PRE_FROSTED : style);
    if (custom.enabled) {
        material.radius = int(custom.radius);
        material.focus = int(custom.radius);
        material.blur = 0;
    }
    const looks::Palette palette = custom.enabled ?
        looks::Palette{art.c.ink, art.c.muted, art.c.base, art.c.key, art.c.edge, art.c.side, art.c.onAccent, 1.} :
        dark ? material.dark : material.light;
    const unsigned selectedFill = art.accent;
    const bool caps = material.id == "mechanical";
    const bool liquid = material.id == "liquid";
    const bool contrast = material.id == "contrast";
    const int px = int(std::round(fontSize * 96. / 72));
    const int small = std::max(12, px * 3 / 4);
    const int line = std::max(36, px + 18), top = std::max(36, small + 20);
    // At quarter-step desktop scales both ends of a surface must round
    // the same way. Otherwise the compositor may resample a 257-unit
    // panel to 385 or 386 pixels at 150%, depending on the caret position.
    constexpr int grid = 4;
    // Leave room between the focus pill and the panel corners.
    const int pad = 10, limit = std::clamp(maxWidth, 236, vertical ? 408 : 752) / grid * grid;
    int inset = liquid ? 12 : art.style == PRE_PIXEL ? 11 : 9;
    const bool edition = art.style >= PRE_PORCELAIN;
    Type text(cr, art.style);
    hits.clear();
    const auto position = pageCountKnown ? std::to_string(page + 1) + " / " + std::to_string(pages) : "";
    const int navigation = pages > 1 ? 78 + text.prepare(position, 12, 78, contrast) : 0;
    const int minimum = items.empty() && caret < 0 && !navigation ? 72 : 236;
    width = std::max(minimum, text.prepare(title, small, limit - navigation - 48, contrast) + navigation + 48);
    int x = pad, y = top;
    const auto labelSize = [&](const Item &item) {
        if (item.label.empty()) return 0;
        const int number = text.prepare(item.label, small, 44, contrast);
        return pre_badge(art.style) ? std::max(small + 7, number + 8) + 7 : number + 7;
    };
    const int available = limit - 2 * pad;
    const int count = int(items.size());
    int total = std::max(0, count - 1) * 2;
    for (const auto &item : items) {
        const int natural = labelSize(item) + text.prepare(item.text, px, -1, contrast || edition);
        hits.push_back({0, 0, natural, line, int(hits.size())});
        total += natural + 2 * inset;
    }
    // Tighten only the padding if that saves a wrap. Otherwise find the
    // narrowest row limit that keeps the original line count. A single
    // ninth candidate should not be stranded under a nearly full first row.
    if (!vertical && count && total > available) {
        const int trim = (total - available + 2 * count - 1) / (2 * count);
        if (inset - trim >= (liquid ? 9 : 7)) inset -= trim;
    }
    int widest = 0;
    for (auto &r : hits) {
        r.width = std::min(available, r.width + 2 * inset);
        widest = std::max(widest, r.width);
    }
    int wrap = available;
    if (!vertical && total > available) {
        const auto rows = [&](int budget) {
            int n = 1, used = 0;
            for (const auto &r : hits) {
                if (used && used + r.width > budget) {
                    ++n;
                    used = 0;
                }
                used += r.width + 2;
            }
            return n;
        };
        const int target = rows(available);
        while (widest < wrap) {
            const int mid = (widest + wrap) / 2;
            if (rows(mid) > target) widest = mid + 1;
            else wrap = mid;
        }
    }
    for (auto &r : hits) {
        if (x > pad && (vertical || x + r.width > pad + wrap)) {
            x = pad;
            y += line + 2;
        }
        r.x = x;
        r.y = y;
        width = std::max(width, x + r.width + pad);
        x += r.width + 2;
    }
    const auto align = [](int size) { return (size + grid - 1) / grid * grid; };
    width = align(width);
    height = align(count ? y + line + pad : top);
    if (vertical) for (auto &r : hits) r.width = width - 2 * pad;

    const double edge = custom.enabled ? art.border : preset ? 0. : contrast ? 2. : 1.;
    pill(cr, edge / 2, edge / 2, width - edge, height - edge, material.radius);
    color(cr, palette.base, translucent ? palette.opacity : 1.);
    cairo_fill_preserve(cr);
    if (material.blur) sheen(cr, 0, height, liquid, dark);
    if (edge > 0) {
        color(cr, palette.edge);
        cairo_set_line_width(cr, edge);
        cairo_stroke(cr);
    } else cairo_new_path(cr);
    if (material.blur) {
        pill(cr, 1.5, 1.5, width - 3, height - 3, material.radius - 1);
        color(cr, 0xffffff, dark ? (liquid ? .42 : .18) : .8);
        cairo_stroke(cr);
    }

    if (edition) {
        cairo_save(cr);
        if (preset) pill(cr, 0, 0, width, height, material.radius);
        else pill(cr, 1, 1, width - 2, height - 2, std::max(0, material.radius - 1));
        cairo_clip(cr);
        pre_backdrop(&art, width, height, top);
        cairo_restore(cr);
    }
    const int middle = top / 2 + 1;
    color(cr, selectedFill);
    cairo_set_line_cap(cr, CAIRO_LINE_CAP_ROUND);
    cairo_set_line_width(cr, 2);
    int bar = 16;
    for (int length : {2, 5, 3, 6, 2}) {
        cairo_move_to(cr, bar, middle - length);
        cairo_line_to(cr, bar, middle + length);
        bar += 3;
    }
    cairo_stroke(cr);
    const int titleWidth = width - navigation - 48;
    if (caret >= 0 && size_t(caret) <= title.size() &&
        (size_t(caret) == title.size() || (title[caret] & 0xc0) != 0x80)) {
        text.prepare(title, small, -1, contrast);
        text.spelling(37, middle, titleWidth, caret, palette.ink, selectedFill);
    } else {
        text.prepare(title, small, titleWidth, contrast);
        text.paint(37, middle, palette.ink);
    }

    for (const auto &r : hits) {
        const auto &item = items[r.index];
        const bool chosen = r.index == selected;
        const bool down = r.index == pressed;
        const bool over = r.index == hovered;
        const int shift = down && !contrast ? (caps ? 2 : 1) : 0;
        const int cy = r.y + line / 2 + shift;
        const int left = r.x + inset;
        if (edition) {
            const int label = labelSize(item);
            const int diameter = label ? label - 7 : 0;
            const int wordX = left + label;
            const int maxText = std::max(1, r.width - label - 2 * inset);
            const bool bold = chosen || art.style == PRE_GRID || art.style == PRE_PIXEL;
            const int measured = text.prepare(item.text, px, maxText, bold);
            auto ink = pre_cell(&art, r.index, chosen, over, down, r.x, r.y + shift, r.width, line - shift,
                                left + diameter * .5, diameter, wordX, measured, vertical);
            text.paint(wordX, cy, ink.word);
            if (label) {
                const int size = text.prepare(item.label, small, diameter, chosen || art.style == PRE_GRID);
                text.paint(left + (diameter - size) / 2, cy, ink.label);
            }
            continue;
        }
        if (chosen || over || down) {
            pill(cr, r.x, r.y + shift, r.width, line - shift, material.focus);
            if (chosen) color(cr, selectedFill);
            else color(cr, contrast ? palette.side : selectedFill, contrast ? 1. : down ? .22 : .13);
            cairo_fill_preserve(cr);
            if (liquid && chosen) {
                // A narrow, unfilled rim preserves the contrast of the label.
                color(cr, 0xffffff, .48);
                cairo_set_line_width(cr, 1.5);
                cairo_stroke_preserve(cr);
            }
            if ((over || down) && (contrast || chosen)) {
                color(cr, chosen ? palette.onAccent : palette.ink, contrast ? 1. : .6);
                cairo_set_line_width(cr, 1.5);
                cairo_stroke_preserve(cr);
            }
            cairo_new_path(cr);
        }
        const int label = labelSize(item);
        if (label) {
            if (caps) {
                const int cw = label - 7, ch = small + 7;
                const int base = cy - ch / 2 - 1;
                pill(cr, left, base + (down ? 0 : 2), cw, ch, 4);
                color(cr, palette.side);
                cairo_fill(cr);
                pill(cr, left, base, cw, ch, 4);
                color(cr, palette.key);
                cairo_fill(cr);
                const int w = text.prepare(item.label, small, cw - 6);
                text.paint(left + (cw - w) / 2, cy - 1, palette.ink);
            } else {
                text.paint(left, cy, chosen ? palette.onAccent : palette.muted);
            }
        }
        text.prepare(item.text, px, std::max(1, r.width - label - 2 * inset), contrast);
        text.paint(left + label, cy, chosen ? palette.onAccent : palette.ink);
    }
    if (pages <= 1) return;
    const int w = text.prepare(position, 12, 78, contrast);
    text.paint(width - 72 - w, middle, palette.muted);
    for (int i = 0; i < 2; ++i) {
        const int cx = width - 50 + i * 28;
        const int id = i ? Next : Previous;
        const bool available = i ? page + 1 < pages : page > 0;
        if (available) hits.push_back({cx - 14, middle - 14, 28, 28, id});
        if (available && (hovered == id || pressed == id)) {
            pill(cr, cx - 12, middle - 12, 24, 24, material.focus);
            color(cr, selectedFill, pressed == id ? .28 : .14);
            cairo_fill(cr);
        }
        color(cr, palette.ink, available ? 1. : .36);
        cairo_set_line_width(cr, contrast ? 2.5 : 1.6);
        const int offset = i ? -2 : 2;
        cairo_move_to(cr, cx + offset, middle - 4);
        cairo_line_to(cr, cx - offset, middle);
        cairo_line_to(cr, cx + offset, middle + 4);
        cairo_stroke(cr);
    }
}
} // namespace prelude
