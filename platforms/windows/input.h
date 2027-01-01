#pragma once
#include "win.h"
#include <iterator>

namespace prelude {
inline bool shiftKey(WPARAM vk) {
    return vk == VK_SHIFT || vk == VK_LSHIFT || vk == VK_RSHIFT;
}

inline unsigned modifiers() {
    auto down = [](int key) { return GetKeyState(key) < 0; };
    return (down(VK_SHIFT) ? PRE_SHIFT : 0) | (down(VK_CONTROL) ? PRE_CTRL : 0) |
           (down(VK_MENU) ? PRE_ALT : 0) | (down(VK_LWIN) || down(VK_RWIN) ? PRE_META : 0) |
           (GetKeyState(VK_CAPITAL) & 1 ? PRE_CAPS : 0);
}

inline unsigned translate(WPARAM vk, LPARAM lp, unsigned mods) {
    switch (vk) {
    case VK_ESCAPE: return PRE_ESCAPE;
    case VK_BACK: return PRE_BACKSPACE;
    case VK_DELETE: return PRE_DELETE;
    case VK_RETURN: return PRE_RETURN;
    case VK_SPACE: return ' ';
    case VK_TAB: return PRE_TAB;
    case VK_LEFT: return PRE_LEFT;
    case VK_RIGHT: return PRE_RIGHT;
    case VK_HOME: return PRE_HOME;
    case VK_END: return PRE_END;
    case VK_UP: return PRE_UP;
    case VK_DOWN: return PRE_DOWN;
    case VK_PRIOR: return PRE_PAGE_UP;
    case VK_NEXT: return PRE_PAGE_DOWN;
    case VK_F9: return PRE_F9;
    case VK_F12: return PRE_F12;
    case 'G': case 'E': if (mods == (PRE_CTRL|PRE_SHIFT)) return unsigned(vk); break;
    case VK_OEM_PERIOD: if (mods == PRE_CTRL) return '.'; break;
    case VK_OEM_1: if ((mods & ~PRE_SHIFT) == PRE_CTRL) return ';'; break;
    }
    if (mods & ~(PRE_SHIFT|PRE_CAPS) || vk == VK_PACKET || vk == VK_PROCESSKEY) return 0;
    BYTE state[256]{};
    WCHAR text[8]{};
    // Bit 2 keeps dead-key and composition state intact during a TSF probe.
    if (GetKeyboardState(state) && ToUnicodeEx(UINT(vk), (lp >> 16) & 0xff, state, text,
                                               int(std::size(text)), 4, GetKeyboardLayout(0)) == 1
        && text[0] >= L' ' && text[0] <= L'~') return text[0];
    return 0;
}

inline bool disabled(ITfContext *ctx) {
    TF_STATUS status{};
    if (SUCCEEDED(ctx->GetStatus(&status)) && (status.dwDynamicFlags & TF_SD_READONLY)) return true;
    ComPtr<ITfCompartmentMgr> mgr;
    if (SUCCEEDED(ctx->QueryInterface(IID_ITfCompartmentMgr, &mgr))) {
        for (const auto &id : {GUID_COMPARTMENT_KEYBOARD_DISABLED, GUID_COMPARTMENT_EMPTYCONTEXT}) {
            ComPtr<ITfCompartment> value;
            VARIANT v{};
            if (SUCCEEDED(mgr->GetCompartment(id, &value)) && value && SUCCEEDED(value->GetValue(&v))) {
                bool off = v.vt == VT_I4 && v.lVal != 0;
                VariantClear(&v);
                if (off) return true;
            }
        }
    }
    return false;
}

inline int privacy(ITfContext *ctx, TfEditCookie ec, ITfRange *selection) {
    // Older edit controls may expose only ES_PASSWORD.
    HWND hwnd = GetFocus();
    wchar_t cls[64]{};
    if (hwnd && GetClassNameW(hwnd, cls, int(std::size(cls))) &&
        (!_wcsicmp(cls, L"Edit") || !_wcsnicmp(cls, L"RichEdit", 8)) &&
        (GetWindowLongPtrW(hwnd, GWL_STYLE) & ES_PASSWORD)) return PRE_SECURE;
    ComPtr<ITfReadOnlyProperty> prop;
    if (FAILED(ctx->GetAppProperty(GUID_PROP_INPUTSCOPE, &prop)) || !prop) return PRE_NORMAL;
    VARIANT v{};
    int result = PRE_NORMAL;
    if (SUCCEEDED(prop->GetValue(ec, selection, &v)) && v.vt == VT_UNKNOWN && v.punkVal) {
        ComPtr<ITfInputScope> scopes;
        if (SUCCEEDED(v.punkVal->QueryInterface(IID_ITfInputScope, &scopes))) {
            InputScope *list = nullptr;
            UINT count = 0;
            if (SUCCEEDED(scopes->GetInputScopes(&list, &count)) && list) {
                for (UINT i = 0; i < count; ++i) {
                    if (list[i] == IS_PASSWORD || list[i] == IS_NUMERIC_PASSWORD || list[i] == IS_NUMERIC_PIN) {
                        result = PRE_SECURE;
                        break;
                    }
                    if (list[i] == IS_PRIVATE) result = PRE_PRIVATE;
                }
            }
            CoTaskMemFree(list);
        }
    }
    VariantClear(&v);
    return result;
}

inline std::string preceding(TfEditCookie ec, ITfRange *selection, bool *readable = nullptr) {
    ComPtr<ITfRange> range;
    LONG shifted = 0;
    ULONG n = 0;
    WCHAR text[64]{};
    if (FAILED(selection->Clone(&range)) || !range ||
        FAILED(range->Collapse(ec, TF_ANCHOR_START)) ||
        FAILED(range->ShiftStart(ec, -LONG(std::size(text)), &shifted, nullptr)) ||
        FAILED(range->GetText(ec, 0, text, ULONG(std::size(text)), &n))) return {};
    if (readable) *readable = true;
    if (!n) return {};
    return utf8(std::wstring(text + (IS_LOW_SURROGATE(text[0]) ? 1 : 0), text + n));
}

inline HWND editor(ITfContext *ctx) {
    HWND window = nullptr;
    ComPtr<ITfContextView> view;
    if (SUCCEEDED(ctx->GetActiveView(&view)) && view && SUCCEEDED(view->GetWnd(&window)) && window) return window;
    return GetFocus();
}

inline RECT caret(ITfContext *ctx, TfEditCookie ec, ITfRange *selection) {
    RECT rc{};
    BOOL clipped = FALSE;
    ComPtr<ITfContextView> view;
    if (SUCCEEDED(ctx->GetActiveView(&view)) && view &&
        SUCCEEDED(view->GetTextExt(ec, selection, &rc, &clipped)) && rc.bottom > rc.top) return rc;
    GUITHREADINFO gui{};
    gui.cbSize = sizeof gui;
    if (GetGUIThreadInfo(GetCurrentThreadId(), &gui) && gui.hwndCaret) {
        rc = gui.rcCaret;
        MapWindowPoints(gui.hwndCaret, nullptr, reinterpret_cast<POINT *>(&rc), 2);
        return rc;
    }
    POINT point{};
    GetCursorPos(&point);
    return {point.x, point.y, point.x, point.y + 12};
}
} // namespace prelude
