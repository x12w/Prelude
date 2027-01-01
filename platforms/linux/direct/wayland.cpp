#include "../global/keyboard.h"
#include "../global/popup.h"
#include "input-method-client.h"
#include "input-method-unstable-v2-client.h"
#include "virtual-keyboard-unstable-v1-client.h"
#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <glib.h>
#include <unistd.h>

namespace prelude::global {
namespace {
using Context = zwp_input_method_context_v1;
using Grab = zwp_input_method_keyboard_grab_v2;

// Both text-input protocols assign bits 6/7 to hidden and sensitive input.
// The v1 purpose 9 is date, whereas the v3 purpose 9 is PIN.
bool restricted(uint32_t hints, uint32_t purpose, bool v2) {
    return (hints & 0xc0) || purpose == 8 || (v2 && purpose == 9);
}

template<class T>
T *bind(wl_registry *registry, uint32_t id, const wl_interface &interface, uint32_t version = 1) {
    return static_cast<T *>(wl_registry_bind(registry, id, &interface, version));
}

class Wayland final : public Endpoint {
    // The connection outlives every proxy, including the last busy wl_buffer.
    std::unique_ptr<wl_display, decltype(&wl_display_disconnect)> display_{
        wl_display_connect(nullptr), wl_display_disconnect};
    wl_registry *registry_ = nullptr;
    wl_compositor *compositor_ = nullptr;
    wl_shm *shm_ = nullptr;
    wl_seat *seat_ = nullptr;
    uint32_t compositorId_ = 0, shmId_ = 0, seatId_ = 0, methodId_ = 0, panelId_ = 0;
    uint32_t managerId_ = 0, keyboardId_ = 0;
    zwp_input_panel_v1 *panel_ = nullptr;
    zwp_input_method_v1 *v1_ = nullptr;
    Context *context_ = nullptr;
    wl_keyboard *grab1_ = nullptr;
    zwp_input_method_v2 *v2_ = nullptr;
    zwp_virtual_keyboard_v1 *virtual_ = nullptr;
    Grab *grab2_ = nullptr;
    bool failed_ = false, mapped_ = false;
    bool active_ = false, private_ = false, pendingActive_ = false, pendingPrivate_ = false, focusChanged_ = false;
    uint32_t serial_ = 0;
    Client client_{true};
    std::string before_, pendingBefore_;
    bool fresh_ = false;
    Keyboard keyboard_{client_, [this](Edit edit) { apply(edit); }};
    Popup popup_{client_, [this](std::optional<Edit> edit) { if (edit) apply(*edit); }};
    Clock::time_point refresh_{};
    std::string preedit_;
    int caret_ = 0;

    static Wayland &self(void *p) { return *static_cast<Wayland *>(p); }

    void global(uint32_t id, std::string_view name, uint32_t version) {
        if (name == "wl_compositor" && !compositor_ && version >= 4) {
            compositor_ = bind<wl_compositor>(registry_, id, wl_compositor_interface, std::min(version, 6u));
            compositorId_ = id;
        } else if (name == "wl_shm" && !shm_) {
            shm_ = bind<wl_shm>(registry_, id, wl_shm_interface);
            shmId_ = id;
        } else if (name == "wl_seat" && !seat_ && version >= 4) {
            seat_ = bind<wl_seat>(registry_, id, wl_seat_interface, 4);
            seatId_ = id;
            popup_.listen(seat_);
        } else if (name == "zwp_input_method_v1") methodId_ = id;
        else if (name == "zwp_input_panel_v1") panelId_ = id;
        else if (name == "zwp_input_method_manager_v2") managerId_ = id;
        else if (name == "zwp_virtual_keyboard_manager_v1") keyboardId_ = id;
        popup_.global(registry_, id, name);
    }

    void removed(uint32_t id) {
        popup_.remove(id);
        if (id == compositorId_ || id == shmId_ || id == seatId_ ||
            (v1_ && (id == methodId_ || id == panelId_)) ||
            (v2_ && (id == managerId_ || id == keyboardId_))) failed_ = true;
    }

