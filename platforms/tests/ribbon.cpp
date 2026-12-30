// Exercise the same display list used by Qt and the Wayland shm surface.
// No display server or live input method is needed for this test.
#include "catalog.h"
#include "ribbon.h"
#include "prelude_art.h"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <set>

#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "FAILED %d: %s\n", __LINE__, #x); std::exit(1); } } while (0)

namespace {
using namespace prelude;
double luminance(unsigned rgb) {
    const auto linear = [](unsigned byte) {
        const double v = (byte & 255) / 255.;
        return v <= .04045 ? v / 12.92 : std::pow((v + .055) / 1.055, 2.4);
    };
    return .2126 * linear(rgb >> 16) + .7152 * linear(rgb >> 8) + .0722 * linear(rgb);
}

void checkContrast(unsigned ink, unsigned background) {
    const auto a = luminance(ink), b = luminance(background);
    auto ratio = (std::max(a,b)+.05)/(std::min(a,b)+.05);
    if (ratio < 4.5) std::fprintf(stderr, "Low contrast #%06X on #%06X is %.3f\n", ink, background, ratio);
    CHECK(ratio >= 4.5);
}

void geometry(const Ribbon &r) {
    CHECK(r.width >= 236 && r.width <= std::min(r.maxWidth, r.vertical ? 408 : 752));
    CHECK(r.height > 0 && r.hit(-1, 0) == Ribbon::None && r.hit(r.width, r.height) == Ribbon::None);
    std::set<int> indices;
    for (const auto &hit : r.hits) {
        CHECK(hit.x > 0 && hit.y > 0 && hit.width > 0 && hit.height > 0);
        CHECK(hit.x + hit.width <= r.width && hit.y + hit.height <= r.height);
        CHECK(r.hit(hit.x + hit.width / 2, hit.y + hit.height / 2) == hit.index);
        CHECK(indices.insert(hit.index).second);
        for (const auto &other : r.hits) {
            if (other.index == hit.index) continue;
            CHECK(hit.x + hit.width <= other.x || other.x + other.width <= hit.x ||
                  hit.y + hit.height <= other.y || other.y + other.height <= hit.y);
        }
    }
    CHECK(indices.contains(Ribbon::Previous) == (r.page > 0));
    CHECK(indices.contains(Ribbon::Next) == (r.page + 1 < r.pages));
    for (int i = 0; i < int(r.items.size()); ++i) {
        CHECK(indices.contains(i));
        if (r.vertical && i > 0) {
            CHECK(r.hits[i].width == r.hits[0].width);
            CHECK(r.hits[i].y > r.hits[i - 1].y);
        }
    }
}

void installedTheme(const std::filesystem::path &root, int style, int accent, bool dark, unsigned background) {
    const auto dir = root / looks::theme(style, accent, dark);
    for (auto file : {"panel.svg", "next.svg", "prev.svg", "focus.svg", "tick.svg", "theme.conf"}) {
        std::ifstream in(dir / file);
        const std::string text((std::istreambuf_iterator<char>(in)), {});
        CHECK(!text.empty() && text.find('@') == std::string::npos);
        if (std::string_view(file) == "theme.conf") {
            char line[64];
            std::snprintf(line, sizeof(line), "HighlightBackgroundColor=#%06X", background);
            CHECK(text.find(line) != std::string::npos);
        }
    }
}
} // namespace

