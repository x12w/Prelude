// Native settings and trial keyboard. The executable lives next to Prelude.dll
// and data/, and shares the same profile, verifier, renderer and engine.
#include "input.h"
#include "settings_io.h"
#include "prelude_settings.h"
#include "prelude_settings.hpp"
#include "handwriting.h"
#include "settings_art.h"
#include <commctrl.h>
#include <uxtheme.h>
#include <imm.h>
#include <windowsx.h>
#include <cmath>
#include <ctime>
#include <functional>
#include <map>
#include <string_view>
#include <thread>

namespace prelude::settings {
using Action = std::function<void()>;
using Choices = std::vector<Text>;
constexpr UINT Rebuild = WM_APP + 10, Downloaded = WM_APP + 11;
constexpr int Width = 982, Height = 704, Left = 224, Body = Width - Left - 34;
enum Page { Home, Methods, Prediction, Library, Words, Looks, Toolbox, Handwriting, System, Guide, PageCount };
const char *const pages[] = {"试打", "输入方式", "预测引擎", "语言与词库", "短语与记录", "外观", "表情与工具", "手写识字", "输入设置", "使用指南"};
const char *const subtitles[] = {
    "这里的输入只用于试打，不写入选词记录。",
    "Ctrl + Shift + G 仅轮换快捷列表中的输入法。移出后仍能手动选用。",
    "调整候选来源、上下文和个人习惯。改动会自动保存。",
    "按需获取已签名的资源。下载语言后可在「输入方式」中启用。",
    "不同输入方式分开存储。导出的 TSV 文件含有个人内容，请妥善保管。",
    "点击候选或翻页查看样式。预览背景不会改变桌面。",
    "搜索拼音、英文或分类，选中表情后即可复制到剪贴板。",
    "在米字格中写单字，点选候选后继续写。全程离线，离开此页清空。",
    "选择切换、收起和退格的行为，管理剪贴板访问权限。",
    "选择一个示例，进入试打区继续输入。可随时清空并重试。"
};
const auto &modeIds = pre_desktop_modes;
enum Kind { Plain, Primary, Nav, Toggle, Field, Combo, Grid, Trial, Preview, Choice, Chip, InkCell };
struct Widget {
    HWND handle;
    Kind kind;
    Action action;
    bool selected;
    int detail;
};
struct Label { int x, y, w, h; Text text; int font; bool faint; };
struct Job {
    std::thread worker;
    std::string kind, id, channel, part;
    PreUpdate result{};
    bool local() const { return kind.starts_with("prediction.") || kind.starts_with("style."); }
    ~Job() { if (worker.joinable()) worker.join(); }
};
class Settings {
    HWND window = nullptr, accentPicker = nullptr;
    HWND list = nullptr, input = nullptr, search = nullptr, code = nullptr, phrase = nullptr;
    HFONT fonts[8]{};
    HBRUSH paper = nullptr, surface = nullptr;
    std::unique_ptr<PreludeResources, decltype(&prelude_unload)> resources{nullptr, prelude_unload};
    std::unique_ptr<PreludeSession, decltype(&prelude_destroy)> trial{nullptr, prelude_destroy};
    std::unique_ptr<Job> job;
    Pen pen;
    bool news = false, plainSample = false;
    int lookGroup = -1; // 0 for the built-in looks, then the preset groups
    int sampleIndex = 0;
    std::string componentKey;
    DesktopSettings config;
    PackCatalog packs;
    std::vector<Widget> widgets;
    std::vector<Label> labels;
    Choices categories;
    EntryCatalog entries;
    std::vector<int> shown;
    PreEnglish english{};
    Card card;
    SettingsArt art;
    std::vector<std::pair<HWND, RECT>> borders;
    int cx = 0, cy = 0, offsetX = 0, offsetY = 0;
    double scale = 1;
    int page = Home, section = 0, lang = 0, category = 0, activePhrase = 0, guide = 0;
    bool shift = false, drawing = false, error = false, dark = false, rebuild = false;
    Text message, filter, sample;
    std::string selected, termPack;
    Text termTitle, termQuery;
    // In-memory until the phrase is added or the settings window closes.
    Text pendingCode, pendingPhrase;
    int termKind = 0, restricted = PRE_PINYIN;
    COLORREF fg = 0, muted = 0, bg = 0, tile = 0, tint = 0, line = 0, accent = 0, onAccent = 0, brand = 0;
    int px(int x) const { return int(std::round(x * scale)); }
    int dx(int x) const { return offsetX + px(x); }
    int dy(int y) const { return offsetY + px(y); }
    RECT rect(int x, int y, int w, int h) const { return {dx(x), dy(y), dx(x + w), dy(y + h)}; }
    static COLORREF rgb(unsigned hex) { return RGB(hex >> 16, (hex >> 8) & 255, hex & 255); }
    int get(const std::string &key) { return config.values[key]; }
    bool enabled(int mode) { return get(std::string("enable.") + pre_code(mode)); }
    bool installed(int mode) { return get(std::string("installed.") + pre_code(mode)); }
    Text method(int id) { return ui(pre_name(id)); }
    int currentMode() {
        PreludeView view{};
        return prelude_view(trial.get(), &view) ? view.mode : 0;
    }
    void read() {
        if (!config.reload()) { note(ui("无法读取本地配置。请检查文件权限和格式。"), true); return; }
        if (trial) prelude_refresh(trial.get());
    }
    void note(Text text = {}, bool failed = false) {
        message = std::move(text);
        error = failed;
        if (window) { RECT r = rect(Left, 642, Body, 62); InvalidateRect(window, &r, FALSE); }
    }
    void refresh() {
        if (!rebuild) PostMessageW(window, Rebuild, 0, 0);
        rebuild = true;
    }
    bool set(const std::string &key, int value) {
        if (prelude_option(nullptr, key.c_str(), value) != value) {
            note(key.starts_with("cycle.") ? ui("请在快捷列表中保留至少一种输入法。") :
                 ui("无法保存。请先安装语言，并至少保留一种可用的输入方式。"), true);
            return false;
        }
        if (key == "beta") english = {};
        note(ui("已保存"));
        refresh();
        return true;
    }
    void go(int next, int tab = 0) {
        termPack.clear(); termTitle.clear(); termQuery.clear();
        if (page != next || section != tab) {
            selected.clear(); filter.clear(); lang = category = guide = 0;
            news=false;
            if (page == Handwriting) { pen.clear(window); pen.output.clear(); }
            if (page == Home) prelude_trial_clear(trial.get());
        }
        page = next; section = tab;
        note();
        refresh();
    }
    bool ask(const Text &s) {
        return MessageBoxW(window, s.c_str(), ui("闻弦输入法"), MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2) == IDYES;
    }