    void surrounding(const char *text, uint32_t cursor) {
        const std::string_view all = text;
        size_t end = std::min<size_t>(cursor, all.size());
        while (end && end < all.size() && (uint8_t(all[end]) & 0xc0) == 0x80) --end;
        size_t start = end > 600 ? end - 600 : 0;
        while (start < end && (uint8_t(all[start]) & 0xc0) == 0x80) ++start;
        pendingBefore_ = all.substr(start, end - start);
        // Keep the last lines out of a single-line history.
        if (const auto line = pendingBefore_.rfind('\n'); line != std::string::npos) pendingBefore_.erase(0, line + 1);
    }

    void commitContext() {
        if (private_ || !active_) pendingBefore_.clear();
        if (before_ != pendingBefore_) {
            before_ = pendingBefore_;
            fresh_ = true;
        }
    }

    void reset() {
        popup_.hide();
        keyboard_.stop();
        client_.clear();
        before_.clear();
        fresh_ = false;
        preedit_.clear();
        caret_ = 0;
    }

    void apply(const Edit &edit) {
        if (!active_ || private_) return;
        const char *text = edit.preedit.c_str();
        const int pos = g_utf8_offset_to_pointer(text, std::clamp<long>(edit.caret, 0, g_utf8_strlen(text, -1))) - text;
        const bool changed = edit.preedit != preedit_ || pos != caret_;
        const bool insert = !edit.commit.empty();
        // A theme refresh, pointer hover or notice timeout must never trigger
        // a fresh text-input commit (and hence another editor state update).
        if (context_) {
            if (insert) zwp_input_method_context_v1_commit_string(context_, serial_, edit.commit.c_str());
            if (changed || (insert && *text)) {
                zwp_input_method_context_v1_preedit_cursor(context_, pos);
                zwp_input_method_context_v1_preedit_string(context_, serial_, text, "");
            }
        } else if (v2_ && (changed || insert)) {
            if (insert) zwp_input_method_v2_commit_string(v2_, edit.commit.c_str());
            if (changed || *text) zwp_input_method_v2_set_preedit_string(v2_, text, pos, pos);
            zwp_input_method_v2_commit(v2_, serial_);
        }
        if (insert) client_.delivered();
        preedit_ = edit.preedit;
        caret_ = pos;
        popup_.show(compositor_, shm_, panel_, v2_);
        refresh_ = Clock::now() + 120ms;
    }

    // The compositor sends an XKB keymap for the grab. Only unconsumed
    // events are returned, through the same connection and keyboard layout.
    template<class T>
    static void keymap(void *p, T *, uint32_t format, int32_t fd, uint32_t size) {
        auto &w = self(p);
        w.mapped_ = format == WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1;
        if (w.mapped_) {
            if (w.virtual_) zwp_virtual_keyboard_v1_keymap(w.virtual_, format, fd, size);
            w.keyboard_.keymap(fd, size);
        } else {
            w.keyboard_.reset();
            if (w.virtual_) w.failed_ = true;
        }
        close(fd);
    }

    template<class T>
    static void key(void *p, T *, uint32_t serial, uint32_t time, uint32_t code, uint32_t state) {
        auto &w = self(p);
        if (w.active_ && !w.private_) {
            if (w.fresh_ && state == WL_KEYBOARD_KEY_STATE_PRESSED && w.preedit_.empty()) {
                w.client_.context(w.before_);
                w.fresh_ = false;
            }
            if (w.keyboard_.key(code, state)) return;
        }
        if (w.context_) zwp_input_method_context_v1_key(w.context_, serial, time, code, state);
        else if (w.virtual_ && w.mapped_) zwp_virtual_keyboard_v1_key(w.virtual_, time, code, state);
    }

    template<class T>
    static void modifiers(void *p, T *, uint32_t serial, uint32_t depressed, uint32_t latched, uint32_t locked, uint32_t group) {
        auto &w = self(p);
        w.keyboard_.modifiers(depressed, latched, locked, group);
        if (w.context_) zwp_input_method_context_v1_modifiers(w.context_, serial, depressed, latched, locked, group);
        else if (w.virtual_ && w.mapped_) zwp_virtual_keyboard_v1_modifiers(w.virtual_, depressed, latched, locked, group);
    }

