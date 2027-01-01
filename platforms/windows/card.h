#pragma once
#include <windows.h>
#include <string>
#include <memory>
#include "prelude_card.h"

namespace prelude {
bool systemDark();
size_t previousUnit(const std::wstring &text, size_t end);
struct EmojiDraw;
class Card {
    mutable std::unique_ptr<EmojiDraw> emoji;
    ULONG_PTR token = 0;
    PreCard layout{};
    PreludeAppearance appearance{};
    PreKeyStyle custom{};
    HFONT normal = nullptr, strong = nullptr, caption = nullptr;
    double scale = 1;
    int em = 0;
    bool dark = false;
    std::wstring title, rows[PRE_PAGE_SIZE];
    void clearFonts();
public:
    uint64_t revision = 0;
    int hovered = PRE_MISS, pressed = PRE_MISS;
    Card();
    bool glyph(HDC, RECT, const std::wstring &, int px, COLORREF) const;
    Card(const Card &) = delete;
    ~Card();
    void mixedText(HDC, RECT, const std::wstring &, HFONT, int, COLORREF) const;
    void clear();
    void update(HDC dc, int dpi, int maxWidth, int maxHeight, const PreludeView &view,
                PreludeAppearance prefs, int size, int language, bool methods,
                const PreKeyStyle *style = nullptr);
    void draw(HDC dc, int x = 0, int y = 0) const;
    int width() const;
    int height() const;
    int corner() const;
    int hit(int x, int y) const { return pre_hit(&layout, x / scale, y / scale); }
    bool pages() const { return layout.pages; }
};
} // namespace prelude
