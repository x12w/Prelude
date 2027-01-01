#include "win.h"
#include <gdiplus.h>
#include <d2d1.h>
#include <dwrite.h>
#include <cmath>
#include <numeric>

namespace prelude {
namespace {
using namespace Gdiplus;
Color tone(unsigned value) { return Color(0xff000000u | value); }
COLORREF rgb(unsigned value) { return RGB(value >> 16, (value >> 8) & 255, value & 255); }

void pathFor(GraphicsPath &path, const PreMark &m) {
    const REAL x = REAL(m.x), y = REAL(m.y), w = REAL(m.w), h = REAL(m.h);
    const REAL d = std::min({REAL(m.r * 2), w, h});
    if (d < .5f) { path.AddRectangle(RectF(x, y, w, h)); return; }
    path.AddArc(x, y, d, d, 180.f, 90.f);
    path.AddArc(x + w - d, y, d, d, 270.f, 90.f);
    path.AddArc(x + w - d, y + h - d, d, d, 0.f, 90.f);
    path.AddArc(x, y + h - d, d, d, 90.f, 90.f);
    path.CloseFigure();
}

// The terminal has square corners. Paint this opaque background on the
// destination DC before creating Graphics. Repeating the small bitmap avoids
// thousands of antialiased paths per keystroke and stores no editor content.
bool dotField(HDC dc, int x, int y, double scale, const RECT &panel, unsigned base, PreMark field) {
    constexpr int pitch = PRE_DOT_PITCH, limit = 80;
    const int dpi = int(std::round(std::clamp(scale, .5, 8.) * 96));
    // Repeat a whole number of cells at fractional scaling. At 125% four
    // cells cover exactly 25 device pixels, at 150% two cover 15.
    int side = pitch * dpi / std::gcd(pitch * dpi, 96);
    if (side > limit) side = int(std::round(pitch * dpi / 96.));
    struct {
        BITMAPINFOHEADER header{};
        DWORD pixels[limit * limit];
    } tile;
    tile.header.biSize = sizeof(tile.header);
    tile.header.biWidth = side;
    tile.header.biHeight = -side;
    tile.header.biPlanes = 1;
    tile.header.biBitCount = 32;
    for (int row = 0; row < side; ++row)
        for (int col = 0; col < side; ++col)
            tile.pixels[row * side + col] = (int((row + .5) / scale) % pitch == 0 &&
                int((col + .5) / scale) % pitch == 0) ? field.color : base;
    HBRUSH brush = CreateDIBPatternBrushPt(&tile, DIB_RGB_COLORS);
    if (!brush) return false;
    auto px = [scale](double z) { return LONG(std::round(z * scale)); };
    const RECT r{px(field.x), px(field.y), px(field.x + field.w), px(field.y + field.h)};
    SetDCBrushColor(dc, rgb(base));
    bool ok = FillRect(dc, &panel, reinterpret_cast<HBRUSH>(GetStockObject(DC_BRUSH))) &&
        SetBrushOrgEx(dc, x + r.left, y + r.top, nullptr) && FillRect(dc, &r, brush);
    DeleteObject(brush);
    return ok;
}

void paintMark(void *context, PreMark m) {
    auto &g = *static_cast<Graphics *>(context);
    GraphicsPath path;
    pathFor(path, m);
    if (m.stroke > 0) {
        Pen pen(tone(m.color), REAL(m.stroke));
        g.DrawPath(&pen, &path);
    } else if (m.color != m.end) {
        LinearGradientBrush band(PointF(REAL(m.x), 0.f), PointF(REAL(m.x + m.w), 0.f), tone(m.color), tone(m.end));
        Color colors[] = {tone(m.color), tone(m.middle), tone(m.end)};
        REAL positions[] = {0.f, .5f, 1.f};
        band.SetInterpolationColors(colors, positions, 3);
        g.FillPath(&band, &path);
    } else {
        SolidBrush brush(tone(m.color));
        g.FillPath(&brush, &path);
    }
}

void tracePath(void *context, const PrePath *p) {
    auto &g = *static_cast<Graphics *>(context);
    GraphicsPath path(FillModeWinding);
    const double *v = p->points;
    PointF at, start;
    auto next = [&] { PointF q{REAL(v[0]), REAL(v[1])}; v += 2; return q; };
    for (int i = 0; i < p->count; ++i) switch (p->ops[i]) {
    case 'M': path.StartFigure(); at = start = next(); break;
    case 'L': { auto q = next(); path.AddLine(at, q); at = q; break; }
    case 'C': { auto a = next(), b = next(), q = next(); path.AddBezier(at, a, b, q); at = q; break; }
    default: path.CloseFigure(); at = start;
    }
    SolidBrush solid(Color(p->color));
    std::unique_ptr<LinearGradientBrush> band;
    if (p->stops > 1) {
        Color colors[6];
        REAL offsets[6];
        for (int i = 0; i < p->stops; ++i) { colors[i] = Color(p->colors[i]); offsets[i] = REAL(p->at[i]); }
        offsets[0] = 0.f; offsets[p->stops - 1] = 1.f;
        band = std::make_unique<LinearGradientBrush>(PointF(REAL(p->x0), REAL(p->y0)),
            PointF(REAL(p->x1), REAL(p->y1)), colors[0], colors[p->stops - 1]);
        // Mirror past the ends so antialiased edges do not pick up the other color.
        band->SetWrapMode(WrapModeTileFlipXY);
        band->SetInterpolationColors(colors, offsets, p->stops);
    }
    const Brush &brush = band ? static_cast<const Brush &>(*band) : solid;
    if (p->stroke > 0) {
        Pen pen(&brush, REAL(p->stroke));
        const auto cap = p->butt ? LineCapFlat : LineCapRound;
        pen.SetLineCap(cap, cap, DashCapFlat);
        pen.SetLineJoin(LineJoinRound);
        g.DrawPath(&pen, &path);
    } else g.FillPath(&brush, &path);
}

HFONT face(int px, int weight) {
    return CreateFontW(-px, 0, 0, 0, weight, FALSE, FALSE, FALSE, DEFAULT_CHARSET,
                       OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY,
                       DEFAULT_PITCH, L"Microsoft YaHei UI");
}
}

struct EmojiDraw {
    ComPtr<ID2D1Factory> factory;
    ComPtr<IDWriteFactory> writer;
    ComPtr<ID2D1DCRenderTarget> target;
    ComPtr<IDWriteTextFormat> layout;
    int size = 0;
    HFONT fallback = nullptr;
    EmojiDraw() {
        if (FAILED(D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, factory.GetAddressOf())) ||
            FAILED(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory),
                   reinterpret_cast<IUnknown **>(writer.GetAddressOf())))) return;
        auto properties = D2D1::RenderTargetProperties(D2D1_RENDER_TARGET_TYPE_SOFTWARE,
            D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_IGNORE), 96.f, 96.f);
        factory->CreateDCRenderTarget(&properties, &target);
    }
    ~EmojiDraw() { if (fallback) DeleteObject(fallback); }
    void draw(HDC dc, RECT rect, const std::wstring &text, int px, COLORREF color) {
        if (size != px) {
            layout.Reset();
            if (writer) writer->CreateTextFormat(L"Segoe UI Emoji", nullptr, DWRITE_FONT_WEIGHT_NORMAL,
                  DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, float(px), L"en-us", &layout);
            if (layout) {
                layout->SetWordWrapping(DWRITE_WORD_WRAPPING_NO_WRAP);
                layout->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_CENTER);
                layout->SetParagraphAlignment(DWRITE_PARAGRAPH_ALIGNMENT_CENTER);
            }
            if (fallback) DeleteObject(fallback);
            fallback = CreateFontW(-px, 0, 0, 0, FW_NORMAL, 0, 0, 0, DEFAULT_CHARSET, 0, 0,
                                   CLEARTYPE_QUALITY, 0, L"Segoe UI Emoji");
            size = px;
        }
        if (target && layout && SUCCEEDED(target->BindDC(dc, &rect))) {
            ComPtr<ID2D1SolidColorBrush> ink;
            auto tint = D2D1::ColorF(GetRValue(color) / 255.f, GetGValue(color) / 255.f, GetBValue(color) / 255.f);
            if (SUCCEEDED(target->CreateSolidColorBrush(tint, &ink))) {
                target->BeginDraw();
                target->DrawText(text.c_str(), UINT32(text.size()), layout.Get(),
                    D2D1::RectF(0.f, 0.f, float(rect.right - rect.left), float(rect.bottom - rect.top)),
                    ink.Get(), D2D1_DRAW_TEXT_OPTIONS_ENABLE_COLOR_FONT);
                if (SUCCEEDED(target->EndDraw())) return;
            }
        }
        auto old = SelectObject(dc, fallback);
        SetTextColor(dc, color);
        SetBkMode(dc, TRANSPARENT);
        DrawTextW(dc, text.c_str(), int(text.size()), &rect, DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX);
        SelectObject(dc, old);
    }
};