    template<class T>
    static void repeatInfo(void *p, T *, int32_t rate, int32_t delay) { self(p).keyboard_.repeatInfo(rate, delay); }

    void grabV1() {
        if (private_ || grab1_) return;
        grab1_ = zwp_input_method_context_v1_grab_keyboard(context_);
        static const wl_keyboard_listener listener{
            keymap<wl_keyboard>,
            [](void *, wl_keyboard *, uint32_t, wl_surface *, wl_array *) {},
            [](void *, wl_keyboard *, uint32_t, wl_surface *) {},
            key<wl_keyboard>, modifiers<wl_keyboard>, repeatInfo<wl_keyboard>};
        wl_keyboard_add_listener(grab1_, &listener, this);
    }

    void deactivateV1() {
        active_ = false;
        pendingBefore_.clear();
        reset();
        keyboard_.reset();
        if (grab1_) {
            if (wl_keyboard_get_version(grab1_) >= WL_KEYBOARD_RELEASE_SINCE_VERSION) wl_keyboard_release(grab1_);
            else wl_keyboard_destroy(grab1_);
            grab1_ = nullptr;
        }
        if (context_) zwp_input_method_context_v1_destroy(std::exchange(context_, nullptr));
    }

    void activateV1(Context *next) {
        deactivateV1();
        context_ = next;
        active_ = true;
        private_ = false;
        serial_ = 0;
        static const zwp_input_method_context_v1_listener listener{
            [](void *p, Context *, const char *text, uint32_t cursor, uint32_t) {
                self(p).surrounding(text, cursor);
            },
            [](void *p, Context *) { self(p).reset(); },
            [](void *p, Context *, uint32_t hints, uint32_t purpose) {
                auto &w = self(p);
                const bool secure = restricted(hints, purpose, false);
                if (std::exchange(w.private_, secure) != secure) w.reset();
                if (secure) w.pendingBefore_.clear();
                else w.grabV1();
            },
            [](void *, Context *, uint32_t, uint32_t) {},
            [](void *p, Context *, uint32_t serial) {
                self(p).serial_ = serial;
                self(p).commitContext();
                self(p).grabV1();
            },
            [](void *, Context *, const char *) {}};
        zwp_input_method_context_v1_add_listener(context_, &listener, this);
    }

    void bindV1() {
        panel_ = bind<zwp_input_panel_v1>(registry_, panelId_, zwp_input_panel_v1_interface);
        v1_ = bind<zwp_input_method_v1>(registry_, methodId_, zwp_input_method_v1_interface);
        static const zwp_input_method_v1_listener listener{
            [](void *p, zwp_input_method_v1 *, Context *context) { self(p).activateV1(context); },
            [](void *p, zwp_input_method_v1 *, Context *context) {
                if (self(p).context_ == context) self(p).deactivateV1();
            }};
        zwp_input_method_v1_add_listener(v1_, &listener, this);
    }

