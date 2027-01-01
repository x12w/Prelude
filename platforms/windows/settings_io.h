#pragma once
// Settings process only. No networking or file picker in Prelude.dll.
#include "win.h"
#include "prelude_settings.hpp"
#include <commdlg.h>
#include <shobjidl.h>
#include <winhttp.h>
#include <filesystem>
#include <fstream>
#include <optional>
#include <vector>
#include <map>

namespace prelude::settings {
using Text = std::wstring;

// Only static app labels are passed here. The native controls copy the text
// on creation. Keep converted pointers valid across a language change.
inline int displayLanguage = 0;
inline const wchar_t *ui(const char *label) {
    static thread_local std::map<const char *, Text> strings;
    const auto *value = prelude_ui_label(displayLanguage,label);
    if (auto item = strings.find(value); item != strings.end()) return item->second.c_str();
    return strings.emplace(value,wide(value)).first->second.c_str();
}
using Result = std::optional<std::string>;

inline Text directory() {
    Text name(32768, 0);
    DWORD n = GetModuleFileNameW(nullptr, name.data(), DWORD(name.size()));
    if (!n || n >= name.size()) return {};
    name.resize(n);
    return name.substr(0, name.find_last_of(L'\\') + 1);
}
inline Result take(char *response) {
    if (!response) return {};
    std::unique_ptr<char, decltype(&prelude_free_text)> holder(response, prelude_free_text);
    return std::string(holder.get());
}

inline Result request(const std::string &name, const std::string &a = {},
                      const std::string &b = {}, const std::string &c = {}) {
    return take(prelude_command(nullptr, name.c_str(), a.c_str(), b.c_str(), c.c_str()));
}

inline std::vector<std::string> split(std::string_view s, char sep) {
    std::vector<std::string> out;
    size_t at = 0;
    for (;;) {
        const auto edge = s.find(sep, at);
        out.emplace_back(s.substr(at, edge - at));
        if (edge == s.npos) break;
        at = edge + 1;
    }
    return out;
}

inline Text value(HWND window) {
    Text s(size_t(GetWindowTextLengthW(window)) + 1, 0);
    s.resize(GetWindowTextW(window, s.data(), int(s.size())));
    return s;
}
inline std::string chooseResource(HWND owner, const Text &title, bool folder = false) {
    ComPtr<IFileOpenDialog> dialog;
    if (FAILED(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER,
                                IID_PPV_ARGS(dialog.GetAddressOf())))) return {};
    const auto kind = folder ? FOS_PICKFOLDERS : FOS_FILEMUSTEXIST;
    if (FAILED(dialog->SetOptions(kind | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST |
                                  FOS_NOCHANGEDIR | FOS_DONTADDTORECENT))) return {};
    dialog->SetTitle(title.c_str());
    if (FAILED(dialog->Show(owner))) return {};
    ComPtr<IShellItem> item;
    PWSTR path = nullptr;
    if (FAILED(dialog->GetResult(item.GetAddressOf())) ||
        FAILED(item->GetDisplayName(SIGDN_FILESYSPATH, &path))) return {};
    const auto result = utf8(path);
    CoTaskMemFree(path);
    return result;
}