Card::Card() = default;
static bool isEmoji(const std::wstring &s) {
    return !s.empty() && ((s.front() >= 0xd83c && s.front() <= 0xd83f) ||
        (s.front() >= 0x2600 && s.front() <= 0x27ff) || s.find(0xfe0f) != s.npos);
}
bool Card::glyph(HDC dc, RECT box, const std::wstring &s, int pixels, COLORREF color) const {
    if (!isEmoji(s)) return false;
    if (!emoji) emoji = std::make_unique<EmojiDraw>();
    emoji->draw(dc, box, s, pixels, color);
    return true;
}

// Walk a single trial-editor unit backwards. Keep combining marks, keycaps,
// variation selectors, regional-indicator flags and joined emoji together.
size_t previousUnit(const std::wstring &s, size_t end) {
    auto previous = [&](size_t i) {
        return i >= 2 && IS_LOW_SURROGATE(s[i-1]) && IS_HIGH_SURROGATE(s[i-2]) ? i-2 : i-1;
    };
    auto scalar = [&](size_t i) -> unsigned {
        if (i+1 < s.size() && IS_HIGH_SURROGATE(s[i]) && IS_LOW_SURROGATE(s[i+1]))
            return 0x10000 + ((s[i] - 0xd800) << 10) + s[i+1] - 0xdc00;
        return s[i];
    };
    while (end) {
        auto i = previous(end);
        const auto c = scalar(i);
        WORD type = 0;
        if (c <= 0xffff) GetStringTypeW(CT_CTYPE3, s.data() + i, 1, &type);
        if ((c >= 0xfe00 && c <= 0xfe0f) || (c >= 0x1f3fb && c <= 0x1f3ff) ||
            (c >= 0xe0020 && c <= 0xe007f) || c == 0x20e3 || (type & (C3_NONSPACING | C3_DIACRITIC))) {
            end = i;
            continue;
        }
        if (i && s[i-1] == 0x200d) { end = i-1; continue; }
        if (i && c >= 0x1f1e6 && c <= 0x1f1ff) {
            const auto first = scalar(previous(i));
            if (first >= 0x1f1e6 && first <= 0x1f1ff) return previous(i);
        }
        return i;
    }
    return 0;
}