    void releaseV2() {
        reset();
        keyboard_.reset();
        mapped_ = false;
        if (grab2_) zwp_input_method_keyboard_grab_v2_release(std::exchange(grab2_, nullptr));
        if (virtual_) zwp_virtual_keyboard_v1_destroy(std::exchange(virtual_, nullptr));
    }
    void doneV2() {
        ++serial_;
        if (focusChanged_ || pendingPrivate_ != private_) releaseV2();
        focusChanged_ = false;
        active_ = pendingActive_;
        private_ = pendingPrivate_;
        commitContext();
        if (!active_ || private_ || grab2_) return;
        auto *manager = bind<zwp_virtual_keyboard_manager_v1>(registry_, keyboardId_, zwp_virtual_keyboard_manager_v1_interface);
        virtual_ = zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(manager, seat_);
        zwp_virtual_keyboard_manager_v1_destroy(manager);
        grab2_ = zwp_input_method_v2_grab_keyboard(v2_);
        static const zwp_input_method_keyboard_grab_v2_listener listener{
            keymap<Grab>, key<Grab>, modifiers<Grab>, repeatInfo<Grab>};
        zwp_input_method_keyboard_grab_v2_add_listener(grab2_, &listener, this);
    }
    void bindV2() {
        auto *manager = bind<zwp_input_method_manager_v2>(registry_, managerId_, zwp_input_method_manager_v2_interface);
        v2_ = zwp_input_method_manager_v2_get_input_method(manager, seat_);
        zwp_input_method_manager_v2_destroy(manager);
        static const zwp_input_method_v2_listener listener{
            [](void *p, zwp_input_method_v2 *) {
                self(p).focusChanged_ = self(p).pendingActive_ = true;
                self(p).pendingPrivate_ = false;
                self(p).pendingBefore_.clear();
            },
            [](void *p, zwp_input_method_v2 *) {
                self(p).focusChanged_ = true;
                self(p).pendingActive_ = false;
            },
            [](void *p, zwp_input_method_v2 *, const char *text, uint32_t cursor, uint32_t) {
                self(p).surrounding(text, cursor);
            },
            [](void *, zwp_input_method_v2 *, uint32_t) {},
            [](void *p, zwp_input_method_v2 *, uint32_t hints, uint32_t purpose) {
                self(p).pendingPrivate_ = restricted(hints, purpose, true);
            },
            [](void *p, zwp_input_method_v2 *) { self(p).doneV2(); },
            [](void *p, zwp_input_method_v2 *) {
                self(p).failed_ = true;
                fputs("prelude-global: the Wayland input method is unavailable on this seat\n", stderr);
            }};
        zwp_input_method_v2_add_listener(v2_, &listener, this);
    }
public:
    bool connect(bool inherited) {
        if (!display_) return false;
        client_.onTerminalFocus([this](const Edit &edit) { apply(edit); });
        registry_ = wl_display_get_registry(display_.get());
        static const wl_registry_listener listener{
            [](void *p, wl_registry *, uint32_t id, const char *name, uint32_t v) { self(p).global(id, name, v); },
            [](void *p, wl_registry *, uint32_t id) { self(p).removed(id); }};
        wl_registry_add_listener(registry_, &listener, this);
        if (wl_display_roundtrip(display_.get()) < 0 || !compositor_ || !shm_ || !seat_ || failed_) return false;
        // A v1 input method is selected by the compositor, which passes its
        // reserved connection. Never compete for that role on the public socket.
        if (inherited && methodId_ && panelId_) bindV1();
        else if (managerId_ && keyboardId_) bindV2();
        else return false;
        return wl_display_roundtrip(display_.get()) >= 0 && !failed_;
    }

    ~Wayland() override {
        if (v1_) {
            deactivateV1();
            zwp_input_method_v1_destroy(v1_);
            zwp_input_panel_v1_destroy(panel_);
        }
        if (v2_) {
            releaseV2();
            zwp_input_method_v2_destroy(v2_);
        }
        popup_.clear();
        if (seat_) wl_seat_destroy(seat_);
        if (shm_) wl_shm_destroy(shm_);
        if (compositor_) wl_compositor_destroy(compositor_);
        if (registry_) wl_registry_destroy(registry_);
        if (display_) wl_display_flush(display_.get());
    }
    Frontend kind() const override { return v1_ ? InputV1 : InputV2; }
    pollfd prepare(Clock::time_point &wake) override {
        if (popup_.visible()) wake = std::min(wake, refresh_);
        wake = std::min(wake, keyboard_.next());
        short events = POLLIN;
        if (wl_display_flush(display_.get()) < 0) {
            if (errno == EAGAIN) events |= POLLOUT;
            else failed_ = true;
        }
        if (failed_) wake = Clock::now();
        return {wl_display_get_fd(display_.get()), events, 0};
    }
    bool dispatch(short events) override {
        if ((events & POLLIN) && wl_display_dispatch(display_.get()) < 0) return false;
        if (failed_) return false;
        keyboard_.repeat();
        if (popup_.visible() && Clock::now() >= refresh_) {
            if (auto edit = client_.refresh()) apply(*edit);
            if (popup_.needsFallback()) popup_.show(compositor_, shm_, panel_, v2_);
            refresh_ = Clock::now() + 120ms;
        }
        return true;
    }
};
} // namespace

std::unique_ptr<Endpoint> wayland(bool inherited) {
    auto connection = std::make_unique<Wayland>();
    if (!connection->connect(inherited)) return {};
    return connection;
}
} // namespace prelude::global