inline Text chooseFile(HWND window, bool save, bool history, bool dictionary=false) {
    wchar_t path[32768]{};
    if (save) lstrcpyW(path, dictionary ? L"Prelude.tsv" : history ? L"prelude-selections.tsv" : L"prelude-phrases.tsv");
    OPENFILENAMEW dialog{};
    dialog.lStructSize = sizeof dialog;
    dialog.hwndOwner = window;
    dialog.lpstrFilter = L"TSV (UTF-8)\0*.tsv\0\0";
    dialog.lpstrFile = path;
    dialog.nMaxFile = DWORD(std::size(path));
    dialog.lpstrDefExt = L"tsv";
    dialog.Flags = OFN_NOCHANGEDIR | OFN_EXPLORER | OFN_PATHMUSTEXIST |
                   (save ? OFN_OVERWRITEPROMPT : OFN_FILEMUSTEXIST);
    return (save ? GetSaveFileNameW(&dialog) : GetOpenFileNameW(&dialog)) ? Text(path) : Text{};
}
inline bool transfer(HWND window, bool save, bool history, const Text &path, bool dictionary=false) {
    if (path.empty()) return false;
    const std::string name = dictionary ? "words." : history ? "history." : "phrases.";
    if (save) {
        auto text = request(name + "list");
        if (!text) return false;
        std::ofstream file(std::filesystem::path(path), std::ios::binary);
        file << *text;
        file.close();
        return file.good();
    }
    std::ifstream file(std::filesystem::path(path), std::ios::binary | std::ios::ate);
    auto n = file.tellg();
    if (!file || n <= 0 || n > (dictionary ? 512 << 10 : 8 << 20)) return false;
    std::string bytes(size_t(n), '\0');
    if (!file.seekg(0).read(bytes.data(), std::streamsize(bytes.size())) ||
        bytes.find('\0') != bytes.npos) return false;
    if (dictionary) {
        const WordPreview preview(bytes);
        if (!preview) return false;
        const auto details = ui("个人词库 v") + std::to_wstring(preview.version) + L" · " +
              std::to_wstring(preview.count) + ui(" 词\n") + wide(preview.sample.c_str()) +
              ui("\n\n将替换已导入的个人词库，保留内置词库和选词记录。请只导入可信文件。\n") +
              Text(ui("校验值 ")) + wide(preview.digest.substr(0,12).c_str()) + L"…";
        if (MessageBoxW(window, details.c_str(), ui("导入个人词库？"),
                        MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2) != IDYES) return false;
        return request("words.import",bytes,preview.approval).has_value();
    }
    if (bytes.starts_with("\xef\xbb\xbf")) bytes.erase(0, 3);
    if (MessageBoxW(window, ui("将文件中的条目与本机数据合并。重复导入同一条目不会累加次数。继续吗？"),
                    ui("导入数据"), MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2) != IDYES) return false;
    return request(name + "import", bytes).has_value();
}
inline bool copy(HWND window, const Text &s) {
    if (s.empty() || !OpenClipboard(window)) return false;
    const auto size = (s.size() + 1) * sizeof(wchar_t);
    HGLOBAL mem = GlobalAlloc(GMEM_MOVEABLE, size);
    bool done = false;
    if (mem) {
        if (auto data = GlobalLock(mem)) {
            memcpy(data, s.c_str(), size);
            GlobalUnlock(mem);
            if (EmptyClipboard()) done = SetClipboardData(CF_UNICODETEXT, mem) != nullptr;
        }
        if (!done) GlobalFree(mem);
    }
    CloseClipboard();
    return done;
}

struct Http {
    HINTERNET handle;
    ~Http() { if (handle) WinHttpCloseHandle(handle); }
    operator HINTERNET() const { return handle; }
};
inline size_t fetch(void *, const char *path, uint8_t *output, size_t cap) noexcept {
    try {
        Http internet{WinHttpOpen(L"Prelude/1", WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, nullptr, nullptr, 0)};
        if (!internet || !WinHttpSetTimeouts(internet, 8000, 10000, 12000, 30000)) return 0;
        Http host{WinHttpConnect(internet, L"apps.x12w.com", INTERNET_DEFAULT_HTTPS_PORT, 0)};
        if (!host) return 0;
        Http req{WinHttpOpenRequest(host, L"GET", wide(path).c_str(), nullptr, nullptr, nullptr,
                                   WINHTTP_FLAG_SECURE | WINHTTP_FLAG_REFRESH)};
        DWORD redirect = WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
        if (!req || !WinHttpSetOption(req, WINHTTP_OPTION_REDIRECT_POLICY, &redirect, sizeof redirect) ||
            !WinHttpSendRequest(req, nullptr, 0, nullptr, 0, 0, 0) ||
            !WinHttpReceiveResponse(req, nullptr)) return 0;
        DWORD code = 0, n = sizeof code;
        if (!WinHttpQueryHeaders(req, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                                nullptr, &code, &n, nullptr) || code != 200) return 0;
        size_t count = 0;
        for (;;) {
            uint8_t tail;
            DWORD received = 0;
            const bool full = count == cap;
            if (!WinHttpReadData(req, full ? &tail : output + count,
                                 full ? 1 : DWORD(std::min<size_t>(65536, cap - count)), &received)) return 0;
            if (!received) return count;
            if (full) return 0;
            count += received;
        }
    } catch (...) { return 0; }
}
} // namespace prelude::settings