void Card::mixedText(HDC dc, RECT r, const std::wstring &s, HFONT font, int pixels, COLORREF color) const {
    auto saved = SaveDC(dc);
    SelectObject(dc, font);
    SetBkMode(dc, TRANSPARENT);
    SetTextColor(dc, color);
    IntersectClipRect(dc, r.left, r.top, r.right, r.bottom);
    // Start short runs at the editor's left inset. Scroll only when the
    // whole run cannot fit, keeping the caret and the last cluster visible.
    LONG width = 0;
    for (auto end = s.size(); end && width < r.right-r.left;) {
        const auto i = previousUnit(s, end);
        if (isEmoji(s.substr(i, end-i))) width += pixels * 3/2;
        else {
            SIZE extent{};
            GetTextExtentPoint32W(dc, s.data()+i, int(end-i), &extent);
            width += extent.cx;
        }
        end = i;
    }
    r.right = std::min(r.right, r.left + width);
    auto end = s.size();
    while (end && r.right > r.left) {
        auto i = previousUnit(s, end);
        auto part = s.substr(i, end - i);
        RECT cell{r.right - pixels * 3/2, r.top, r.right, r.bottom};
        if (glyph(dc, cell, part, pixels, color)) r.right = cell.left;
        else {
            SIZE size{};
            GetTextExtentPoint32W(dc, part.data(), int(part.size()), &size);
            cell.left = r.right - size.cx;
            DrawTextW(dc, part.c_str(), int(part.size()), &cell, DT_SINGLELINE | DT_VCENTER | DT_NOPREFIX);
            r.right = cell.left;
        }
        end = i;
    }
    RestoreDC(dc, saved);
}

