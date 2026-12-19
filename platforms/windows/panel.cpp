#include "win.h"
#include <windowsx.h>

namespace prelude {
Panel::~Panel() {
    if (window) DestroyWindow(window);
    if (font) DeleteObject(font);
}

void Panel::hide() {
    if (window) {
        KillTimer(window, 1);
        ShowWindow(window, SW_HIDE);
    }
    count = 0;
    title.clear();
    for (auto &s : rows) s.clear();
}

bool Panel::show(const PreludeView &v, RECT anchor, bool modeChanged) {
    if (!v.composing && !v.count && !modeChanged) {
        hide();
        return true;
    }
    if (!window) {
        window = CreateWindowExW(WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TOPMOST,
                                 L"STATIC", L"", WS_POPUP | WS_BORDER | SS_NOTIFY,
                                 0, 0, 0, 0, nullptr, nullptr, module, nullptr);
        if (!window) return false;
        SetWindowLongPtrW(window, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(this));
        base = reinterpret_cast<WNDPROC>(SetWindowLongPtrW(window, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(proc)));
        if (!base) {
            DestroyWindow(window);
            window = nullptr;
            return false;
        }
    }
    KillTimer(window, 1);
    revision = v.revision;
    count = v.count;
    active = v.highlighted;
    pages = v.total > PRE_PAGE_SIZE;
    title = v.mode == PRE_ENGLISH ? L"英" : (v.mode == PRE_WUBI ? L"五笔" : L"拼");
    if (v.mode == PRE_ENGLISH_PREDICT) title = L"EN · Tab";
    else if (v.mode != PRE_ENGLISH) title += v.punctuation ? L"。" : L".";
    if (v.composing) {
        auto raw = wide(v.preedit);
        size_t i = 0;
        for (int n = 0; n < v.cursor && i < raw.size(); ++n)
            i += IS_HIGH_SURROGATE(raw[i]) ? 2 : 1;
        raw.insert(std::min(i, raw.size()), L"│");
        title += L"  " + raw;
    } else if (count) {
        title += L"  联想";
    }
    for (int i = 0; i < count; ++i) {
        rows[i] = v.mode == PRE_ENGLISH_PREDICT ? wide(v.words[i]) :
                  std::to_wstring(i + 1) + L"   " + wide(v.words[i]);
        if (*v.hints[i]) rows[i] += L"   " + wide(v.hints[i]);
    }
    MONITORINFO screen{};
    screen.cbSize = sizeof screen;
    GetMonitorInfoW(MonitorFromRect(&anchor, MONITOR_DEFAULTTONEAREST), &screen);
    auto area = screen.rcWork;
    int dpi = int(GetDpiForWindow(window));
    row = MulDiv(30, dpi, 96);
    if (font) DeleteObject(font);
    font = CreateFontW(-MulDiv(17, dpi, 96), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                       DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                       CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Microsoft YaHei UI");
    HDC dc = GetDC(window);
    HGDIOBJ original = SelectObject(dc, font);
    auto measure = [dc](const std::wstring &s) {
        SIZE size{};
        GetTextExtentPoint32W(dc, s.data(), int(s.size()), &size);
        return int(size.cx);
    };
    int width = std::max(7 * row, measure(title) + (pages ? 3 : 1) * row);
    for (int i = 0; i < count; ++i) width = std::max(width, measure(rows[i]) + row);
    SelectObject(dc, original);
    ReleaseDC(window, dc);
    width = std::min({width, 24 * row, int(area.right - area.left)});
    int height = (count + 1) * row + 2;
    int x = std::clamp<int>(anchor.left, area.left, area.right - width);
    int y = anchor.bottom + 3;
    if (y + height > area.bottom) y = std::max<int>(area.top, anchor.top - height - 3);
    SetWindowPos(window, HWND_TOPMOST, x, y, width, height, SWP_NOACTIVATE | SWP_SHOWWINDOW);
    InvalidateRect(window, nullptr, FALSE);
    if (!v.composing && !count) SetTimer(window, 1, 900, nullptr);
    return true;
}

void Panel::paint() {
    PAINTSTRUCT ps{};
    auto dc = BeginPaint(window, &ps);
    RECT bounds;
    GetClientRect(window, &bounds);
    auto original = SelectObject(dc, font);
    SetBkMode(dc, TRANSPARENT);
    for (int i = -1; i < count; ++i) {
        bool selected = (i == active);
        RECT r{0, (i + 1) * row, bounds.right, (i + 2) * row};
        FillRect(dc, &r, GetSysColorBrush(selected ? COLOR_HIGHLIGHT : COLOR_WINDOW));
        SetTextColor(dc, GetSysColor(selected ? COLOR_HIGHLIGHTTEXT : COLOR_WINDOWTEXT));
        DWORD flags = DT_NOPREFIX | DT_SINGLELINE | DT_VCENTER;
        if (i < 0 && pages) {
            for (const auto *arrow : {L"›", L"‹"}) {
                RECT button{r.right - row, r.top, r.right, r.bottom};
                DrawTextW(dc, arrow, -1, &button, flags | DT_CENTER);
                r.right -= row;
            }
        }
        r.left += row / 3;
        DrawTextW(dc, (i < 0 ? title : rows[i]).c_str(), -1, &r, flags | DT_END_ELLIPSIS);
    }
    SelectObject(dc, original);
    EndPaint(window, &ps);
}

LRESULT CALLBACK Panel::proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    auto *p = reinterpret_cast<Panel *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
    case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
    case WM_ERASEBKGND: return 1;
    case WM_PAINT: p->paint(); return 0;
    case WM_TIMER: if (wp == 1) p->hide(); return 0;
    case WM_LBUTTONDOWN: {
        int i = GET_Y_LPARAM(lp) / p->row - 1;
        RECT r;
        GetClientRect(hwnd, &r);
        if (i >= 0 && i < p->count) p->host.clicked({0, 0, p->revision, i});
        else if (i == -1 && p->pages && GET_X_LPARAM(lp) >= r.right - 2 * p->row)
            p->host.clicked({GET_X_LPARAM(lp) < r.right - p->row ? PRE_PAGE_UP : PRE_PAGE_DOWN, 0, p->revision});
        return 0;
    }
    case WM_MOUSEWHEEL:
        if (p->pages) p->host.clicked({GET_WHEEL_DELTA_WPARAM(wp) > 0 ? PRE_PAGE_UP : PRE_PAGE_DOWN, 0, p->revision});
        return 0;
    }
    return CallWindowProcW(p->base, hwnd, msg, wp, lp);
}
} // namespace prelude
