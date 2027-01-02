#include "client.h"
#include "catalog.h"
#include "ribbon.h"
#include "../labels.h"
#include "../paste.h"
#include "../terminal_focus.h"
#include <xkbcommon/xkbcommon-keysyms.h>
#define XK(name) XKB_KEY_##name
#include "../keymap.h"
#include <algorithm>
#include <chrono>
#include <cstring>
#include <utility>
#include <glib.h>
#include <glib-unix.h>

namespace prelude::direct {
namespace {
// Private ABI of platforms/src/local/link.rs. The wire protocol, timeout,
// credentials, framing and response validation are shared with the TUI.
struct Link;
struct State {
    PreludeView view;
    PreludeAppearance appearance;
    PreKeyStyle custom;
    int32_t pageSize, panelPreedit, methods, uiLanguage;
};
enum Command : uint32_t { View, Reset, Key, Select, Ack, Paste };
extern "C" {
Link *prelude_link_open(int32_t resident, uint32_t wait);
void prelude_link_context(Link *, const char *);
void prelude_link_close(Link *);
int32_t prelude_link_clipboard(Link *, const char *(*)(void *), void *, State *);
int32_t prelude_link_event(Link *, uint32_t, uint32_t, uint32_t, uint64_t, State *);
}
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

#ifdef PRELUDE_GUI
bool openSettings() {
    // The settings package may be absent even in a GUI-capable build.
    if (!g_file_test(PRELUDE_GUI, G_FILE_TEST_IS_EXECUTABLE)) return false;
    gchar path[] = PRELUDE_GUI;
    gchar *argv[] = {path, nullptr};
    return g_spawn_async("/", argv, nullptr,
                         GSpawnFlags(G_SPAWN_STDOUT_TO_DEV_NULL | G_SPAWN_STDERR_TO_DEV_NULL),
                         nullptr, nullptr, nullptr, nullptr);
}
#endif
} // namespace

struct Client::Data {
    const bool resident;
    explicit Data(bool all) : resident(all) {}
    std::unique_ptr<Link, decltype(&prelude_link_close)> link{nullptr, prelude_link_close};
    LinuxKeymap keys;
    std::optional<bool> settingsPress; // empty while F10 is up, otherwise who handled the press
    State current{};
    Ribbon ribbon;
    Ribbon::Recording image;
    int hover = Ribbon::None, pressed = Ribbon::None;
    uint64_t pressedRevision = 0;
    Clock::time_point notice{}, retry{};
    std::function<void()> yield;
    std::optional<TerminalFocusWatch> terminal;
    guint terminalEvent = 0;

    ~Data() { disconnectWatch(); }
    void disconnectWatch() {
        if (terminalEvent) g_source_remove(std::exchange(terminalEvent, 0));
    }
    void watch() {
        if (!yield || terminal) return;
        if (terminal.emplace().fd() < 0) return;
        terminalEvent = g_unix_fd_add(terminal->fd(), G_IO_IN, [](int, GIOCondition, gpointer ctx) -> gboolean {
            auto *d = static_cast<Data *>(ctx);
            if (d->terminal->claimed()) {
                // A toolkit callback may synchronously destroy this client.
                auto notify = d->yield;
                notify();
            }
            return G_SOURCE_CONTINUE;
        }, this);
    }

    bool visible() const {
        const auto &v = current.view;
        return link && (v.composing || v.count || current.methods || notice > Clock::now());
    }
    void close() {
        disconnectWatch();
        terminal.reset();
        link.reset();
        current = {};
        keys = {};
        notice = {};
        hover = pressed = Ribbon::None;
        image = {};
        ribbon = {};
    }

