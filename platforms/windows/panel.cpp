#include "win.h"
#include <windowsx.h>

namespace prelude {
Panel::~Panel() {
    if (window) DestroyWindow(window);
}

void Panel::hide() {
    if (window) {
        KillTimer(window, 1);
        ShowWindow(window, SW_HIDE);
    }
    card.clear();
}

bool Panel::show(engine::Session *s, const PreludeView &v, RECT anchor, HWND editor, bool modeChanged) {
    if (!v.composing && !v.count && !modeChanged) {
        hide();
        return true;
    }
    if (window && owner != editor) DestroyWindow(window);
    if (!window) {
        owner = editor;
        window = CreateWindowExW(WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TOPMOST,
                                 L"STATIC", L"", WS_POPUP | SS_NOTIFY,
                                 0, 0, 0, 0, editor, nullptr, module, nullptr);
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
    MONITORINFO screen{};
    screen.cbSize = sizeof screen;
    GetMonitorInfoW(MonitorFromRect(&anchor, MONITOR_DEFAULTTONEAREST), &screen);
    auto area = screen.rcWork;
    int dpi = int(GetDpiForWindow(window));
    HDC dc = GetDC(window);
    // Limit the panel to the larger free side of the caret before laying
    // out its rows. Repositioning a full-screen list can cover the editor.
    const int available = std::max(anchor.top-area.top,area.bottom-anchor.bottom)-4;
    const int limit = std::min<int>(area.bottom-area.top,std::max(available,MulDiv(165,dpi,96)));
    const auto look = engine::look(s);
    card.update(dc, dpi, std::min(MulDiv(720, dpi, 96), int(area.right - area.left)),
                limit, v, look.appearance, look.pageSize,
                uiLocale(look.uiLanguage), look.methods, &look.custom);
    ReleaseDC(window, dc);
    const int width = card.width(), height = card.height(), d = 2 * card.corner();
    HRGN region = d ? CreateRoundRectRgn(0, 0, width + 1, height + 1, d, d) : nullptr;
    if (!SetWindowRgn(window, region, FALSE) && region) DeleteObject(region);
    int x = std::clamp<int>(anchor.left, area.left, std::max<int>(area.left, area.right - width));
    int y = anchor.bottom + 3;
    if (y + height > area.bottom) y = std::max<int>(area.top, anchor.top - height - 3);
    y = std::clamp<int>(y,area.top,std::max<int>(area.top,area.bottom-height));
    SetWindowPos(window, HWND_TOPMOST, x, y, width, height, SWP_NOACTIVATE | SWP_SHOWWINDOW);
    InvalidateRect(window, nullptr, FALSE);
    if (!v.composing && !v.count) SetTimer(window, 1, 900, nullptr);
    return true;
}

void Panel::paint() {
    PAINTSTRUCT ps{};
    auto dc = BeginPaint(window, &ps);
    auto memory = CreateCompatibleDC(dc);
    auto image = CreateCompatibleBitmap(dc, card.width(), card.height());
    auto previous = SelectObject(memory, image);
    RECT rect{0, 0, card.width(), card.height()};
    FillRect(memory, &rect, GetSysColorBrush(COLOR_WINDOW));
    card.draw(memory);
    BitBlt(dc, 0, 0, card.width(), card.height(), memory, 0, 0, SRCCOPY);
    SelectObject(memory, previous);
    DeleteObject(image);
    DeleteDC(memory);
    EndPaint(window, &ps);
}

LRESULT CALLBACK Panel::proc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    auto *p = reinterpret_cast<Panel *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    switch (msg) {
    case WM_NCDESTROY: {
        // The owner takes its panel along when it closes.
        auto next = p->base;
        p->window = nullptr;
        p->base = nullptr;
        SetWindowLongPtrW(hwnd, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(next));
        return CallWindowProcW(next, hwnd, msg, wp, lp);
    }
    case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
    case WM_ERASEBKGND: return 1;
    case WM_PAINT: p->paint(); return 0;
    case WM_TIMER: if (wp == 1) p->hide(); return 0;
    case WM_MOUSEMOVE: {
        auto &card = p->card;
        const int i = card.hit(GET_X_LPARAM(lp), GET_Y_LPARAM(lp));
        if (card.hovered != i) {
            card.hovered = i;
            TRACKMOUSEEVENT track{sizeof track, TME_LEAVE, hwnd, 0};
            TrackMouseEvent(&track);
            InvalidateRect(hwnd, nullptr, FALSE);
        }
        return 0;
    }
    case WM_MOUSELEAVE:
        p->card.hovered = PRE_MISS;
        InvalidateRect(hwnd, nullptr, FALSE);
        return 0;
    case WM_LBUTTONDOWN: {
        const int i = p->card.hit(GET_X_LPARAM(lp), GET_Y_LPARAM(lp));
        if (i >= 0) p->host.clicked({0, 0, p->card.revision, i});
        else if (i != PRE_MISS)
            p->host.clicked({i == PRE_PREV_HIT ? PRE_PAGE_UP : PRE_PAGE_DOWN, 0, p->card.revision});
        return 0;
    }
    case WM_MOUSEWHEEL:
        if (p->card.pages()) p->host.clicked({GET_WHEEL_DELTA_WPARAM(wp) > 0 ? PRE_PAGE_UP : PRE_PAGE_DOWN, 0, p->card.revision});
        return 0;
    }
    return CallWindowProcW(p->base, hwnd, msg, wp, lp);
}
} // namespace prelude
