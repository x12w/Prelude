#pragma once
#include <windows.h>
#include <msctf.h>
#include <inputscope.h>
#include <wrl/client.h>

#include "engine.h"
#include "card.h"
#include <algorithm>
#include <atomic>
#include <memory>
#include <string>

namespace prelude {
using Microsoft::WRL::ComPtr;
inline constexpr CLSID ServiceID = {0x1c80e749, 0xd660, 0x4b51, {0x96, 0x7d, 0x0d, 0x35, 0x77, 0x25, 0x5b, 0xce}};
inline constexpr GUID ProfileID = {0x1026f8fa, 0x69a8, 0x46a9, {0xb8, 0x04, 0x61, 0x34, 0xb8, 0xe0, 0x2f, 0x0e}};
inline constexpr LANGID Language = MAKELANGID(LANG_CHINESE, SUBLANG_CHINESE_SIMPLIFIED);
inline constexpr wchar_t Name[] = L"闻弦输入法";
extern HINSTANCE module;
extern std::atomic<long> locks;
std::wstring path();
std::wstring folder();

// Take a reference returned through a raw out parameter. ComPtr::Attach adds
// another one in the headers of MinGW-w64 11, and every key would leak it.
template <class T> void adopt(ComPtr<T> &to, T *from) { *to.ReleaseAndGetAddressOf() = from; }
HRESULT createService(REFIID iid, void **out);

struct Object {
    Object() { ++locks; }
    ~Object() { --locks; }
    std::atomic<ULONG> refs{1};
};

inline std::string utf8(const std::wstring &s) {
    int n = WideCharToMultiByte(CP_UTF8, 0, s.data(), int(s.size()), nullptr, 0, nullptr, nullptr);
    std::string result(n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, s.data(), int(s.size()), result.data(), n, nullptr, nullptr);
    return result;
}

inline std::wstring wide(const char *s) {
    int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, nullptr, 0);
    std::wstring result(n, 0);
    if (n) {
        MultiByteToWideChar(CP_UTF8, 0, s, -1, result.data(), n);
        result.pop_back();
    }
    return result;
}

inline bool inlineDraft(engine::Session *s, const PreludeView &v) {
    return v.composing && !engine::look(s).panelPreedit &&
           (v.mode == PRE_PINYIN || v.mode == PRE_WUBI || v.mode == PRE_JAPANESE || v.mode == PRE_KOREAN);
}

inline size_t caretOffset(const std::wstring &text, int cursor) {
    size_t pos = 0;
    for (int i = 0; i < cursor && pos < text.size(); ++i)
        pos += IS_HIGH_SURROGATE(text[pos]) ? 2 : 1;
    return std::min(pos, text.size());
}

inline int uiLocale(int preference) {
    if (preference != 9) return preference;
    wchar_t name[LOCALE_NAME_MAX_LENGTH]{};
    GetUserDefaultLocaleName(name, LOCALE_NAME_MAX_LENGTH);
    return prelude_ui_locale(preference, utf8(name).c_str());
}

// A snapshot, never borrowed pointers into a session. Window messages can
// re-enter TSF and a click may be processed after a later keystroke.
struct Key {
    unsigned code = 0;
    unsigned modifiers = 0;
    uint64_t revision = 0;
    int pick = -1;
};
struct PanelHost {
    virtual void clicked(Key key) = 0;
};

class Panel {
    PanelHost &host;
    HWND window = nullptr;
    HWND owner = nullptr;
    WNDPROC base = nullptr;
    Card card;
    static LRESULT CALLBACK proc(HWND, UINT, WPARAM, LPARAM);
    void paint();
public:
    explicit Panel(PanelHost &h) : host(h) {}
    ~Panel();
    void hide();
    // Windows only shows a panel above a sandboxed application if the panel
    // is owned by the window that has the insertion point.
    bool show(engine::Session *, const PreludeView &view, RECT anchor, HWND editor, bool modeChanged);
};
} // namespace prelude