    void visuals() {
        displayLanguage = uiLocale(get("uiLanguage"));
        auto style = pre_art(nullptr, nullptr, get("look"), get("accent") - 1,
                             get("theme") == 2 || (get("theme") == 0 && systemDark()), get("quiet"));
        dark = style.dark;
        // Brand palette shared with Linux and Android: neutral greys in the
        // dark theme, Prelude blue for selection and primary actions. The
        // candidate accent stays in the candidate window and its preview.
        fg = rgb(dark ? 0xf2f2f7 : 0x13213f);
        muted = rgb(dark ? 0xa1a1a8 : 0x5b6880);
        bg = rgb(dark ? 0x1c1c1e : 0xf5f7fa);
        tile = rgb(dark ? 0x2c2c2e : 0xffffff);
        line = rgb(dark ? 0x3a3a3c : 0xe1e6ee);
        accent = rgb(dark ? 0x7fb2ff : 0x1f4fd1);
        onAccent = rgb(0xffffff);
        brand = rgb(0x2f6bff);
        tint = rgb(dark ? 0x2a3550 : 0xe8efff);
        if (paper) DeleteObject(paper);
        if (surface) DeleteObject(surface);
        paper = CreateSolidBrush(bg);
        surface = CreateSolidBrush(tile);
        const int heights[] = {15, 13, 18, 27, 22, 14, 12, 11};
        static_assert(std::size(heights) == std::extent_v<decltype(fonts)>);
        for (int i = 0; i < int(std::size(heights)); ++i) {
            if (fonts[i]) DeleteObject(fonts[i]);
            fonts[i] = CreateFontW(-px(heights[i]), 0, 0, 0, i >= 2 && i < 5 ? FW_SEMIBOLD : FW_NORMAL,
                FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Microsoft YaHei UI");
        }
    }
    void box(HDC dc, RECT r, COLORREF fill, COLORREF edge, int radius = 9) {
        auto pen = SelectObject(dc, GetStockObject(DC_PEN));
        auto brush = SelectObject(dc, GetStockObject(DC_BRUSH));
        SetDCPenColor(dc, edge);
        SetDCBrushColor(dc, fill);
        RoundRect(dc, r.left, r.top, r.right, r.bottom, px(radius * 2), px(radius * 2));
        SelectObject(dc, pen); SelectObject(dc, brush);
    }
    void text(HDC dc, RECT r, const Text &s, COLORREF color, int font = 0, UINT format = DT_LEFT) {
        auto last = SelectObject(dc, fonts[font]);
        SetTextColor(dc, color); SetBkMode(dc, TRANSPARENT);
        UINT options = DT_SINGLELINE | DT_VCENTER;
        // Measure in the active DPI and font. Let short UI captions fit on
        // one or two lines, preserving the size of typed text and glyphs.
        if (font <= 1 && !s.empty() && s.size() < 256) {
            SIZE bounds{};
            for (const int next : {5, 1, 6, 7, -1}) {
                GetTextExtentPoint32W(dc, s.c_str(), int(s.size()), &bounds);
                if (bounds.cx <= r.right - r.left) break;
                if (r.bottom - r.top >= 2 * bounds.cy) {
                    RECT lines = r;
                    DrawTextW(dc, s.c_str(), int(s.size()), &lines,
                              DT_NOPREFIX | DT_WORDBREAK | DT_CALCRECT | format);
                    int h = lines.bottom - lines.top;
                    if (h <= r.bottom - r.top && lines.right - lines.left <= r.right - r.left) {
                        r.top += (r.bottom - r.top - h) / 2;
                        options = DT_WORDBREAK;
                        break;
                    }
                }
                if (next < 0) break;
                if (font == 1 && (next == 5 || next == 1)) continue;
                SelectObject(dc, fonts[next]);
            }
        }
        DrawTextW(dc, s.c_str(), int(s.size()), &r, DT_NOPREFIX | DT_END_ELLIPSIS | options | format);
        SelectObject(dc, last);
    }
    void paint() {
        PAINTSTRUCT ps{};
        auto dc = BeginPaint(window, &ps);
        auto buf = CreateCompatibleDC(dc);
        auto image = CreateCompatibleBitmap(dc, cx, cy);
        auto previous = SelectObject(buf, image);
        RECT bounds{0, 0, cx, cy};
        FillRect(buf, &bounds, paper);
        RECT sidebar{0, 0, dx(187), cy};
        FillRect(buf, &sidebar, surface);
        HICON icon = LoadIconW(GetModuleHandleW(nullptr), MAKEINTRESOURCEW(1));
        DrawIconEx(buf, dx(21), dy(33), icon, px(46), px(46), 0, nullptr, DI_NORMAL);
        text(buf, rect(79, 24, 104, 40), L"闻弦", fg, 3);
        text(buf, rect(80, 62, 102, 22), L"Prelude", muted, 1);
        for (const auto &[field, bounds] : borders)
            box(buf, bounds, tile, GetFocus()==field ? accent : line);
        text(buf, rect(27, 644, 148, 35), get("private") ? ui("隐私模式已开启") : L"Windows  ·  TSF", muted, 1);
        text(buf, rect(Left, 25, Body, 44), ui(pages[page]), fg, 3);
        const auto hint = page == Library && section == PRE_MODELS
            ? ui("从本机导入中文资源，在线更新英语资源。") : ui(subtitles[page]);
        text(buf, rect(Left, 71, Body, 26), hint, muted, 0);
        if (page==Handwriting) {
            box(buf, rect(Left,123,348,348), tile, line, 16);
            pen.draw(buf, board(), line, fg, px(5));
        }
        for (const auto &l : labels)
            text(buf, rect(l.x, l.y, l.w, l.h), l.text, l.faint ? muted : fg, l.font);
        const Text status = job ? (job->local() ? (job->id.empty() ? ui("正在恢复内置资源…") : ui("正在验证本地资源…"))
                                                 : ui("正在连接官方服务器并校验签名…")) :
            !message.empty() ? message : ui("Ctrl + Shift + G   切换输入方式       Ctrl + Shift + F10   打开设置");
        text(buf, rect(Left, 647, Body, 34), status,
             error ? rgb(dark ? 0xffb4b4 : 0xa3312d) : message.empty() ? muted : accent, 1);
        BitBlt(dc, 0, 0, cx, cy, buf, 0, 0, SRCCOPY);
        SelectObject(buf, previous); DeleteObject(image); DeleteDC(buf);
        EndPaint(window, &ps);
    }
    void label(int x, int y, int w, Text s, int font = 0, bool faint = false, int h = 32) {
        labels.push_back({x, y, w, h, std::move(s), font, faint});
    }
    HWND widget(Kind kind, int x, int y, int width, int height, const Text &s, Action action = {},
                bool selected = false, int detail = 0) {
        DWORD style = WS_CHILD | WS_VISIBLE | WS_TABSTOP;
        const wchar_t *cls = L"BUTTON";
        DWORD ex = 0;
        if (kind == Combo) {
            cls = L"COMBOBOX"; style |= CBS_DROPDOWNLIST | CBS_OWNERDRAWFIXED | CBS_HASSTRINGS | WS_VSCROLL;
            height = 320;
        } else if (kind == Field) {
            cls = L"EDIT"; style |= ES_AUTOHSCROLL;
        } else if (kind == Grid) {
            cls = WC_LISTVIEWW; style |= LVS_REPORT | LVS_SHOWSELALWAYS | LVS_SINGLESEL | LVS_NOSORTHEADER | LVS_OWNERDRAWFIXED;
        } else {
            style |= BS_OWNERDRAW;
        }
        int id = 200 + int(widgets.size());
        HWND w = CreateWindowExW(ex, cls, s.c_str(), style, dx(x), dy(y), px(width), px(height), window,
                                 reinterpret_cast<HMENU>(INT_PTR(id)), GetModuleHandleW(nullptr), nullptr);
        widgets.push_back({w, kind, std::move(action), selected, detail});
        SendMessageW(w, WM_SETFONT, WPARAM(fonts[0]), FALSE);
        if (kind == Field) {
            borders.emplace_back(w, rect(x,y,width,height));
            SetWindowTheme(w, L"", L"");
            MoveWindow(w, dx(x+9), dy(y+(height-21)/2), px(width-18), px(22), FALSE);
            SendMessageW(w, EM_SETLIMITTEXT, 256, 0);
            SendMessageW(w, EM_SETMARGINS, EC_LEFTMARGIN | EC_RIGHTMARGIN, 0);
        } else if (kind == Combo) {
            SetWindowSubclass(w, pickerProc, 1, reinterpret_cast<DWORD_PTR>(this));
        }
        if (kind == Trial) ImmAssociateContextEx(w, nullptr, 0);
        return w;
    }
    void button(int x, int y, int w, Text s, Action a, bool primary = false, bool available = true) {
        auto control = widget(primary ? Primary : Plain, x, y, w, 37, s, std::move(a));
        if (!available) EnableWindow(control, FALSE);
    }
    void toggle(int x, int y, int width, Text s, std::string key, bool allow = true) {
        auto control = widget(Toggle, x, y, width, 50, s, [this, key] { set(key, !get(key)); }, get(key));
        if (!allow) EnableWindow(control, FALSE);
    }
    HWND picker(int x, int y, int width, const Choices &options, int index, std::function<void(int)> a) {
        const int id = int(widgets.size());
        auto control = widget(Combo, x, y, width, 36, {}, [this, id, a] {
            auto i = int(SendMessageW(widgets[id].handle, CB_GETCURSEL, 0, 0));
            if (i >= 0) a(i);
        });
        for (auto &s : options) SendMessageW(control, CB_ADDSTRING, 0, LPARAM(s.c_str()));
        SendMessageW(control, CB_SETITEMHEIGHT, WPARAM(-1), px(31));
        SendMessageW(control, CB_SETITEMHEIGHT, 0, px(32));
        SendMessageW(control, CB_SETMINVISIBLE, 8, 0);
        SendMessageW(control, CB_SETCURSEL, index, 0);
        return control;
    }
    void table(int top, int height, std::initializer_list<std::pair<Text, int>> columns) {
        list = widget(Grid, Left, top, Body, height, {});
        ListView_SetExtendedListViewStyle(list, LVS_EX_FULLROWSELECT | LVS_EX_DOUBLEBUFFER | LVS_EX_LABELTIP);
        ListView_SetBkColor(list, tile);
        ListView_SetTextBkColor(list, tile);
        ListView_SetTextColor(list, fg);
        auto header = ListView_GetHeader(list);
        if (header) SetWindowSubclass(header, headerProc, 1, reinterpret_cast<DWORD_PTR>(this));
        int col = 0;
        for (auto &[name, w] : columns) {
            LVCOLUMNW column{};
            column.mask = LVCF_TEXT | LVCF_WIDTH;
            column.cx = px(w);
            column.pszText = const_cast<wchar_t *>(name.c_str());
            ListView_InsertColumn(list, col++, &column);
        }
    }
    int row(const Choices &values, int record) {
        int i = int(shown.size());
        shown.push_back(record);
        LVITEMW item{};
        item.mask = LVIF_TEXT; item.iItem = i;
        item.pszText = const_cast<wchar_t *>(values[0].c_str());
        ListView_InsertItem(list, &item);
        for (int col = 1; col < int(values.size()); col++)
            ListView_SetItemText(list, i, col, const_cast<wchar_t *>(values[col].c_str()));
        return i;
    }
    void select(int index) {
        if (index < 0 || index >= int(shown.size())) return;
        ListView_SetItemState(list, index, LVIS_SELECTED | LVIS_FOCUSED, LVIS_SELECTED | LVIS_FOCUSED);
        ListView_EnsureVisible(list, index, FALSE);
    }
    int current() {
        int i = ListView_GetNextItem(list, -1, LVNI_SELECTED);
        if (i < 0 || i >= int(shown.size())) { note(ui("请先从列表选择一项。"), true); return -1; }
        return shown[i];
    }

    void showCard(HDC dc, RECT r, bool demo, bool focused) {
        box(dc, r, tile, focused ? accent : line, 14);
        PreludeView v{};
        if (!prelude_view(trial.get(), &v)) {
            text(dc, r, ui("未找到 data 资源目录，请完整解压安装包。"), muted, 0, DT_CENTER);
            return;
        }
        if (!demo) {
            RECT lineBox{px(20), px(10), r.right - px(20), px(60)};
            Text t = wide(prelude_trial_text(trial.get()));
            const bool showDraft = inlineDraft(trial.get(), v);
            if (showDraft) {
                auto raw = wide(v.preedit);
                if (focused) raw.insert(caretOffset(raw, v.cursor), L"│");
                t += raw;
            }
            if (t.size() > 35) {
                size_t start = t.size() - 34;
                if (IS_LOW_SURROGATE(t[start])) ++start;
                t = L"…" + t.substr(start);
            }
            if (!v.count && !v.composing) {
                card.clear();
                const int y = r.bottom / 2;
                if (t.empty()) {
                    const auto sample = pre_mode_info(v.mode).example;
                    Text tip = *sample ? ui("输入 ") + wide(sample) + ui(" 试一试") : ui("英文直通");
                    art.mark(dc, (r.right - px(53))/2, y-px(74),px(53),0,accent);
                    text(dc,{0,y-px(14),r.right,y+px(23)},tip,fg,2,DT_CENTER);
                } else {
                    card.mixedText(dc,lineBox,t+(focused ? L"│" : L""),fonts[4],px(22),fg);
                }
                Text help = v.mode==PRE_ENGLISH ? ui("输入的内容会原样保留，单按 Shift 可返回上一种输入法") :
                    v.mode==PRE_ENGLISH_PREDICT ? ui("按 Tab 采用候选词，按空格保留原文") :
                    ui("按空格选首项，按回车保留原文，按 Esc 取消");
                text(dc,{0,y+px(32),r.right,y+px(62)},help,muted,0,DT_CENTER);
                return;
            }
            if (t.empty()) text(dc, lineBox, ui("选择候选后，文字会显示在这里"), muted);
            else card.mixedText(dc, lineBox, t + (focused && !showDraft ? L"│" : L""), fonts[4], px(22), fg);
        }
        const int size = demo && get("vertical") ? 3 : prelude_page_size(trial.get());
        if (demo) {
            v = {};
            v.composing = v.punctuation = 1;
            v.preedit = "wan'xia"; v.cursor = 7; v.total = PRE_SAMPLE_WORDS;
            v.page = sampleIndex / size; v.highlighted = sampleIndex % size;
            v.count = std::min(size, v.total - v.page * size);
            for (int i=0; i<v.count; ++i) {
                v.words[i] = pre_sample_word(v.page * size + i);
                v.hints[i] = "";
            }
        }
        card.update(dc, px(96), r.right - px(32), r.bottom - px(demo ? 26 : 78),
                    v, prelude_appearance(trial.get()), size,
                    displayLanguage, !demo && prelude_choosing_method(trial.get()));
        const int x = (r.right - card.width()) / 2;
        const int y = demo ? (r.bottom - card.height()) / 2 : px(61);
        if (demo && !plainSample) {
            auto look = prelude_appearance(trial.get()).look;
            art.scene(dc, directory()+L"data\\preview\\"+wide(pre_scene(look, dark)),
                      r.right, r.bottom, px(14), {x,y,x+card.width(),y+card.height()},
                      card.corner(), look!=3);
        }
        card.draw(dc, x, y);
    }
    // The system highlight, header and inactive selection use the global
    // Windows theme even if the app has its own dark or light preference.
    // Keep native keyboard navigation, resizing and accessibility intact.
    static LRESULT CALLBACK headerProc(HWND hwnd, UINT m, WPARAM wp, LPARAM lp, UINT_PTR id, DWORD_PTR ref) {
        auto &ui = *reinterpret_cast<Settings *>(ref);
        if (m == WM_NCDESTROY) RemoveWindowSubclass(hwnd, headerProc, id);
        if (m == WM_ERASEBKGND) return TRUE;
        if (m != WM_PAINT && m != WM_PRINTCLIENT) return DefSubclassProc(hwnd, m, wp, lp);
        PAINTSTRUCT ps{};
        auto dc = m == WM_PAINT ? BeginPaint(hwnd, &ps) : reinterpret_cast<HDC>(wp);
        RECT r{}; GetClientRect(hwnd, &r);
        FillRect(dc, &r, ui.paper);
        for (int col = 0; col < Header_GetItemCount(hwnd); ++col) {
            wchar_t name[128]{};
            HDITEMW h{}; h.mask = HDI_TEXT; h.pszText = name; h.cchTextMax = 128;
            RECT bounds{};
            if (!Header_GetItemRect(hwnd, col, &bounds) || !Header_GetItem(hwnd, col, &h)) continue;
            bounds.left += ui.px(9); bounds.right -= ui.px(4);
            ui.text(dc, bounds, name, ui.muted, 1);
        }
        if (m == WM_PAINT) EndPaint(hwnd, &ps);
        return 0;
    }
    // Retain native combo-box keyboard navigation, type-ahead, accessibility
    // and popups. Only the collapsed face and list rows are drawn here.
    static LRESULT CALLBACK pickerProc(HWND hwnd, UINT m, WPARAM wp, LPARAM lp, UINT_PTR id, DWORD_PTR info) {
        if (m == WM_NCDESTROY) RemoveWindowSubclass(hwnd, pickerProc, id);
        if (m == WM_ERASEBKGND) return TRUE;
        if (m != WM_PAINT && m != WM_PRINTCLIENT) {
            auto result = DefSubclassProc(hwnd, m, wp, lp);
            if (m==WM_SETFOCUS || m==WM_KILLFOCUS || m==CB_SETCURSEL || m==WM_ENABLE || m==WM_LBUTTONUP)
                InvalidateRect(hwnd, nullptr, FALSE);
            return result;
        }
        auto &ui = *reinterpret_cast<Settings *>(info);
        PAINTSTRUCT ps{};
        auto dc = m == WM_PAINT ? BeginPaint(hwnd, &ps) : reinterpret_cast<HDC>(wp);
        RECT r{}; GetClientRect(hwnd, &r);
        auto buf = CreateCompatibleDC(dc);
        auto bitmap = CreateCompatibleBitmap(dc, r.right, r.bottom);
        auto old = SelectObject(buf, bitmap);
        FillRect(buf, &r, ui.paper);
        bool focus = GetFocus() == hwnd;
        ui.box(buf,r,ui.tile,focus ? ui.accent : ui.line);
        RECT label = r;
        label.left += ui.px(11); label.right -= ui.px(31);
        if (hwnd == ui.accentPicker) ui.swatch(buf,label,int(SendMessageW(hwnd,CB_GETCURSEL,0,0)));
        ui.text(buf,label,value(hwnd),IsWindowEnabled(hwnd) ? ui.fg : ui.muted);
        int size = ui.px(18);
        ui.art.mark(buf,r.right-ui.px(27),(r.bottom-size)/2,size,10,focus ? ui.accent : ui.muted);
        BitBlt(dc,0,0,r.right,r.bottom,buf,0,0,SRCCOPY);
        SelectObject(buf,old); DeleteObject(bitmap); DeleteDC(buf);
        if (m == WM_PAINT) EndPaint(hwnd, &ps);
        return 0;
    }
    void swatch(HDC dc, RECT &r, int index) {
        if (index < 0 || index > 16) return;
        auto &s = pre_swatches[index ? index-1 : pre_looks[get("look")].accent];
        const auto color = rgb(dark ? s.dark : s.light);
        auto mid = (r.top+r.bottom)/2;
        box(dc,{r.left,mid-px(7),r.left+px(14),mid+px(7)},color,color,7);
        r.left += px(22);
    }
    void paintOption(const DRAWITEMSTRUCT &di) {
        if (di.itemState & ODS_COMBOBOXEDIT) {
            InvalidateRect(di.hwndItem, nullptr, FALSE);
            return;
        }
        const bool selected = di.itemState & ODS_SELECTED;
        RECT row = di.rcItem;
        auto previous = SetDCBrushColor(di.hDC, selected ? tint : tile);
        FillRect(di.hDC, &row, static_cast<HBRUSH>(GetStockObject(DC_BRUSH)));
        SetDCBrushColor(di.hDC,previous);
        if (di.itemID == UINT(-1)) return;
        LRESULT length = SendMessageW(di.hwndItem,CB_GETLBTEXTLEN,di.itemID,0);
        if (length < 0 || length > 2048) return;
        Text s(size_t(length)+1,L'\0');
        SendMessageW(di.hwndItem,CB_GETLBTEXT,di.itemID,LPARAM(s.data()));
        s.resize(size_t(length));
        row.left += px(9); row.right -= px(4);
        if (di.hwndItem == accentPicker) swatch(di.hDC,row,int(di.itemID));
        text(di.hDC,row,s,selected ? accent : fg);
    }
    void paintRow(const DRAWITEMSTRUCT &di) {
        if (di.itemID == UINT(-1)) return;
        RECT r = di.rcItem;
        const bool active = di.itemState & ODS_SELECTED;
        int keep = SaveDC(di.hDC);
        SetDCBrushColor(di.hDC, active ? tint : tile);
        FillRect(di.hDC, &r, static_cast<HBRUSH>(GetStockObject(DC_BRUSH)));
        int n = Header_GetItemCount(ListView_GetHeader(di.hwndItem));
        for (int i = 0; i < n; i++) {
            wchar_t cell[1024]{};
            ListView_GetItemText(di.hwndItem, di.itemID, i, cell, 1024);
            r.right = r.left + ListView_GetColumnWidth(di.hwndItem, i);
            RECT content = r; content.left += px(9); content.right -= px(4);
            if (content.right > content.left) text(di.hDC, content, cell, active ? accent : fg);
            r.left = r.right;
        }
        if ((di.itemState & ODS_FOCUS) && !(di.itemState & ODS_NOFOCUSRECT))
            DrawFocusRect(di.hDC, &di.rcItem);
        RestoreDC(di.hDC, keep);
    }
    void draw(const DRAWITEMSTRUCT &di) {
        if (di.CtlType == ODT_COMBOBOX) { paintOption(di); return; }
        if (di.CtlType == ODT_LISTVIEW) { paintRow(di); return; }
        if (di.CtlID < 200 || di.CtlID >= 200 + widgets.size()) return;
        auto &w = widgets[di.CtlID - 200];
        const auto r = di.rcItem;
        auto dc = CreateCompatibleDC(di.hDC);
        auto image = CreateCompatibleBitmap(di.hDC, r.right, r.bottom);
        auto previous = SelectObject(dc, image);
        FillRect(dc, &r, w.kind == Nav ? surface : paper);
        const bool pressed = di.itemState & ODS_SELECTED, disabled = di.itemState & ODS_DISABLED;
        const bool focused = GetFocus() == w.handle;
        const bool primary = w.kind == Primary && !disabled;
        const bool nav = w.kind == Nav;
        const bool selected = w.selected && w.kind != Toggle;
        const bool left = nav || w.kind == Toggle;
        if (w.kind == InkCell) {
            drawInkCell(dc, r, w, pressed || focused);
        } else if (w.kind == Trial || w.kind == Preview) {
            showCard(dc, r, w.kind == Preview, focused);
        } else {
            COLORREF fill = primary ? brand : pressed || selected ? tint : tile;
            COLORREF edge = primary ? brand : selected && !nav ? accent : nav ? fill : line;
            box(dc, r, fill, edge);
            RECT caption = r;
            caption.left += px(left ? 15 : 4); caption.right -= px(4);
            if (nav) {
                int size = px(22);
                art.mark(dc,px(14),(r.bottom-size)/2,size,w.detail,selected ? accent : muted);
                caption.left = px(43);
            }
            if (w.kind == Toggle) {
                const auto right = r.right - px(14), mid = r.bottom / 2;
                auto color = disabled ? line : w.selected ? brand : rgb(dark ? 0x48484a : 0xd3dbe7);
                box(dc, {right - px(38), mid - px(11), right, mid + px(11)}, color, color, 11);
                auto c = right - px(w.selected ? 11 : 27);
                auto knob = rgb(0xffffff);
                box(dc, {c - px(8), mid - px(8), c + px(8), mid + px(8)}, knob, knob, 8);
                caption.right -= px(60);
            }
            if (w.kind == Choice) {
                const auto &style = pre_looks[w.detail];
                int a = style.accent;
                COLORREF color = rgb(pre_is_preset(w.detail) ? pre_preset(w.detail)->mode[dark].accent :
                                     dark ? pre_swatches[a].dark : pre_swatches[a].light);
                box(dc, {px(10), px(14), px(23), px(27)}, color, color, 7);
                caption.left += px(16);
            }
            if (w.kind != Chip || !card.glyph(dc, caption, value(w.handle), px(value(w.handle).size() > 4 ? 18 : 24), fg))
                text(dc, caption, value(w.handle), disabled ? muted : primary ? onAccent : selected ? accent : fg,
                 w.kind == Chip ? 4 : 0, left ? DT_LEFT : DT_CENTER);
            if (focused && !(di.itemState & ODS_NOFOCUSRECT)) {
                RECT focus = r; InflateRect(&focus, -px(4), -px(4));
                DrawFocusRect(dc, &focus);
            }
        }
        BitBlt(di.hDC, 0, 0, r.right, r.bottom, dc, 0, 0, SRCCOPY);
        SelectObject(dc, previous); DeleteObject(image); DeleteDC(dc);
    }

    bool type(unsigned key, unsigned mods = 0) {
        auto s = trial.get();
        if (!s || !key) return false;
        prelude_privacy(s, PRE_NORMAL);
        const int before = currentMode();
        const unsigned literal = key >= 32 && key < 127 ? key : 0;
        const bool handled = prelude_trial_key(s, key, mods, literal);
        if (input && page == Home) InvalidateRect(input, nullptr, FALSE);
        if (before != currentMode()) refresh();
        return handled;
    }
    void trySample(int mode, const Text &s) {
        if (!trial || !enabled(mode)) {
            note(ui("请先在「输入方式」中启用对应输入法。"), true);
            return;
        }
        prelude_trial_clear(trial.get());
        prelude_key(trial.get(), PRE_SET_MODE + mode, 0);
        sample = s;
        go(Home);
    }
    void home() {
        if (news) {
            label(Left+142,32,412,ui("输入时显示候选，选完自动收起"),0,true);
            button(Left+558,29,166,ui("看看怎么用"),[this]{go(Guide);});
        }
        const auto mode = currentMode();
        Choices choices;
        std::vector<int> ids;
        int index = 0;
        for (int m : config.available) {
            if (m == mode) index = int(ids.size());
            ids.push_back(m);
            choices.push_back(method(m));
        }
        if (mode == PRE_ENGLISH) { index = int(ids.size()); choices.push_back(method(mode)); ids.push_back(mode); }
        picker(Left, 116, 180, choices, index, [this, ids](int i) { type(PRE_SET_MODE + ids.at(i)); });
        button(Left + 192, 116, 138, ui("下一输入法"), [this] { type(PRE_NEXT_MODE); });
        button(Left + 342, 116, 130, ui("切换标点"), [this] { type(PRE_PUNCTUATION); });
        button(Left + Body - 114, 116, 114, ui("清空"), [this] {
            prelude_trial_clear(trial.get());
            SetFocus(input); InvalidateRect(input, nullptr, FALSE);
        });
        const bool tall = get("vertical");
        const int examplesTop = tall ? 551 : 433;
        input = widget(Trial, Left, 170, Body, examplesTop - 183, ui("试打区"));
        label(Left, examplesTop, Body, ui("输入示例"), 2);
        if (!tall) {
            label(Left, 538, Body, ui("常用功能"), 2);
            const Page links[] = {Prediction, Words, Handwriting, Looks};
            for (int i = 0; i < 4; ++i) {
                Page dest = links[i];
                button(Left+i*183, 579, 173, ui(pages[dest]), [this,dest]{ go(dest); });
            }
        }
        int n = 0;
        const Text example = wide(pre_mode_info(mode).example);
        if (!example.empty()) {
            button(Left, examplesTop+41, 173, example, [this, mode, example] { trySample(mode, example); }, true);
            ++n;
        }
        for (const auto &v : {L"v12.5*4", L"uriyue", L"vvzhu"}) {
            button(Left + 183 * n++, examplesTop+41, 173, v, [this, v] { trySample(0, v); });
        }
        if (!sample.empty()) {
            for (auto c : sample) type(c);
            sample.clear();
        }
        SetFocus(input);
    }
    void methodPage() {
        table(114, 401, {{ui("顺序"), 66}, {ui("输入方式"), 135}, {ui("状态"), 116}, {ui("快捷切换"), 120}, {ui("资源"), 120}, {ui("键盘示例"), 132}});
        int chosen = 0;
        for (int m : config.ordered) {
            auto code = std::string(pre_code(m));
            auto order = get("order." + code);
            int line = row({order ? std::to_wstring(order) : L"—", method(m),
                !installed(m) ? ui("待下载") : !enabled(m) ? ui("已停用") : get("default") == m ? ui("默认输入法") : ui("已启用"),
                !installed(m) || !enabled(m) ? L"—" : get("cycle." + code) ? ui("已加入") : ui("跳过"),
                m < 5 ? ui("离线可用") : installed(m) ? ui("已下载") : ui("按需下载"), wide(pre_mode_info(m).example)}, m);
            if (selected == code) chosen = line;
        }
        select(chosen);
        int n = 0;
        for (const auto &name : {ui("启用或停用"), ui("设为默认"), ui("上移"), ui("下移"), ui("试打")}) {
            int action = n;
            button(Left + 145 * n++, 524, 134, name, [this, action] {
                int m = current(); if (m < 0) return;
                selected = pre_code(m);
                if (!installed(m)) { go(Library); selected = pre_code(m); filter = wide(selected.c_str()); return; }
                if (action == 0) set("enable." + selected, !enabled(m));
                else if (!enabled(m)) note(ui("请先启用这项输入法。"), true);
                else if (action == 1) set("default", m);
                else if (action == 4) trySample(m, {});
                else if (request("move", selected, action == 2 ? "up" : "down")) refresh();
                else note(ui("已在列表边界，或无法保存顺序。"), true);
            }, action == 0);
        }
        label(Left, 565, Body, ui("日文用罗马字，韩文用两套式，俄文用 ЙЦУКЕН 键位。"), 1, true);
        button(Left, 601, 180, ui("管理语言资源"), [this] { go(Library); });
        button(Left+192, 601, 221, ui("加入或移出快捷切换"), [this] {
            int m = current(); if (m < 0) return;
            if (!installed(m) || !enabled(m)) { note(ui("请先启用此输入法。"), true); return; }
            selected = pre_code(m);
            set("cycle." + selected, !get("cycle." + selected));
        });
        button(Left+425, 601, 180, ui("单独设置预测"), [this] {
            int mode = current();
            if (mode >= 0) { restricted = mode; go(Prediction, PRE_PER_METHOD); }
        });
    }
    void exclusions() {
        label(Left, 175, 194, ui("输入方式"), 2);
        Choices names;
        const auto &methods = config.ordered;
        for (int mode : methods) names.push_back(method(mode));
        auto it = std::find(methods.begin(), methods.end(), restricted);
        picker(Left+204, 173, 240, names, int(it-methods.begin()), [this](int i) {
            restricted = config.ordered.at(i); note(); refresh();
        });
        label(Left, 228, Body, ui("默认沿用通用设置。打开下方开关可单独停用功能，不影响其他输入方式。"), 1, true);
        label(Left, 273, Body, ui("在「")+method(restricted)+ui("」中停用"), 2);
        const std::string code = pre_code(restricted);
        int i = 0;
        for (const auto &limit : pre_method_limits) {
            if (limit.pinyinOnly && restricted != PRE_PINYIN) continue;
            toggle(Left+(i%2)*368, 318+(i/2)*57, 356, ui(limit.label), "skip."+code+"."+limit.key);
            ++i;
        }
        button(Left, 560, 224, ui("恢复通用设置"), [this, code] {
            if (ask(ui("仅清除此输入方式的限制，保留个人短语和选词记录。继续吗？"))) set("inherit."+code,1);
        });
    }
    void personalization() {
        const bool normal = !get("private");
        label(Left, 177, Body, ui("个性化预测"), 2);
        toggle(Left, 224, 356, ui("用选词记录优化预测"), "learn", normal);
        toggle(Left+368, 224, 356, ui("跨拼法与前缀匹配"), "adaptive", normal && get("learn"));
        label(Left, 294, 202, ui("最近选词加权"));
        const std::vector<int> hours{0, 1, 6, 24, 168};
        auto at = std::find(hours.begin(), hours.end(), get("suggestHours"));
        auto recent = picker(Left+211, 292, 142, {ui("按频次"), ui("1 小时"), ui("6 小时"), ui("24 小时"), ui("7 天")},
               at == hours.end() ? 3 : int(at-hours.begin()), [this, hours](int i) { set("suggestHours", hours.at(i)); });
        EnableWindow(recent, normal && get("learn"));
        button(Left+368, 292, 356, ui("选词记录与训练"), [this] { go(Words, 1); });
        const auto tip = !normal ? ui("学习默认关闭。隐私模式下停用上下文、个人记录、自定义短语和剪贴板建议。")
            : get("learn") && get("adaptive") ? ui("用 jiagou 选过「加购」后，输入 jg 或 jiag 也能找到。关闭后只匹配相同输入码。")
            : ui("启用后仅在本机保存输入方式、编码、选词、改选标记、次数和时间。");
        label(Left, 347, Body, tip, 1, true);
        label(Left, 401, Body, ui("短语与记录"), 2);
        toggle(Left, 448, 356, ui("使用兴趣词库"), "interests", normal);
        toggle(Left+368, 448, 356, ui("使用自定义短语"), "phrases", normal);
        button(Left, 519, 228, ui("兴趣词库"), [this] { go(Library, PRE_INTERESTS); });
        button(Left+246, 519, 228, ui("自定义短语"), [this] { go(Words); });
        button(Left+492, 519, 228, ui("个人词库"), [this] { go(Words, 2); });
    }
    void prediction() {
        tabs({ui("通用设置"), ui("个性化"), ui("按输入方式")});
        if (section == PRE_PER_METHOD) { exclusions(); return; }
        if (section == PRE_PERSONALIZATION) { personalization(); return; }
        label(Left, 179, 394, ui("候选与上下文"), 2);
        button(Left+425, 176, 299, ui("中文预测资源"), [this] { go(Library, PRE_MODELS); });
        int i = 0;
        for (const auto &item : pre_general_switches) {
            const bool allow = std::string_view(item.key)!="context" || !get("private");
            toggle(Left+(i%2)*368, 233+(i/2)*62, 356, ui(item.label), item.key, allow);
            ++i;
        }
        label(Left+368, 489, 208, ui("候选数量"));
        picker(Left+587, 487, 132, {L"3", L"4", L"5", L"6", L"7", L"8", L"9"}, get("pageSize")-3,
               [this](int i) { set("pageSize", i+3); });
        if (get("private"))
            label(Left, 554, Body, ui("学习默认关闭。隐私模式下停用上下文、个人记录、自定义短语和剪贴板建议。"), 1, true);
    }

    std::string channel() { return get("beta") ? "beta" : "stable"; }
    std::string family() { return section ? "interests" : "languages"; }
    void startJob(const std::string &kind, const std::string &id = {}, const std::string &part = {}) {
        if (job) { note(ui("请等待当前下载完成。")); return; }
        job = std::make_unique<Job>();
        job->kind = kind;
        job->id = id;
        job->part = part;
        job->channel = channel();
        note();
        try {
            job->worker = std::thread([j = job.get(), target = window] {
                if (j->local()) {
                    auto bundled = j->part.empty() ? std::string{} : utf8(directory() + L"data");
                    j->result.ok = request(j->kind, j->id, j->part, bundled).has_value();
                } else {
                    j->result = prelude_sync(nullptr, j->kind.c_str(), j->channel.c_str(),
                                             j->id.c_str(), fetch, nullptr);
                }
                PostMessageW(target, Downloaded, 0, 0);
            });
        } catch (...) {
            const bool local = job->local();
            job.reset();
            note(local ? ui("切换失败，请检查资源和文件权限。") : ui("无法启动下载。"), true);
        }
    }
    void downloaded() {
        if (!job) return;
        job->worker.join();
        const bool ok = job->result.ok, check = job->id.empty();
        if (ok && job->kind == "english" && job->channel == channel()) english = job->result.english;
        if (ok && !check && page == Library && job->kind == family()) selected = job->id;
        if (!ok && job->kind.starts_with("style."))
            note(ui("未更改样式，请检查文件类型、版本和存储空间。"), true);
        else if (job->local())
            note(ok ? ui("已核验并刷新本地资源") : ui("切换失败，请检查资源和文件权限。"), !ok);
        else note(!ok ? ui("无法完成更新。请检查网络、频道和资源版本。未校验的文件不会安装。") :
             check ? ui("已校验最新目录。") : ui("已完成下载和校验。可在列表查看启用状态。"), !ok);
        job.reset();
        refresh();
    }
    void tabs(const Choices &names) {
        const int width = page == Prediction ? 176 : 126;
        for (int i = 0; i < int(names.size()); ++i) {
            button(Left + (width + 10) * i, 111, width, names[i], [this, i] {
                if (section != i) {
                    if (page == Prediction && i == PRE_PER_METHOD) restricted = get("default");
                }
                section = i;
                lang = category = guide = 0;
                filter.clear(); selected.clear();
                note(); refresh();
            }, section == i);
        }
    }
    int packResults() {
        const auto group = category ? utf8(categories.at(category)) : std::string{};
        int chosen = 0;
        for (size_t index : packs.filter(utf8(value(search)), lang, group, guide)) {
            const auto &p = packs.entries()[index];
            Text state = ui(p.state.c_str());
            if (p.newer) state += ui(" · 可更新");
            auto i = row({wide(p.title.c_str()), wide(p.locale.c_str()), wide(p.group.c_str()), state,
                          wide(p.version.c_str()), std::to_wstring(p.kib) + L" KB"}, int(index));
            if (p.key == selected) chosen = i;
        }
        return chosen;
    }
    int entryResults() {
        const bool terms = page == Library || section == 2;
        const char *mode = !terms && lang > 0 && size_t(lang) <= std::size(modeIds)
                          ? pre_code(modeIds[lang - 1]) : nullptr;
        int chosen = 0;
        for (size_t n : entries.filter(utf8(value(search)), mode, page == Library ? termKind : 0)) {
            const auto r = entries.at(n);
            if (terms) {
                row({wide(r.text), ui(r.label), wide(r.code), wide(r.note)}, int(n));
            } else {
                Text name = wide(r.mode);
                for (int m : modeIds) if (std::string_view(r.mode) == pre_code(m)) name = method(m);
                Choices cells{name, wide(r.code), wide(r.text), section ? std::to_wstring(r.count) : L""};
                if (section) cells.push_back(*r.label ? ui(r.label) : L"—");
                auto i = row(cells, int(n));
                if (selected == r.record_key) chosen = i;
            }
        }
        return chosen;
    }
    void results() {
        if (!list || !search) return;
        SendMessageW(list, WM_SETREDRAW, FALSE, 0);
        ListView_DeleteAllItems(list);
        shown.clear();
        int chosen = page == Library && termPack.empty() ? packResults() : entryResults();
        select(chosen);
        SendMessageW(list, WM_SETREDRAW, TRUE, 0);
        RedrawWindow(list, nullptr, nullptr, RDW_ERASE | RDW_INVALIDATE | RDW_ALLCHILDREN);
        if (!drawing) note(std::to_wstring(shown.size()) + ui(" 条匹配结果"));
    }
    void glossary() {
        entries.load("interests", termPack);
        button(Left, 111, 135, ui("返回词库"), [this] {
            termPack.clear(); termQuery.clear(); termTitle.clear(); note(); refresh();
        });
        label(Left+155, 114, Body-155, termTitle, 2);
        search = widget(Field, Left, 166, 492, 34, termQuery, [this]{ termQuery = value(search); results(); });
        SendMessageW(search, EM_SETCUEBANNER, TRUE, LPARAM(ui("搜索词条、读音或释义")));
        picker(Left+505, 165, 219, {ui("全部类型"), ui("词语"), ui("短语"), ui("特殊写法")}, termKind,
               [this](int i){ termKind = i; results(); });
        table(218, 336, {{ui("词条"), 165}, {ui("类型"), 80}, {ui("读音"), 152}, {ui("释义"), 285}});
        results();
        label(Left, 578, 380, !entries.size() ? ui("读取失败，请重新下载此词库。") :
              ui("共 ") + std::to_wstring(entries.size()) + ui(" 条。选中后可复制原文。"), 1, true);
        button(Left+397, 576, 160, ui("查看完整释义"), [this] {
            int i = current(); if (i < 0) return;
            const auto r = entries.at(i);
            Text body = wide(r.text);
            if (*r.code) body += L"\n" + wide(r.code);
            if (*r.note) body += L"\n\n" + wide(r.note);
            MessageBoxW(window, body.c_str(), termTitle.c_str(), MB_OK);
        });
        button(Left+567, 576, 157, ui("复制词条"), [this] {
            int i = current(); if (i < 0) return;
            bool ok = copy(window, wide(entries.at(i).text));
            note(ok ? ui("已复制词条。") : ui("剪贴板正忙。"), !ok);
        }, true);
    }
    void predictionComponent(const ExtensionCatalog &catalog) {
        const auto &parts = catalog.entries;
        if (catalog.selected < 0) return;
        Choices titles;
        for (const auto &p : parts) {
            auto label = wide(prelude_ui_label(displayLanguage, p.title.c_str()));
            titles.push_back((p.active ? L"✓  " : L"") + label + L"  ·  " + wide(p.format.c_str()));
        }
        const int index = catalog.selected;
        const auto &entry = parts[index];
        label(Left, 366, 145, ui("单项替换"));
        picker(Left+148, 364, 279, titles, index, [this, parts](int i) {
            if (i >= 0 && i < int(parts.size())) { componentKey = parts[i].key; refresh(); }
        });
        button(Left+439, 364, 112, ui("导入"), [this, key = entry.key, title = titles[index]] {
            if (job) return;
            const auto path = chooseResource(window, title);
            if (!path.empty() && ask(ui("仅保存所选文件的本机副本。请只使用可信来源的文件。")))
                startJob("prediction.set", path, key);
        }, false, !job);
        button(Left+563, 364, 161, ui("恢复此项"), [this, key = entry.key] {
            if (!job && ask(ui("使用当前资源包中的版本，保留其他单项设置。")))
                startJob("prediction.unset", {}, key);
        }, false, !job && entry.active);
    }
    void modelPacks() {
        const ExtensionCatalog catalog("prediction", componentKey);
        const bool bundled = catalog.readable && catalog.selectionDigest.empty();
        label(Left, 175, Body, ui("中文预测资源"), 2);
        label(Left, 211, Body, !catalog.readable ? ui("无法读取本地配置。请检查文件权限和格式。") :
              bundled ? Text(ui("随应用提供")) : L"SHA-256  "+wide(catalog.selectionDigest.substr(0,12).c_str())+L"…");
        label(Left, 245, Body, ui("选择含 prediction.sha256 的文件夹。切换后，正在输入的内容仍使用原资源。"), 1, true, 46);
        button(Left, 302, 168, ui("导入"), [this] {
            if (job) return;
            const auto path = chooseResource(window, ui("中文预测资源"), true);
            if (!path.empty() && ask(ui("请只导入含 prediction.sha256 的可信文件夹。验证通过后会替换整包并重置所有单项选择，保留个人数据。")))
                startJob("prediction.install", path);
        }, true, !job);
        button(Left+182, 302, 184, ui("恢复内置资源"), [this] {
            if (!job && ask(Text(ui("恢复内置中文资源？"))+L"\n"+ui("将移除导入的中文资源包和所有单项替换，保留个人数据。")))
                startJob("prediction.restore");
        }, false, !job && !bundled);

        predictionComponent(catalog);
        if (!english.current) english = prelude_english_status(nullptr);
        label(Left, 433, Body, ui("英语 · 词库、候选预测和按键模型"), 2);
        if (english.current) {
            label(Left, 476, Body, english.damaged ? ui("已下载资源损坏，正在使用离线版") :
                  !english.downloaded ? ui("当前使用随应用分发的离线版") : ui("当前版本    v") + std::to_wstring(english.current));
            label(Left, 517, Body, !english.checked ? ui("检查更新以获取所选频道的最新版本。") :
                  !english.available ? ui("该频道暂无可用更新。") : ui("频道版本    v") + std::to_wstring(english.available) +
                  (!english.compatible ? ui("    不兼容或低于已安装版本") : L""));
        }
        picker(Left, 573, 146, {ui("稳定频道"), ui("测试频道")}, get("beta"), [this](int v) { set("beta", v); });
        button(Left+158, 573, 151, ui("检查更新"), [this] { startJob("english"); }, false, !job);
        button(Left+321, 573, 168, ui("下载并安装"), [this] { startJob("english", "en"); }, true, !job);
        button(Left+501, 573, 210, ui("恢复内置资源"), [this] {
            if (!job && ask(ui("要移除下载的英语资源并恢复内置版本吗？"))) {
                bool ok = request("english.restore").has_value();
                english = {}; note(ok ? ui("已恢复内置版。") : ui("恢复失败。"), !ok); refresh();
            }
        }, false, !job);
    }
    void library() {
        if (!termPack.empty()) { glossary(); return; }
        tabs({ui("语言包"), ui("兴趣词库"), ui("预测模型")});
        if (section == PRE_MODELS) { modelPacks(); return; }
        picker(Left+449, 111, 126, {ui("稳定频道"), ui("测试频道")}, get("beta"), [this](int v) { set("beta", v); });
        button(Left+589, 111, 135, ui("检查更新"), [this] { startJob(family()); }, true);
        const bool readable = packs.load(family(), channel(), utf8(ui("语言包")));
        categories = {ui("全部分类")};
        for (const auto &r : packs.entries()) {
            Text group = wide(r.group.c_str());
            if (std::find(categories.begin(), categories.end(), group) == categories.end()) categories.push_back(group);
        }
        if (category >= int(categories.size())) category = 0;
        search = widget(Field, Left, 166, 226, 34, filter, [this]{ filter = value(search); results(); });
        SendMessageW(search, EM_SETCUEBANNER, TRUE, LPARAM(ui("搜索词库、分类或语言")));
        picker(Left + 238, 165, 150, {ui("全部语言"), ui("中文"), L"English", L"日本語", L"한국어", L"Español",
               L"Français", L"Deutsch", L"Português", L"Русский"}, lang, [this](int i){ lang = i; results(); });
        picker(Left + 398, 165, 173, categories, category, [this](int i){category = i; results();});
        picker(Left + 582, 165, 142, {ui("全部状态"), ui("已下载"), ui("可更新")}, guide, [this](int i){guide = i; results();});
        table(218, 301, {{ui("名称"), 191}, {ui("语言"), 74}, {ui("分类"), 112}, {ui("状态"), 127}, {ui("版本"), 94}, {ui("大小"), 90}});
        results();
        if (packs.entries().empty()) label(Left, 528, Body, readable ? ui("当前没有本地目录。选择频道后点击「检查更新」。") :
                               ui("无法读取目录，请重新检查更新。"), 0, true);
        else label(Left, 528, Body, ui("选择资源下载或更新。停用会保留文件，删除后可以再次下载。"), 1, true);
        int n = 0;
        Choices actions = {ui("下载或更新"), ui("启用"), ui("停用"), ui("删除"), ui("详细信息")};
        if (section) actions.push_back(ui("查看词条"));
        int step = section ? 122 : 146;
        for (const auto &name : actions) {
            int action = n;
            button(Left + n++ * step, 576, step - 10, name, [this, action] {
                int i = current(); if (i < 0) return;
                const auto &r = packs.entries().at(i);
                selected = r.key;
                if (action == 5) {
                    if (!r.local) { note(ui("请先下载选中的词库。"), true); return; }
                    termPack = r.key; termTitle = wide(r.title.c_str()); termKind = 0;
                    termQuery.clear(); note(); refresh(); return;
                }
                if (action == 4) {
                    Text desc = wide(r.description.c_str()) + L"\n\n" + wide((r.locale + "   " + r.group + "   " + r.key).c_str());
                    if (r.count) desc += ui("\n词条数    ") + std::to_wstring(r.count);
                    if (r.local) desc += ui("\n安装来源    ") + wide(r.channel.c_str());
                    MessageBoxW(window, desc.c_str(), wide(r.title.c_str()).c_str(), MB_OK);
                } else if (job) note(ui("请先等待下载完成。"));
                else if (!action) {
                    if (r.available) startJob(family(), selected);
                    else note(ui("此频道没有可安全安装的版本，请检查更新。"), true);
                } else if (!r.local) note(ui("请先下载选中的资源。"), true);
                else {
                    if (action == 3 && !ask(ui("确定从本机删除「") + wide(r.title.c_str()) + ui("」吗？"))) return;
                    auto ok = request(action == 1 ? "packs.enable" : action == 2 ? "packs.disable" : "packs.delete",
                                      family(), selected, channel());
                    if (ok) { note(ui("已更新资源状态。")); refresh(); }
                    else note(ui("操作未完成。请至少保留一种可用的输入方式。"), true);
                }
            }, !action);
        }
    }
    void personalDictionary() {
        const bool readable = entries.load("words");
        const auto version = entries.summary().version;
        const bool loaded = version != 0;
        const Text title = loaded ? ui("个人词库 v")+std::to_wstring(version)+L" · "+std::to_wstring(entries.size())+ui(" 词") :
            readable ? ui("尚未导入个人词库") : ui("词库损坏，请移除本机副本并重新导入");
        label(Left, 173, 392, title, 2);
        toggle(Left+402, 160, 322, ui("参与拼音预测"), "wordPack", loaded && !get("private"));
        label(Left, 211, Body, ui("选择 Android 通用的 PreludeWords1 文件。最多 5,000 词、512 KB。再次导入更高版本即可更新。"), 1, true);
        search = widget(Field, Left+421, 113, 302, 33, filter, [this]{ filter=value(search); results(); });
        SendMessageW(search, EM_SETCUEBANNER, TRUE, LPARAM(ui("搜索词条、拼音或权重")));
        table(258, 294, {{ui("词条"),199},{ui("类型"),86},{ui("读音"),276},{ui("权重"),120}});
        results();
        for(int i=0;i<2;++i) {
            button(Left+183*i, 576, 173, i ? ui("导出词库") : loaded ? ui("更新词库") : ui("导入词库"), [this,i] {
                auto path = chooseFile(window, i!=0, false, true);
                if (path.empty()) return;
                bool ok = transfer(window, i!=0, false, path, true);
                if (ok) { filter.clear(); note(i ? ui("词库已导出。") : ui("已载入个人词库。")); refresh(); }
                else note(i ? ui("无法导出，请检查文件权限。") : ui("未导入，请检查词库格式、校验值或版本。"), true);
            }, i==0, !i || loaded);
        }
        button(Left+366,576,173,ui("复制词条"),[this]{
            int i=current(); if (i<0) return;
            bool ok = copy(window,wide(entries.at(i).text));
            note(ok ? ui("已复制词条。") : ui("剪贴板正忙。"), !ok);
        },false,loaded);
        button(Left+549,576,173,ui("移除词库"),[this]{
            if (!ask(ui("从本机移除个人词库？原始文件、个人短语和记录会保留。"))) return;
            if (request("words.clear")) { filter.clear(); note(ui("已移除本机副本。")); refresh(); }
            else note(ui("无法移除词库。"), true);
        },false,loaded || !readable);
    }
    void trainingControls() {
        const bool learning = get("learn") && !get("private");
        const auto &status = entries.summary();
        const bool hasEntries = status.approved != 0;
        toggle(Left, 158, 289, ui("仅使用已训练的记录"), "reviewOnly", learning);
        label(Left+302, 166, 136, ui("自动训练"), 1);
        const std::vector<int> days{0,1,7,30};
        auto pos = std::find(days.begin(), days.end(), get("trainDays"));
        auto interval = picker(Left+439, 164, 119, {ui("仅手动"),ui("1 天"),ui("7 天"),ui("30 天")},
            pos == days.end() ? 0 : int(pos-days.begin()), [this, days](int i){set("trainDays",days.at(i));});
        EnableWindow(interval,learning);
        button(Left+569,163,155,ui("立即训练"),[this]{
            bool ok = request("history.train").has_value();
            note(ok ? ui("已更新个人预测模型") : ui("请检查选词记录、学习开关和文件权限。"),!ok);
            refresh();
        },true,learning && hasEntries);
        Text state = ui("请检查选词记录、学习开关和文件权限。");
        if (status.index) {
            state = Text(ui("已训练")) + L"  " + std::to_wstring(status.trained) + L" / " + std::to_wstring(status.approved);
            std::time_t stamp = static_cast<std::time_t>(status.trained_at);
            std::tm date{}; wchar_t buf[32]{};
            if (stamp > 0 && localtime_s(&date, &stamp) == 0 && std::wcsftime(buf,32,L"%Y-%m-%d %H:%M",&date))
                state += Text(L"    ·    ") + ui("上次训练") + L"  " + buf;
        }
        if (!learning) state = ui("当前未开启学习。可在「预测引擎」中启用或在这里删除旧记录。");
        label(Left,216,550,state,1,true);
        button(Left+569,213,155,ui("重置训练"),[this]{
            if (!ask(ui("清除训练授权和权重，保留选词记录？"))) return;
            if (!request("history.reset")) note(ui("操作未完成，请检查文件和权限。"),true);
            refresh();
        },false,hasEntries || !status.index);
        table(265,196,{{ui("输入方式"),130},{ui("编码"),155},{ui("内容"),208},{ui("次数"),74},{ui("训练"),128}});
        for (bool add : {true,false}) {
            button(Left+(add?0:147),475,137,add?ui("加入训练"):ui("移出训练"),[this,add]{
                int i = current(); if (i < 0) return;
                const auto r = entries.at(i);
                selected = r.record_key;
                auto result = request(add?"history.approve":"history.revoke", r.mode, r.code, r.text);
                note(result ? ui("已保存") : ui("请检查选词记录、学习开关和文件权限。"),!result);
                refresh();
            },false,add ? learning && entries.size() : hasEntries);
        }
        label(Left+302,479,422,ui("周期到期后，下次确认选词时更新。"),1,true);
    }
    void words() {
        tabs({ui("自定义短语"), ui("选词记录"), ui("个人词库")});
        if (section==2) { personalDictionary(); return; }
        const auto name = std::string(section ? "history." : "phrases.");
        if (!entries.load(section ? "history" : "phrases"))
            note(ui("本地文件格式错误。请先检查原始文件。"), true);
        Choices names;
        for (int m : modeIds) names.push_back(method(m));
        auto all = names; all.insert(all.begin(), ui("全部输入方式"));
        picker(Left + 414, 111, 145, all, lang, [this](int i){lang = i; results();});
        search = widget(Field, Left + 570, 112, 154, 34, filter, [this]{ filter = value(search); results(); });
        SendMessageW(search, EM_SETCUEBANNER, TRUE, LPARAM(ui("搜索编码或短语")));
        if (!section) {
            picker(Left, 169, 144, names, activePhrase, [this](int i){ activePhrase = i; });
            code = widget(Field, Left + 154, 171, 155, 33, pendingCode, [this]{ pendingCode = value(code); });
            phrase = widget(Field, Left + 319, 171, 287, 33, pendingPhrase, [this]{ pendingPhrase = value(phrase); });
            SendMessageW(code, EM_SETCUEBANNER, TRUE, LPARAM(ui("编码，如 wxsr")));
            SendMessageW(phrase, EM_SETCUEBANNER, TRUE, LPARAM(ui("短语，如 闻弦输入法")));
            button(Left + 618, 168, 106, ui("添加"), [this] {
                auto saved = request("phrases.save", pre_code(modeIds[activePhrase]), utf8(value(code)), utf8(value(phrase)));
                if (!saved) {
                    note(ui("无法保存，请检查输入方式、简码和短语"), true);
                    return;
                }
                selected = std::move(*saved);
                pendingCode.clear(); pendingPhrase.clear();
                note(ui("已添加短语。")); lang = 0; filter.clear(); refresh();
            }, true);
            table(220, 297, {{ui("输入方式"), 136}, {ui("编码"), 196}, {ui("内容"), 284}, {L"", 78}});
        } else trainingControls();
        results();
        label(Left, 524, Body, ui("本机共 ") + std::to_wstring(entries.size()) + ui(" 条。导入会合并条目，导出包含本页全部输入方式。"), 1, true);
        int n = 0;
        for (auto &title : {ui("导入 TSV"), ui("导出 TSV"), ui("移除选中"), ui("清空本页")}) {
            int action = n;
            button(Left + n++ * 183, 576, 173, title, [this, action, name] {
                if (action < 2) {
                    auto path = chooseFile(window, action == 1, section);
                    if (path.empty()) return;
                    bool ok = transfer(window, action == 1, section, path);
                    note(ok ? (action ? ui("导出完成。") : ui("导入完成。")) : ui("操作未完成，请检查文件和权限。"), !ok);
                    if (ok) refresh();
                    return;
                }
                Result result;
                if (action == 2) {
                    int i = current(); if (i < 0) return;
                    const auto r = entries.at(i);
                    result = request(name + "remove", r.mode, r.code, r.text);
                } else if (ask(section ? ui("清空所有输入方式的本地选词记录？无法撤销。") :
                                         ui("清空所有输入方式的自定义短语？无法撤销。"))) result = request(name + "clear");
                else return;
                note(result ? ui("已移除。") : ui("移除失败。"), !result);
                refresh();
            });
        }
    }

    bool styleSelector() {
        const ExtensionCatalog catalog("style");
        const auto &entries = catalog.entries;
        Choices names{ui("内置样式")};
        const int active = catalog.selected + 1;
        for (const auto &row : entries)
            names.push_back(wide(row.title.c_str()) + L" · v" + std::to_wstring(row.version) + L" · " + wide(row.key.c_str()));
        const int y = active ? 465 : 374;
        if (active) label(Left, y+1, 147, ui("样式扩展"));
        else {
            // Built-in looks and each preset group share the two rows of buttons below.
            Choices groups{ui("内置样式")};
            for (auto name : pre_preset_groups) groups.push_back(Text(ui("风格预设")) + L" · " + ui(name));
            if (lookGroup < 0) lookGroup = pre_is_preset(get("look")) ? pre_preset(get("look"))->group + 1 : 0;
            picker(Left, y, 230, groups, lookGroup, [this](int i) { lookGroup = i; refresh(); });
            names[0] = ui("样式扩展");
        }
        auto styles = picker(Left+(active ? 152 : 241), y, active ? 279 : 214, names, active, [this, entries](int i) {
            if (job) return;
            if (i) startJob("style.activate", entries.at(i-1).key);
            else startJob("style.pause");
        });
        EnableWindow(styles, !job && !entries.empty());
        button(Left+(active ? 443 : 466), y, active ? 155 : 143, ui("导入样式"), [this] {
            if (job) return;
            const auto path = chooseResource(window, ui("导入样式"));
            if (!path.empty()) startJob("style.install", path);
        }, false, !job && catalog.readable);
        button(Left+(active ? 610 : 619), y, active ? 114 : 105, catalog.readable ? ui("删除") : ui("清空"),
               [this, id = active ? entries.at(active-1).key : std::string{}] {
            if (job) return;
            auto title = id.empty() ? ui("清空损坏的扩展库？") : ui("移除样式？");
            if (ask(Text(title) + L"\n" + ui("只删除应用内的副本。")))
                startJob(id.empty() ? "style.reset" : "style.remove", id);
        }, false, !job && (active || !catalog.readable));
        return active != 0;
    }
    void looks() {
        const bool custom = styleSelector();
        input = widget(Preview, Left, 111, Body, custom ? 339 : 249, ui("候选窗预览，方向键选择，Page Up 和 Page Down 翻页"));
        button(Left+619,528,104,plainSample ? ui("配套背景") : ui("纯色背景"),[this] {
            plainSample = !plainSample;
            note(ui("仅切换预览的背景")); refresh();
        });
        const int look = get("look"), end = int(std::size(pre_looks));
        const bool preset = pre_is_preset(look);
        const int columns = lookGroup ? 4 : 6, step = (Body + 9) / columns;
        if (!custom) for (int i = 0, slot = 0; i < end; ++i) {
            if (lookGroup != (pre_is_preset(i) ? pre_preset(i)->group + 1 : 0)) continue;
            widget(Choice, Left + slot % columns * step, 427 + (slot / columns) * 48, step - 9, 40, ui(pre_looks[i].name),
                [this, i] { set("look", i); }, look == i, i);
            ++slot;
        }
        Choices swatches{ui("推荐强调色")};
        for (auto &color : pre_swatches) swatches.push_back(ui(color.name));
        if (!custom) {
            accentPicker = picker(Left, 528, 204, swatches, get("accent"), [this](int i){ set("accent", i); });
            EnableWindow(accentPicker, !preset);
        }
        picker(Left + 217, 528, 160, {ui("跟随系统"), ui("浅色"), ui("深色")}, get("theme"),
               [this](int i){ set("theme", i); });
        Choices sizes;
        for (int n = 10; n <= 22; ++n) sizes.push_back(std::to_wstring(n) + L" pt");
        label(Left + 390, 530, 117, ui("候选字号"));
        picker(Left + 518, 528, 95, sizes, get("fontSize") - 10, [this](int i){ set("fontSize", i + 10); });
        if (!custom) toggle(Left, 583, 232, ui("按样式记住颜色"), "rememberAccent");
        toggle(Left + 245, 583, 232, ui("竖向排列候选词"), "vertical");
        if (!custom) toggle(Left + 490, 583, 232, ui("减少装饰"), "quiet");
    }
    void tools() {
        const Choices names = {ui("表情"), ui("人物"), ui("情感与爱心"), ui("动物与自然"), ui("食物与饮料"), ui("旅行与地点"),
                               ui("活动"), ui("物品"), ui("符号"), ui("旗帜"), ui("颜文字"), ui("常用符号")};
        picker(Left, 115, 196, names, category, [this](int i){category = i; filter.clear(); guide = 0; refresh();});
        search = widget(Field, Left + 208, 116, 328, 34, filter, [this]{ filter = value(search); });
        SendMessageW(search, EM_SETCUEBANNER, TRUE, LPARAM(ui("例如 zhu、pig 或 汉字")));
        button(Left + 548, 114, 83, ui("搜索"), [this]{ filter = value(search); guide = 0; refresh(); }, true);
        button(Left + 641, 114, 83, ui("清除"), [this]{filter.clear(); guide = 0; refresh();});
        auto query = !filter.empty() ? utf8(filter) : category == 10 ? "ywz" : category == 11 ? "fh" : "emoji" + std::to_string(category + 1);
        auto values = take(prelude_assist(resources.get(), query.c_str())).value_or("");
        auto items = split(values, '\n');
        if (items[0].empty()) items.clear();
        const int n = category == 10 ? 4 : 9, step = n * 7;
        int count = std::max(1, (int(items.size()) + step - 1) / step);
        guide = std::clamp(guide, 0, count - 1);
        for (int i = 0; i < step && guide * step + i < int(items.size()); i++) {
            auto item = wide(items[guide * step + i].c_str());
            widget(n == 4 ? Plain : Chip, Left + i % n * (Body / n), 177 + i / n * 53, Body / n - 7, 46,
                   item, [this, item] { bool ok = copy(window, item); note(ok ? ui("已复制。") : ui("剪贴板正忙。"), !ok); });
        }
        if (items.empty()) label(Left, 201, Body, ui("没有匹配的表情。输入一个汉字可在下方查询读音。"), 0, true);
        button(Left, 563, 105, ui("上一页"), [this]{ --guide; refresh(); }, false, guide > 0);
        label(Left + 124, 566, 86, std::to_wstring(guide + 1) + L" / " + std::to_wstring(count));
        button(Left + 210, 563, 105, ui("下一页"), [this]{ ++guide; refresh(); }, false, guide + 1 < count);
        if (!filter.empty()) {
            auto reading = take(prelude_assist(resources.get(), ("reading:" + query).c_str()));
            if (reading && !reading->empty()) label(Left + 358, 565, 355, filter + L"    " + wide(reading->c_str()), 2);
        }
    }
    RECT board() const { return rect(Left+10, 133, 328, 328); }
    void chooseStroke(size_t i) {
        if (i >= pen.choices.size()) return;
        if (pen.output.size() >= 256) { note(ui("已满 256 个字，请先复制并清空。"), true); return; }
        pen.output += wide(pen.choices[i].text.c_str());
        pen.clear(window); note(); refresh();
    }
    void inkPage() {
        for (int i=0; i<12; ++i) {
            auto cell = widget(InkCell, Left+366+122*(i%3), 123+89*(i/3), 114, 81,
                size_t(i) < pen.choices.size() ? wide(pen.choices[i].text.c_str()) : Text{},
                [this,i]{chooseStroke(i);}, false, i);
            if (size_t(i) >= pen.choices.size()) EnableWindow(cell,FALSE);
        }
        button(Left, 493, 149, ui("撤一笔"), [this]{pen.undo(window); refresh();});
        button(Left+160, 493, 126, ui("重写"), [this]{pen.clear(window); refresh();});
        toggle(Left+458, 487, 266, ui("生僻字读音"), "readings");
        auto field = widget(Field, Left, 560, 396, 41, pen.output);
        SendMessageW(field, EM_SETREADONLY, TRUE, 0);
        SendMessageW(field, EM_SETSEL, pen.output.size(), pen.output.size());
        SendMessageW(field, EM_SCROLLCARET, 0, 0);
        button(Left+411, 562, 87, ui("删一字"), [this]{
            if (!pen.output.empty()) pen.output.pop_back();
            refresh();
        }, false, !pen.output.empty());
        button(Left+508, 562, 86, ui("清空"), [this]{pen.output.clear(); refresh();}, false, !pen.output.empty());
        button(Left+604, 562, 120, ui("复制"), [this]{
            bool ok = copy(window, pen.output);
            note(ok ? ui("已复制，可粘贴到当前应用。") : ui("无法访问剪贴板。"), !ok);
        }, true, !pen.output.empty());
    }
    void drawInkCell(HDC dc, RECT r, const Widget &w, bool active) {
        const size_t i = size_t(w.detail);
        if (i >= pen.choices.size()) {
            box(dc, r, tile, line);
            if (i == 4) text(dc, r, pen.points.empty() ? ui("等待书写") : ui("识别中…"), muted, 1, DT_CENTER);
            return;
        }
        box(dc, r, active || !i ? tint : tile, active ? accent : line);
        const auto &row = pen.choices[i];
        RECT glyph = r, reading = r;
        if (get("readings") && !row.reading.empty()) {
            glyph.bottom -= px(17);
            reading.top += px(45);
            text(dc, reading, wide(row.reading.c_str()), muted, 1, DT_CENTER);
        }
        text(dc, glyph, wide(row.text.c_str()), !i ? accent : fg, 3, DT_CENTER);
    }
    void system() {
        const Choices choices{ui("选中首选项"), ui("保留原始输入"), ui("舍弃剩余输入")};
        label(Left, 126, 260, ui("切换输入法时"));
        picker(Left + 283, 125, 270, choices, get("onSwitch"), [this](int i){set("onSwitch", i);});
        label(Left, 184, 260, ui("主动结束输入时"));
        picker(Left + 283, 183, 270, choices, get("onClose"), [this](int i){set("onClose", i);});
        label(Left, 224, Body, ui("离开当前编辑器、锁屏或进入密码框时，未完成的输入始终取消。"), 1, true);
        toggle(Left, 270, 354, ui("退格优先撤销部分选词"), "undoPick");
        toggle(Left + 368, 270, 354, ui("默认使用中文标点"), "punctuation");
        toggle(Left, 311, Body, ui("仅在候选栏显示原始输入"), "panelPreedit");
        label(Left, 353, Body, ui("剪贴板"), 2);
        label(Left, 387, Body, ui("仅在按下 Ctrl + Shift + F11 时读取一次，选中候选后才粘贴，不加入学习记录。"), 1, true);
        toggle(Left, 434, 354, ui("开启剪贴板建议"), "clipboard");
        toggle(Left + 368, 434, 354, ui("提取复制文本中的验证码"), "otp", get("clipboard"));
        button(Left, 545, 208, ui("Windows 语言设置"), []{
            ShellExecuteW(nullptr, L"open", L"ms-settings:regionlanguage", nullptr, nullptr, SW_SHOWNORMAL);
        });
        button(Left + 222, 545, 190, ui("快捷键和教程"), [this]{go(Guide);});
        toggle(Left+427, 538, 297, ui("首次打开新版本时显示提示"), "announce");
    }
    void tutorial() {
        const std::pair<Text, Text> rows[] = {
            {L"Shift", ui("临时切换英文直通，再按一次返回原输入法")},
            {L"Ctrl + Shift + G", ui("沿快捷列表切换输入方式")},
            {L"Ctrl + Shift + F9", ui("全部输入法")},
            {L"Ctrl + Shift + E", ui("切换英文预测，Tab 确认补全，原始按键实时输入")},
            {L"Ctrl + .", ui("切换中英文标点")},
            {L"Ctrl + Shift + F12", ui("切换拼音和五笔")},
            {L"Ctrl + Shift + ;", ui("展开表情工具，输入拼音或英文关键词")},
            {L"Ctrl + Shift + F11", ui("显示本次剪贴板建议，需要先在输入设置中开启")},
            {L"Page Up / Page Down", ui("翻页。方向键移动，回车提交原始输入，Esc 取消")}
        };
        int y = 117;
        for (auto &[key, action] : rows) {
            label(Left, y, 211, key); label(Left + 222, y, 498, action, 0, true);
            y += 35;
        }
        label(Left, 448, 346, ui("在全拼中试用"), 2);
        button(Left+365,443,170,ui("查看兴趣词库"),[this]{go(Library,1);});
        button(Left+545,443,170,ui("试写三个「牛」"),[this]{go(Handwriting);});
        int i = 0;
        for (auto v : {L"chanpinluxiantu", L"cplxt", L"jiagou", L"cifang",
                       L"v20240229", L"v12.5*4", L"uriyue", L"vvzhu"}) {
            button(Left + 180 * (i % 4), 496 + 49 * (i / 4), 170, v, [this,v]{ trySample(0, v); });
            ++i;
        }
        label(Left, 596, Body, ui("全拼或简拼输入「产品路线图」。输入 jiagou 选「架构」，输入 cifang 找 ^。"), 1, true);
    }

    void build() {
        RECT client{};
        if (!GetClientRect(window, &client) || !client.right || !client.bottom) {
            rebuild = false;
            return;
        }
        cx = client.right; cy = client.bottom;
        scale = std::min(double(cx) / Width, double(cy) / Height);
        offsetX = (cx - px(Width)) / 2; offsetY = (cy - px(Height)) / 2;
        drawing = true;
        rebuild = false;
        const int focus = GetFocus() ? GetDlgCtrlID(GetFocus()) : -1;
        SendMessageW(window, WM_SETREDRAW, FALSE, 0);
        for (auto &w : widgets) DestroyWindow(w.handle);
        list = input = search = code = phrase = accentPicker = nullptr;
        borders.clear(); widgets.clear(); entries.clear(); labels.clear(); shown.clear(); card.clear();
        packs = {};
        read(); visuals();
        for (int i = 0; i < PageCount; i++)
            widget(Nav, 13, 100 + i * 48, 160, 44, ui(pages[i]), [this, i]{go(i);}, i == page, i);
        auto language = picker(14,596,158, {L"简体中文",L"English",L"日本語",L"한국어",L"Español",
               L"Français",L"Deutsch",L"Português",L"Русский",ui("跟随系统")},
               get("uiLanguage"), [this](int i){ if (set("uiLanguage",i)) note(); });
        switch (page) {
        case Home: home(); break;
        case Methods: methodPage(); break;
        case Prediction: prediction(); break;
        case Library: library(); break;
        case Words: words(); break;
        case Looks: looks(); break;
        case Toolbox: tools(); break;
        case Handwriting: inkPage(); break;
        case System: system(); break;
        case Guide: tutorial(); break;
        }
        drawing = false;
        SendMessageW(window, WM_SETREDRAW, TRUE, 0);
        if (focus == GetDlgCtrlID(language)) SetFocus(language);
        else if (page == Home) SetFocus(input);
        else if (focus >= 200 && focus - 200 < int(widgets.size())) SetFocus(widgets[focus - 200].handle);
        RedrawWindow(window, nullptr, nullptr, RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_ERASE | RDW_FRAME);
    }
    bool process(MSG &msg) {
        if (page == Toolbox && msg.message == WM_KEYDOWN && msg.hwnd == search && msg.wParam == VK_RETURN) {
            filter = value(search); guide = 0; refresh(); return true;
        }
        if (!input || (page != Looks && page != Home)) return false;
        if (page == Looks) {
            if (msg.hwnd != input) return false;
            int hit = PRE_MISS, next = sampleIndex;
            if (msg.message == WM_MOUSEWHEEL) {
                hit = GET_WHEEL_DELTA_WPARAM(msg.wParam)>0 ? PRE_PREV_HIT : PRE_NEXT_HIT;
            } else if (msg.message == WM_LBUTTONDOWN) {
                SetFocus(input);
                RECT r{}; GetClientRect(input,&r);
                hit = card.hit(GET_X_LPARAM(msg.lParam)-(r.right-card.width())/2,
                               GET_Y_LPARAM(msg.lParam)-(r.bottom-card.height())/2);
            } else if (msg.message == WM_KEYDOWN) {
                if (msg.wParam == VK_PRIOR) hit = PRE_PREV_HIT;
                else if (msg.wParam == VK_NEXT) hit = PRE_NEXT_HIT;
                else if (msg.wParam == VK_LEFT || msg.wParam == VK_UP) --next;
                else if (msg.wParam == VK_RIGHT || msg.wParam == VK_DOWN) ++next;
                else if (msg.wParam >= '1' && msg.wParam <= '9') hit = int(msg.wParam-'1');
                else return false;
            } else return false;
            if (hit != PRE_MISS) next = pre_sample_move(sampleIndex,get("vertical") ? 3 : prelude_page_size(trial.get()),hit);
            if (next != sampleIndex && next >= 0 && next < PRE_SAMPLE_WORDS) {
                sampleIndex = next;
                InvalidateRect(input,nullptr,FALSE);
            }
            return true;
        }
        if (msg.hwnd != input) return false;
        if (msg.message == WM_LBUTTONDOWN) {
            SetFocus(input);
            RECT r{}; GetClientRect(input, &r);
            auto i = card.hit(GET_X_LPARAM(msg.lParam) - (r.right - card.width()) / 2,
                              GET_Y_LPARAM(msg.lParam) - px(61));
            const int before = currentMode();
            if (i >= 0 && prelude_trial_choose(trial.get(), card.revision, i)) {
                InvalidateRect(input, nullptr, FALSE);
                if (before != currentMode()) refresh();
            } else if (i == PRE_PREV_HIT || i == PRE_NEXT_HIT) type(i == PRE_PREV_HIT ? PRE_PAGE_UP : PRE_PAGE_DOWN);
            return true;
        }
        if (msg.message == WM_MOUSEWHEEL && card.pages()) {
            type(GET_WHEEL_DELTA_WPARAM(msg.wParam) > 0 ? PRE_PAGE_UP : PRE_PAGE_DOWN);
            return true;
        }
        if (msg.message == WM_KEYUP && shiftKey(msg.wParam)) {
            if (shift) type(PRE_TOGGLE);
            shift = false;
            return true;
        }
        if (msg.message != WM_KEYDOWN) return false;
        auto mods = modifiers();
        if (shiftKey(msg.wParam)) {
            if (!(msg.lParam & (1L << 30))) shift = !(mods & ~PRE_SHIFT);
            return true;
        }
        shift = false;
        auto key = translate(msg.wParam, msg.lParam, mods);
        if (type(key, mods)) return true;
        return key && key != PRE_TAB;
    }
    LRESULT event(UINT m, WPARAM wp, LPARAM lp) {
        switch (m) {
        case WM_CLOSE:
            if (job) {
                MessageBoxW(window, ui("资源校验尚未完成，请稍后再关闭设置。"), L"闻弦", MB_OK);
                return 0;
            }
            DestroyWindow(window); return 0;
        case WM_DESTROY: PostQuitMessage(0); return 0;
        case WM_ACTIVATE: if (LOWORD(wp) == WA_INACTIVE) shift = false; break;
        case WM_SETTINGCHANGE:
            if (!drawing && !get("theme") && dark != systemDark()) refresh();
            break;
        case Rebuild: build(); return 0;
        case Downloaded: downloaded(); return 0;
        case Pen::Ready:
            if (pen.complete(wp) && page==Handwriting) {
                if (pen.choices.empty()) note(ui("识别失败，请检查手写资源或重写。"), true);
                refresh();
            }
            return 0;
        case WM_TIMER:
            if (wp==Pen::Timer && page==Handwriting) pen.recognize(window, resources.get());
            return 0;
        case WM_CAPTURECHANGED:
            if (pen.down) { pen.down=false; pen.undo(window); refresh(); }
            break;
        case WM_LBUTTONDOWN: case WM_MOUSEMOVE: case WM_LBUTTONUP: {
            if (page != Handwriting) break;
            POINT pt{GET_X_LPARAM(lp), GET_Y_LPARAM(lp)};
            const auto target=board();
            if (m==WM_LBUTTONDOWN) {
                if (!PtInRect(&target, pt)) break;
                if (pen.points.size()>=8192*3) { note(ui("笔迹过长，请撤销或重写。"),true); break; }
                pen.invalidate(window);
                for (auto &w : widgets) if (w.kind==InkCell) {
                    EnableWindow(w.handle,FALSE);
                    SetWindowTextW(w.handle,L"");
                    InvalidateRect(w.handle,nullptr,FALSE);
                }
                note();
                SetCapture(window);
                pen.down=true;
            }
            if (!pen.down) break;
            pen.add(pt,target,m==WM_LBUTTONDOWN);
            if (m==WM_LBUTTONUP) {
                pen.down=false;
                ReleaseCapture();
                SetTimer(window,Pen::Timer,130,nullptr);
            }
            InvalidateRect(window, &target, FALSE);
            return 0;
        }

        case WM_SIZE: {
            if (wp == SIZE_MINIMIZED || !LOWORD(lp) || !HIWORD(lp)) return 0;
            if (cx != LOWORD(lp) || cy != HIWORD(lp)) refresh();
            return 0;
        }
        case WM_GETMINMAXINFO: {
            auto *info = reinterpret_cast<MINMAXINFO *>(lp);
            info->ptMinTrackSize = {790, 588};
            return 0;
        }
        case WM_DPICHANGED: {
            auto *r = reinterpret_cast<RECT *>(lp);
            SetWindowPos(window, nullptr, r->left, r->top, r->right-r->left, r->bottom-r->top, SWP_NOZORDER);
            return 0;
        }
        case WM_ERASEBKGND: return 1;
        case WM_PAINT: paint(); return 0;
        case WM_MEASUREITEM: {
            auto &mi = *reinterpret_cast<MEASUREITEMSTRUCT *>(lp);
            if (mi.CtlType == ODT_COMBOBOX) { mi.itemHeight=px(32); return TRUE; }
            if (mi.CtlType != ODT_LISTVIEW) break;
            mi.itemHeight = px(33);
            return TRUE;
        }
        case WM_DRAWITEM:
            if (!drawing) draw(*reinterpret_cast<DRAWITEMSTRUCT *>(lp));
            return TRUE;
        case WM_CTLCOLORSTATIC: case WM_CTLCOLOREDIT: case WM_CTLCOLORLISTBOX:
            SetTextColor(reinterpret_cast<HDC>(wp), fg);
            SetBkColor(reinterpret_cast<HDC>(wp), tile);
            return LRESULT(surface);
        case WM_COMMAND: {
            if (drawing || rebuild) return 0;
            int index = LOWORD(wp) - 200;
            if (index < 0 || index >= int(widgets.size())) break;
            auto &w = widgets[index];
            if (w.handle != reinterpret_cast<HWND>(lp)) return 0;
            if (w.kind == Field && (HIWORD(wp)==EN_KILLFOCUS || HIWORD(wp)==EN_SETFOCUS)) {
                for (const auto &[field,r] : borders) if (field==w.handle) InvalidateRect(window,&r,FALSE);
            }
            const int change = w.kind == Field ? EN_CHANGE : w.kind == Combo ? CBN_SELCHANGE : BN_CLICKED;
            if (HIWORD(wp) == change && w.action) {
                auto action = w.action;
                action();
            }
            return 0;
        }
        }
        return DefWindowProcW(window, m, wp, lp);
    }
    static LRESULT CALLBACK callback(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
        auto *s = reinterpret_cast<Settings *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
        if (msg == WM_NCCREATE) {
            s = static_cast<Settings *>(reinterpret_cast<CREATESTRUCTW *>(lp)->lpCreateParams);
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, LONG_PTR(s)); s->window = hwnd;
        }
        return s ? s->event(msg, wp, lp) : DefWindowProcW(hwnd, msg, wp, lp);
    }
public:
    ~Settings() {
        for (auto font : fonts) if (font) DeleteObject(font);
        if (paper) DeleteObject(paper);
        if (surface) DeleteObject(surface);
    }
    int run(HINSTANCE instance, int show) {
        SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
        INITCOMMONCONTROLSEX controls{sizeof controls, ICC_LISTVIEW_CLASSES | ICC_STANDARD_CLASSES};
        InitCommonControlsEx(&controls);
        WNDCLASSW wc{};
        wc.lpfnWndProc = callback;
        wc.hInstance = instance;
        wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
        wc.hIcon = LoadIconW(instance, MAKEINTRESOURCEW(1));
        wc.lpszClassName = L"PreludeSettingsWindow";
        if (!RegisterClassW(&wc)) return 1;
        resources.reset(prelude_load_user(utf8(directory() + L"data").c_str(), nullptr));
        trial.reset(prelude_create(resources.get(), PRE_TRIAL));
        prelude_trial_boundary(trial.get(), [](const char *text, size_t end) {
            return previousUnit(wide(text), end);
        });
        auto dpi = GetDpiForSystem();
        RECT r{0,0,MulDiv(Width, dpi, 96),MulDiv(Height, dpi, 96)}, work{};
        SystemParametersInfoW(SPI_GETWORKAREA, 0, &work, 0);
        DWORD style = WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN;
        AdjustWindowRectExForDpi(&r, style, FALSE, 0, dpi);
        auto w = std::min(r.right - r.left, work.right - work.left);
        auto h = std::min(r.bottom - r.top, work.bottom - work.top);
        if (!CreateWindowExW(WS_EX_CONTROLPARENT, wc.lpszClassName, L"闻弦  ·  Prelude", style,
                (work.right + work.left - w) / 2, (work.top + work.bottom - h) / 2, w, h,
                nullptr, nullptr, instance, this)) return 2;
        news = prelude_option(nullptr,"announce",-1)==1 && prelude_option(nullptr,"seen",-1)<2;
        ShowWindow(window, show);
        build();
        if (news) prelude_option(nullptr,"seen",2);
        MSG msg{};
        while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
            if (msg.message == Rebuild && !rebuild) continue;
            if (!process(msg) && !IsDialogMessageW(window, &msg)) {
                TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }
        }
        return int(msg.wParam);
    }
};
} // namespace prelude::settings

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR, int show) {
    const auto com = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    int result;
    {
        prelude::settings::Settings app;
        result = app.run(instance, show);
    }
    if (SUCCEEDED(com)) CoUninitialize();
    return result;
}