bool systemDark() {
    DWORD light = 1, n = sizeof light;
    return RegGetValueW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
        L"AppsUseLightTheme", RRF_RT_REG_DWORD, nullptr, &light, &n) == ERROR_SUCCESS && !light;
}

void Card::clearFonts() {
    for (auto font : {normal, strong, caption}) if (font) DeleteObject(font);
}

Card::~Card() {
    clearFonts();
    if (token) Gdiplus::GdiplusShutdown(token);
}

void Card::clear() {
    layout = {};
    title.clear();
    for (auto &s : rows) s.clear();
    hovered = pressed = PRE_MISS;
    revision = 0;
}

void Card::update(HDC dc, int dpi, int maxWidth, int maxHeight, const PreludeView &v,
                  PreludeAppearance prefs, int size, int language, bool methods,
                  const PreKeyStyle *style) {
    // The first call happens outside DllMain. Release the matching token
    // when TSF releases the input service, before the module is unloaded.
    if (!token) {
        Gdiplus::GdiplusStartupInput startup;
        Gdiplus::GdiplusStartup(&token, &startup, nullptr);
    }
    clear();
    custom = style ? *style : prelude_keyboard_style(nullptr);
    if (custom.enabled) prefs.look = PRE_FROSTED;
    appearance = prefs;
    dark = prefs.theme == 2 || (!prefs.theme && systemDark());
    scale = std::max(1, dpi) / 96.;
    const int next = int(std::round(std::clamp(prefs.fontSize, 10, 22) * 4 * scale / 3));
    if (em != next || !normal) {
        clearFonts();
        em = next;
        normal = face(em, FW_NORMAL);
        strong = face(em, FW_SEMIBOLD);
        caption = face(int(std::round(std::max(12. * scale, em * .76))), FW_MEDIUM);
    }
    revision = v.revision;
    title = wide(prelude_ui_label(language,methods ? "全部输入法" : pre_name(v.mode)));
    if (!methods && v.mode == PRE_ENGLISH_PREDICT) title += L"  ·  Tab";
    if (!methods && (v.mode == PRE_PINYIN || v.mode == PRE_WUBI)) title += v.punctuation ? L"。" : L".";
    if (v.composing) {
        auto raw = wide(v.preedit);
        raw.insert(caretOffset(raw, v.cursor), L"│");
        title += L"   " + raw;
    }
    const bool pages = v.total > size;
    if (pages) title += L"    " + std::to_wstring(v.page + 1) + L" / " + std::to_wstring((v.total + size - 1) / size);
    auto original = SelectObject(dc, caption);
    auto measure = [&](const std::wstring &s) {
        RECT r{};
        DrawTextW(dc, s.c_str(), int(s.size()), &r, DT_SINGLELINE | DT_NOPREFIX | DT_CALCRECT);
        return (r.right + 2.) / scale;
    };
    double titleWidth = measure(title), widths[PRE_PAGE_SIZE]{};
    SelectObject(dc, strong);
    for (int i = 0; i < v.count; ++i) {
        rows[i] = wide(v.words[i]);
        if (*v.hints[i]) rows[i] += L" · " + wide(v.hints[i]);
        widths[i] = measure(rows[i]);
    }
    SelectObject(dc, original);
    layout = pre_layout(prefs, v.count, v.highlighted, pages,
        methods || v.mode != PRE_ENGLISH_PREDICT, em / scale,
        titleWidth, widths, maxWidth / scale, maxHeight / scale);
}