int main(int argc, char **argv) {
    CHECK(argc == 2);
    Ribbon r;
    r.title = "wan'xia";
    for (const auto *word : {"晚霞", "晚夏", "晚", "玩", "万", "湾", "完", "碗", "弯"})
        r.items.push_back({std::to_string(r.items.size() + 1), word});
    CHECK(looks::materials.size() == PRE_PRESET + PRE_PRESETS && looks::accents.size() == 16);
    r.pages = 3;
    for (r.style = 0; r.style < int(looks::materials.size()); ++r.style) {
        const auto &material = looks::materials[r.style];
        const bool preset = pre_is_preset(r.style); // one color of its own
        for (r.accent = 0; r.accent < (preset ? 1 : int(looks::accents.size())); ++r.accent) {
            for (bool dark : {false, true}) {
                r.dark = dark;
                const auto &p = dark ? material.dark : material.light;
                const auto &a = looks::accents[r.accent];
                const unsigned background = preset ? pre_preset(r.style)->mode[dark].accent : dark ? a.dark : a.light;
                installedTheme(argv[1], r.style, r.accent, dark, background);
                checkContrast(p.onAccent, background);
                checkContrast(p.ink, p.base);
                checkContrast(p.muted, p.base);
                for (bool vertical : {false, true}) {
                    r.vertical = vertical;
                    for (int font : {10, 13, 22}) {
                        r.page = font == 10 ? 0 : font == 13 ? 1 : 2;
                        r.fontSize = font;
                        r.maxWidth = font == 22 ? 415 : 752;
                        r.translucent = font != 10;
                        const auto frame = r.record();
                        geometry(r);
                        const int w = r.width, h = r.height;
                        std::vector<uint32_t> pixel(w * h);
                        CHECK(frame.paint(pixel.data(), w, h, w * 4, 1.));
                        // Presets paint to the very edge, so a corner under 4 px covers part of the first pixel.
                        CHECK(!material.radius || (preset && material.radius < 4) || pixel[0] == 0);
                        const auto alpha = pixel[4 * w + w / 2] >> 24;
                        CHECK(alpha >= 180 && (alpha < 255) == (r.translucent && material.blur > 0));
                        const auto &first = r.hits.front();
                        const auto inside = pixel[(first.y + first.height / 2) * w + first.x + 4];
                        if (r.style < PRE_PORCELAIN) CHECK((inside & 0xffffff) == background);
                        if (r.style >= PRE_PORCELAIN) {
                            const auto art = pre_art(nullptr,nullptr,r.style,r.accent,dark,false);
                            CHECK(art.accent == background && art.c.ink == p.ink);
                            CHECK(inside >> 24 == 255);
                            if (r.style == PRE_BARE || r.style == PRE_LETTER)
                                checkContrast(art.text, r.style == PRE_LETTER ? pre_mix(p.base,background,12) : p.base);
                            if (r.style == PRE_TYPEWRITER)
                                checkContrast(art.c.deckInk, pre_mix(art.c.deck,background,32));
                            if (r.style == PRE_BONBON)
                                for (auto ink : {art.c.row0,art.c.row1,art.c.row2,art.c.row3}) checkContrast(p.ink,ink);
                        }
                    }
                }
            }
        }
    }

    r = {};
    r.style = 2;
    r.maxWidth = 450;
    r.title = std::string(300, 'a');
    for (int i = 0; i < 9; ++i) r.items.push_back({"1", "一二三"});
    const auto plain = r.record();
    geometry(r);
    const auto lastRow = r.hits.back().y;
    CHECK(lastRow > r.hits.front().y);
    CHECK(std::count_if(r.hits.begin(), r.hits.end(), [lastRow](auto &h) { return h.y == lastRow; }) >= 2);
    const int w = r.width * 2, h = r.height * 2;
    std::vector<uint32_t> up(w * h), down(w * h);
    CHECK(plain.paint(up.data(), w, h, w * 4, 2.));
    CHECK(r.record(1, 1).paint(down.data(), w, h, w * 4, 2.));
    CHECK(w == r.width * 2 && h == r.height * 2 && up != down);
    r.maxWidth = 236;
    r.items = {{"", std::string(500, 'A')}, {"", "👩🏽‍💻"}, {"", "你好"}};
    r.pages = 128;
    r.page = 127;
    r.fontSize = 22;
    r.record();
    geometry(r);
    CHECK(r.width == 236);
}