    std::optional<Edit> event(Command op, uint32_t arg = 0, uint32_t mods = 0, uint64_t revision = 0) {
        if (!link) {
            if (op != Key || Clock::now() < retry) return {};
            link.reset(prelude_link_open(resident, 0));
            if (!link) {
                retry = Clock::now() + 250ms;
                return {};
            }
        }
        // The previous strings belong to the link. Read only numeric fields
        // from this snapshot once the next message has been sent.
        const auto before = current;
        std::optional<std::string> clip;
        const int result = op != Paste ? prelude_link_event(link.get(), op, arg, mods, revision, &current)
            : prelude_link_clipboard(link.get(), [](void *data) -> const char * {
                auto &text = *static_cast<std::optional<std::string> *>(data);
                text = clipboardText();
                return text ? text->c_str() : nullptr;
            }, &clip, &current);
        if (result < 0) {
            close();
            return Edit{}; // clear stale preedit, let this key reach its target
        }
        const auto &v = current.view;
        if (op == View && before.view.revision == v.revision &&
            before.panelPreedit == current.panelPreedit && before.uiLanguage == current.uiLanguage &&
            !std::memcmp(&before.appearance, &current.appearance, sizeof(current.appearance)) &&
            !std::memcmp(&before.custom, &current.custom, sizeof(current.custom)) &&
            (notice == Clock::time_point{} || notice > Clock::now())) return {};
        if (op != View && !result && before.view.revision == v.revision) return {};
        if (op != View && op != Ack) {
            const bool switched = op == Key && result &&
                ((before.view.revision && before.view.mode != v.mode) || arg == PRE_TOGGLE ||
                 arg == PRE_PUNCTUATION || before.methods != current.methods);
            notice = switched && !v.composing && !v.count ? Clock::now() + 900ms : Clock::time_point{};
        } else if (notice <= Clock::now()) {
            notice = {};
        }
        if (v.revision != before.view.revision) pressed = hover = Ribbon::None;
        return Edit{v.commit, current.panelPreedit ? "" : v.preedit, v.cursor, result == 1};
    }
};

Client::Client(bool resident) : data_(std::make_unique<Data>(resident)) {
    if (resident) data_->link.reset(prelude_link_open(true, 8000));
}
Client::~Client() = default;
void Client::onTerminalFocus(std::function<void(Edit)> deliver) {
    data_->yield = [this, deliver = std::move(deliver)] {
        if (auto edit = yieldToTerminal()) deliver(std::move(*edit));
    };
}
void Client::reset() {
    data_->settingsPress.reset();
    data_->close();
}
void Client::clear() {
    auto &d = *data_;
    if (d.link) d.event(Reset);
    d.keys = {};
    d.settingsPress.reset();
    d.notice = {};
    d.hover = d.pressed = Ribbon::None;
}
void Client::context(const std::string &before) {
    if (data_->link) prelude_link_context(data_->link.get(), before.c_str());
}
void Client::delivered() {
    auto &d = *data_;
    if (d.resident && d.link) d.event(Ack, 0, 0, d.current.view.revision);
}

std::optional<Edit> Client::yieldToTerminal() {
    // This also applies when the inner shell is in direct mode. Let
    // Ctrl+Space reach the terminal and never arm a desktop Shift tap.
    auto &d = *data_;
    d.keys = {};
    d.settingsPress.reset();
    // Even an expired notice may not have been erased on screen yet.
    if (d.visible() || d.notice != Clock::time_point{}) {
        clear();
        return Edit{}; // hide stale preedit, leave this key unhandled
    }
    return {};
}
std::optional<Edit> Client::key(uint32_t sym, uint32_t mask, bool release) {
    if (prelude_tui_focused()) return yieldToTerminal();
    std::optional<Edit> edit;
    data_->keys.translateKey(sym, mask, release, [&](unsigned code, unsigned mods) {
        if (code == ' ' && (mods & ~PRE_CAPS) == PRE_CTRL) {
            code = PRE_TOGGLE;
            mods = 0;
        }
        edit = data_->event(Key, code, mods);
        return edit && edit->handled;
    }, [&] {
        // A guest inside an application must not read its clipboard.
        if (!data_->resident || !data_->link) return false;
        edit = data_->event(Paste);
        return edit && edit->handled;
    });
#ifdef PRELUDE_GUI
    // The keymap disarms a pending Shift tap. Keep the first F10 decision
    // through repeats and release, even if modifiers or the package change.
    if (data_->resident && sym == XKB_KEY_F10) {
        auto &press = data_->settingsPress;
        if (!release && !press.has_value())
            press = preModifiers(mask & ~2u) == (PRE_CTRL | PRE_SHIFT) && openSettings();
        const bool handled = press.value_or(false);
        if (release) press.reset();
        if (handled) {
            const auto &now = data_->current;
            const bool inline_ = data_->link && now.view.preedit && !now.panelPreedit;
            return Edit{{}, inline_ ? now.view.preedit : "", inline_ ? now.view.cursor : 0, true};
        }
    }
#endif
    return edit;
}
std::optional<Edit> Client::finish() {
    if (!data_->link) return {};
    return data_->event(Key, PRE_FINISH);
}
std::optional<Edit> Client::refresh() {
    if (!data_->link) return {};
    if (prelude_tui_focused()) return yieldToTerminal();
    return data_->event(View);
}
std::optional<Edit> Client::page(bool next) {
    if (!data_->visible()) return {};
    return data_->event(Key, next ? PRE_PAGE_DOWN : PRE_PAGE_UP);
}
bool Client::press(int x, int y) {
    auto &d = *data_;
    d.pressedRevision = d.current.view.revision;
    d.pressed = d.ribbon.hit(x, y);
    return d.pressed != Ribbon::None;
}
std::optional<Edit> Client::click(int x, int y) {
    auto &d = *data_;
    const int hit = std::exchange(d.pressed, Ribbon::None);
    if (!d.visible() || hit == Ribbon::None || d.ribbon.hit(x, y) != hit ||
        d.current.view.revision != d.pressedRevision) return {};
    if (hit < 0) return page(hit == Ribbon::Next);
    return d.event(Select, hit, 0, d.pressedRevision);
}
bool Client::hover(int x, int y) {
    auto &d = *data_;
    const int next = d.ribbon.hit(x, y);
    if (next == d.hover) return false;
    d.hover = next;
    d.image = d.ribbon.record(next);
    return true;
}

bool Client::layout(int width, bool dark) {
    auto &d = *data_;
    if (!d.visible()) return false;
    d.watch();
    const auto &v = d.current.view;
    const auto &a = d.current.appearance;
    auto &r = d.ribbon;
    r = {};
    r.maxWidth = width;
    r.style = size_t(a.look) < looks::materials.size() ? a.look : 0;
    r.accent = size_t(a.accent) < looks::accents.size() ? a.accent : 0;
    r.dark = a.theme == 2 || (a.theme == 0 && dark);
    r.fontSize = a.fontSize;
    r.vertical = a.vertical;
    r.quiet = a.quiet;
    r.custom = d.current.custom;
    r.selected = v.highlighted;
    if (d.current.methods) {
        r.title = panelLabel(d.current.uiLanguage, "全部输入法");
    } else if (*v.preedit) {
        r.title = v.preedit;
        r.caret = g_utf8_offset_to_pointer(v.preedit, std::min<long>(g_utf8_strlen(v.preedit, -1), v.cursor)) - v.preedit;
    } else if (v.count) {
        r.title = "English   Tab";
    } else {
        // Match the desktop controller's compact name and its US layout
        // label for literal input, without requiring a desktop connection.
        r.title = v.mode == PRE_ENGLISH ? "en"
            : PRELUDE_METHOD_LABEL " (" + modeText(v, d.current.uiLanguage) + ")";
    }
    const int pages = v.total ? 1 + (v.total - 1) / d.current.pageSize : 1;
    r.pagination(v.page, pages, v.page != 0, v.page < pages - 1);
    const bool numbered = numberedCandidates(v, d.current.methods);
    for (int i = 0; i < v.count; ++i)
        r.items.push_back({numbered ? std::to_string(i + 1) : "", label(v, i)});
    d.image = r.record(d.hover);
    return bool(d.image.surface);
}

std::optional<Edit> Client::choose(int index) {
    auto &d = *data_;
    if (!d.visible() || index < 0 || index >= d.current.view.count) return {};
    return d.event(Select, index, 0, d.current.view.revision);
}
Listing Client::listing() const {
    const auto &r = data_->ribbon;
    Listing list{r.title, r.caret, {}, r.selected, r.page, r.pages, r.vertical};
    for (const auto &item : r.items) list.items.push_back({item.label, item.text});
    return list;
}

int Client::width() const { return data_->ribbon.width; }
bool Client::indicator() const { return data_->ribbon.items.empty() && data_->ribbon.caret < 0; }
int Client::height() const { return data_->ribbon.height; }
bool Client::verticalList() const { return data_->ribbon.vertical && !data_->ribbon.items.empty(); }
void Client::paint(cairo_t *cr) const {
    if (!data_->image.surface) return;
    cairo_save(cr);
    cairo_set_operator(cr, CAIRO_OPERATOR_SOURCE);
    cairo_set_source_surface(cr, data_->image.surface.get(), 0, 0);
    cairo_paint(cr);
    cairo_restore(cr);
}
bool Client::paint(void *pixels, int w, int h, int stride, double scale) const {
    return data_->image.paint(pixels, w, h, stride, scale);
}
} // namespace prelude::direct