int Card::width() const { return int(ceil(layout.w * scale)); }
int Card::height() const { return int(ceil(layout.h * scale)); }
int Card::corner() const {
    const double radius = custom.enabled ? custom.radius : pre_looks[appearance.look].radius;
    return int(std::round(radius * scale));
}

void Card::draw(HDC dc, int x, int y) const {
    if (!layout.w || !layout.h) return;
    const int saved = SaveDC(dc);
    SetViewportOrgEx(dc, x, y, nullptr);
    PreArt a = pre_art(nullptr, paintMark, appearance.look, appearance.accent - 1, dark, appearance.quiet);
    a = pre_with_style(a, &custom);
    a.path = tracePath;
    PreTextInk inks[PRE_PAGE_SIZE]{};
    const auto field = pre_dot_field(&a, layout.w, layout.h);
    const bool filled = field.dots && dotField(dc, x, y, scale, {0, 0, width(), height()}, a.c.base, field);
    {
        Gdiplus::Graphics g(dc);
        g.SetSmoothingMode(Gdiplus::SmoothingModeAntiAlias);
        g.ScaleTransform(REAL(scale), REAL(scale));
        a.surface = &g;
        if (!filled) pre_shape(&a, 0, 0, layout.w, layout.h, a.radius, a.c.base, 0);
        Gdiplus::GraphicsPath path;
        pathFor(path, {0, 0, layout.w, layout.h, a.radius, 0, 0, 0, 0, 0});
        g.SetClip(&path);
        // Fall back to the plain terminal surface if the brush was unavailable.
        if (!field.dots) pre_backdrop(&a, layout.w, layout.h, layout.bar);
        for (int i = 0; i < layout.count; ++i) inks[i] = pre_paint_tile(&a, &layout, i, hovered, pressed);
        pre_card_edge(&a, layout.w, layout.h);
    }
    SetBkMode(dc, TRANSPARENT);
    auto px = [&](double v) { return LONG(std::round(v * scale)); };
    auto text = [&](HFONT font, PreRect r, unsigned color, const std::wstring &s, UINT extra = 0) {
        SelectObject(dc, font);
        SetTextColor(dc, rgb(color));
        RECT rect{px(r.x), px(r.y), px(r.x + r.w), px(r.y + r.h)};
        if (glyph(dc, rect, s, em, rgb(color))) return;
        DrawTextW(dc, s.c_str(), int(s.size()), &rect, DT_NOPREFIX | DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS | extra);
    };
    text(caption, layout.title, a.text, title);
    if (layout.pages) {
        text(strong, layout.previous, hovered == PRE_PREV_HIT ? a.text : a.c.ink, L"‹", DT_CENTER);
        text(strong, layout.next, hovered == PRE_NEXT_HIT ? a.text : a.c.ink, L"›", DT_CENTER);
    }
    for (int i = 0; i < layout.count; ++i) {
        auto t = layout.tiles[i];
        auto r = t.box;
        if (layout.diameter) {
            text(caption, {t.labelX - layout.diameter / 2, r.y, layout.diameter, r.h},
                 inks[i].label, std::to_wstring(i + 1), DT_CENTER);
        }
        text(inks[i].bold ? strong : normal, {t.wordX, r.y, r.x + r.w - t.wordX - 5, r.h},
             inks[i].word, rows[i]);
    }
    RestoreDC(dc, saved);
}
} // namespace prelude
