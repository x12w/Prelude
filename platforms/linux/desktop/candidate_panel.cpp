#include "candidate_panel.h"
#include "client/style.h"
#include "pinyin_preedit.h"
#include "prelude_platform.h"
#include "preferences.h"
#include "ribbon.h"
#include "catalog.h"
#include "panel_blur.h"
#include "input-method-client.h"

#include <fcitx-utils/dbus/bus.h>
#include <fcitx-utils/dbus/variant.h>
#include <fcitx-utils/trackableobject.h>
#include <fcitx/addonmanager.h>
#include <fcitx/event.h>
#include <fcitx/inputcontext.h>
#include <fcitx/instance.h>
#include <fcitx/userinterfacemanager.h>
#include <dbus_public.h>
#include <wayland_public.h>
#include <wl_surface.h>
#include <wayland-cursor.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>
#include <sys/mman.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <map>
#include <memory>
#include <string_view>
#include <utility>

namespace prelude {
namespace {
using namespace fcitx;

class Window;

// Fcitx 5.1.22 added a separate short-lived mode indicator. It is shown
// only on an empty panel and sent to Qt/GTK as auxiliary text.
template<class Panel> std::string modeNotice(const Panel &panel) {
    if constexpr (requires { panel.overlayMessage(); }) {
        if (panel.empty()) return panel.overlayMessage().toString();
    }
    return {};
}

// Never reuse mapped memory until the compositor releases its wl_buffer.
struct Frame {
    Window *owner = nullptr;
    wl_buffer *buffer = nullptr;
    void *pixels = MAP_FAILED;
    size_t bytes = 0;
    int width = 0, height = 0;
    bool busy = false;
    ~Frame() { reset(); }
    void reset() {
        if (buffer) wl_buffer_destroy(buffer);
        buffer = nullptr;
        if (pixels != MAP_FAILED) munmap(pixels, bytes);
        pixels = MAP_FAILED;
    }
    bool allocate(Window *window, wl_shm *shm, int w, int h) {
        if (buffer && w == width && h == height) return true;
        reset();
        owner = window;
        width = w;
        height = h;
        bytes = size_t(w) * h * 4;
        const int fd = memfd_create("prelude-panel", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        if (fd < 0) return false;
        if (ftruncate(fd, bytes) == 0) {
            // Some compositors import wl_shm buffers through udmabuf, which
            // requires a file whose size cannot shrink under the mapping.
            fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL);
            pixels = mmap(nullptr, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        }
        if (pixels != MAP_FAILED) {
            if (auto *pool = wl_shm_create_pool(shm, fd, int(bytes))) {
                buffer = wl_shm_pool_create_buffer(pool, 0, w, h, 4 * w, WL_SHM_FORMAT_ARGB8888);
                wl_shm_pool_destroy(pool);
            }
        }
        close(fd);
        static const wl_buffer_listener listener{released};
        if (buffer) wl_buffer_add_listener(buffer, &listener, this);
        return buffer;
    }
    static void released(void *data, wl_buffer *);
};

class Window {
    wl_registry *registry_ = nullptr;
    wl_compositor *compositor_ = nullptr;
    wl_shm *shm_ = nullptr;
    wl_seat *seat_ = nullptr;
    wl_pointer *pointer_ = nullptr;
    wl_touch *touch_ = nullptr;
    wl_cursor_theme *cursors_ = nullptr;
    wl_surface *cursor_ = nullptr;
    wl_surface *surface_ = nullptr;
    std::unique_ptr<wayland::WlSurface> ownedSurface_;
    zwp_input_panel_v1 *panel_ = nullptr;
    zwp_input_panel_surface_v1 *overlay_ = nullptr;
    std::array<Frame, 3> frames_;
    uint32_t compositorId_ = 0, seatId_ = 0, shmId_ = 0, panelId_ = 0;
    bool kwin_ = false, inside_ = false, pending_ = false, failed_ = false;
    int scale_ = 1, hover_ = Ribbon::None, pointerX_ = 0, pointerY_ = 0;
    double scroll_ = 0;
    Ribbon ribbon_;
    int pressed_ = Ribbon::None, touchId_ = -1;
    bool insidePress_ = false, allowBlur_ = false;
    PanelBlur blur_{[this] { if (allowBlur_ && surface_) repaint(); }};
    TrackableObjectReference<InputContext> context_;
    std::weak_ptr<CandidateList> list_;

    void global(wl_registry *registry, uint32_t id, std::string_view type, uint32_t version) {
        if (type == "wl_compositor" && version >= 6 && !compositor_) {
            compositorId_ = id;
            compositor_ = static_cast<wl_compositor *>(wl_registry_bind(registry, id, &wl_compositor_interface, 6));
        } else if (type == "wl_shm" && !shm_) {
            shmId_ = id;
            shm_ = static_cast<wl_shm *>(wl_registry_bind(registry, id, &wl_shm_interface, 1));
        } else if (type == "wl_seat" && !seat_ && version >= 4) {
            seatId_ = id;
            seat_ = static_cast<wl_seat *>(wl_registry_bind(registry, id, &wl_seat_interface, 4));
            static const wl_seat_listener listener{
                [](void *p, wl_seat *, uint32_t caps) { static_cast<Window *>(p)->capabilities(caps); },
                [](void *, wl_seat *, const char *) {}};
            wl_seat_add_listener(seat_, &listener, this);
        } else if (type == "zwp_input_panel_v1") {
            panelId_ = id;
        } else if (type.starts_with("org_kde_kwin_")) {
            kwin_ = true;
        }
        blur_.global(registry, id, type);
        // On KWin we are the same client as the keyboard grab, on the socket
        // supplied by the compositor. Never open a second display connection.
        if (kwin_ && panelId_ && !panel_)
            panel_ = static_cast<zwp_input_panel_v1 *>(wl_registry_bind(registry, panelId_, &zwp_input_panel_v1_interface, 1));
    }

    void remove(uint32_t id) {
        blur_.remove(id);
        if (id == seatId_ || id == panelId_ || id == compositorId_ || id == shmId_) {
            failed_ = true;
            hide();
        }
    }

    void capabilities(uint32_t caps) {
        if ((caps & WL_SEAT_CAPABILITY_POINTER) && !pointer_) {
            pointer_ = wl_seat_get_pointer(seat_);
            // Seat v4 has no frame/axis-source events.
            static const wl_pointer_listener pointerListener = [] {
                wl_pointer_listener l{};
                l.enter = [](void *p, wl_pointer *, uint32_t serial, wl_surface *s, wl_fixed_t x, wl_fixed_t y) {
                    auto &self = *static_cast<Window *>(p);
                    self.inside_ = s && s == self.surface_;
                    if (self.inside_) {
                        self.setCursor(serial);
                        self.motion(x, y);
                    }
                };
                l.leave = [](void *p, wl_pointer *, uint32_t, wl_surface *s) {
                    auto &self = *static_cast<Window *>(p);
                    if (!s || s != self.surface_) return;
                    self.inside_ = false;
                    self.scroll_ = 0;
                    self.hover_ = Ribbon::None;
                    if (self.touchId_ < 0) self.cancelPress();
                    self.repaint();
                };
                l.motion = [](void *p, wl_pointer *, uint32_t, wl_fixed_t x, wl_fixed_t y) {
                    static_cast<Window *>(p)->motion(x, y);
                };
                l.button = [](void *p, wl_pointer *, uint32_t, uint32_t, uint32_t button, uint32_t state) {
                    auto &self = *static_cast<Window *>(p);
                    if (!self.inside_ || button != BTN_LEFT || self.touchId_ >= 0) return;
                    if (state == WL_POINTER_BUTTON_STATE_PRESSED)
                        self.press(self.ribbon_.hit(self.pointerX_, self.pointerY_), -1);
                    else self.release();
                };
                l.axis = [](void *p, wl_pointer *, uint32_t, uint32_t axis, wl_fixed_t value) {
                    auto &self = *static_cast<Window *>(p);
                    if (!self.inside_ || axis != WL_POINTER_AXIS_VERTICAL_SCROLL) return;
                    self.scroll_ += wl_fixed_to_double(value);
                    if (std::abs(self.scroll_) >= 10) {
                        const auto hit = self.scroll_ > 0 ? Ribbon::Next : Ribbon::Previous;
                        self.scroll_ = 0;
                        self.activate(hit);
                    }
                };
                return l;
            }();
            wl_pointer_add_listener(pointer_, &pointerListener, this);
        } else if (!(caps & WL_SEAT_CAPABILITY_POINTER) && pointer_) {
            wl_pointer_release(std::exchange(pointer_, nullptr));
            inside_ = false;
            if (touchId_ < 0) cancelPress();
        }
        if ((caps & WL_SEAT_CAPABILITY_TOUCH) && !touch_) {
            touch_ = wl_seat_get_touch(seat_);
            static const wl_touch_listener touchListener = [] {
                wl_touch_listener l{};
                l.down = [](void *p, wl_touch *, uint32_t, uint32_t, wl_surface *s, int32_t id,
                            wl_fixed_t x, wl_fixed_t y) {
                    auto &self = *static_cast<Window *>(p);
                    if (s && s == self.surface_ && self.pressed_ == Ribbon::None)
                        self.press(self.ribbon_.hit(wl_fixed_to_int(x), wl_fixed_to_int(y)), id);
                };
                l.up = [](void *p, wl_touch *, uint32_t, uint32_t, int32_t id) {
                    auto &self = *static_cast<Window *>(p);
                    if (self.touchId_ == id) self.release();
                };
                l.motion = [](void *p, wl_touch *, uint32_t, int32_t id, wl_fixed_t x, wl_fixed_t y) {
                    auto &self = *static_cast<Window *>(p);
                    if (self.touchId_ != id) return;
                    const bool inside = self.pressed_ == self.ribbon_.hit(wl_fixed_to_int(x), wl_fixed_to_int(y));
                    if (std::exchange(self.insidePress_, inside) != inside) self.repaint();
                };
                l.frame = [](void *, wl_touch *) {};
                l.cancel = [](void *p, wl_touch *) {
                    auto &self = *static_cast<Window *>(p);
                    if (self.touchId_ >= 0) {
                        self.cancelPress();
                        self.repaint();
                    }
                };
                return l;
            }();
            wl_touch_add_listener(touch_, &touchListener, this);
        } else if (!(caps & WL_SEAT_CAPABILITY_TOUCH) && touch_) {
            wl_touch_release(std::exchange(touch_, nullptr));
            if (touchId_ >= 0) cancelPress();
        }
    }

    void setCursor(uint32_t serial) {
        if (!cursors_) cursors_ = wl_cursor_theme_load(nullptr, 24, shm_);
        if (!cursors_) return;
        auto *cursor = wl_cursor_theme_get_cursor(cursors_, "left_ptr");
        if (!cursor || !cursor->image_count) return;
        if (!cursor_) cursor_ = wl_compositor_create_surface(compositor_);
        auto *image = cursor->images[0];
        wl_pointer_set_cursor(pointer_, serial, cursor_, image->hotspot_x, image->hotspot_y);
        wl_surface_attach(cursor_, wl_cursor_image_get_buffer(image), 0, 0);
        wl_surface_damage_buffer(cursor_, 0, 0, image->width, image->height);
        wl_surface_commit(cursor_);
    }

    void motion(wl_fixed_t x, wl_fixed_t y) {
        if (!inside_) return;
        pointerX_ = wl_fixed_to_int(x);
        pointerY_ = wl_fixed_to_int(y);
        const int hit = ribbon_.hit(pointerX_, pointerY_);
        if (touchId_ < 0) insidePress_ = pressed_ == hit;
        if (std::exchange(hover_, hit) != hit) repaint();
    }

    void cancelPress() {
        pressed_ = Ribbon::None;
        touchId_ = -1;
        insidePress_ = false;
    }

    void press(int hit, int touch) {
        if (hit == Ribbon::None || pending_) return;
        pressed_ = hit;
        touchId_ = touch;
        insidePress_ = true;
        repaint();
    }

    void release() {
        if (pressed_ == Ribbon::None) return;
        const int hit = insidePress_ ? pressed_ : Ribbon::None;
        cancelPress();
        if (hit != Ribbon::None) activate(hit);
        if (visible()) repaint();
    }

    void activate(int hit) {
        auto *ic = context_.get();
        auto list = list_.lock();
        if (!ic || !list || pending_ || !ic->hasFocus() || ic->inputPanel().candidateList() != list) return;
        // CandidateWord::select also verifies the session revision and field
        // privacy. No duplicate selection logic in the drawing code.
        if (hit >= 0 && hit < list->size()) list->candidate(hit).select(ic);
        else if (auto *pages = list->toPageable()) {
            if (hit == Ribbon::Previous && pages->hasPrev()) pages->prev();
            else if (hit == Ribbon::Next && pages->hasNext()) pages->next();
        }
    }

    bool paintFrame(Frame &frame) {
        ribbon_.translucent = allowBlur_ && blur_.available();
        auto recording = ribbon_.record(hover_, insidePress_ ? pressed_ : Ribbon::None);
        const int width = ribbon_.width * scale_, height = ribbon_.height * scale_;
        if (!frame.allocate(this, shm_, width, height) ||
            !recording.paint(frame.pixels, width, height, width * 4, scale_)) return false;
        blur_.apply(compositor_, ribbon_.translucent ? surface_ : nullptr, ribbon_.width, ribbon_.height,
                    looks::materials[ribbon_.style].radius);
        frame.busy = true;
        wl_surface_set_buffer_scale(surface_, scale_);
        wl_surface_attach(surface_, frame.buffer, 0, 0);
        wl_surface_damage_buffer(surface_, 0, 0, width, height);
        wl_surface_commit(surface_);
        return true;
    }

public:
    explicit Window(wl_display *display) {
        registry_ = wl_display_get_registry(display);
        static const wl_registry_listener listener{
            [](void *p, wl_registry *r, uint32_t n, const char *interface, uint32_t v) {
                static_cast<Window *>(p)->global(r, n, interface, v);
            },
            [](void *p, wl_registry *, uint32_t id) { static_cast<Window *>(p)->remove(id); }};
        wl_registry_add_listener(registry_, &listener, this);
    }
    ~Window() {
        hide();
        capabilities(0);
        if (cursor_) wl_surface_destroy(cursor_);
        if (cursors_) wl_cursor_theme_destroy(cursors_);

        if (panel_) zwp_input_panel_v1_destroy(panel_);
        if (seat_) wl_seat_destroy(seat_);
        if (shm_) wl_shm_destroy(shm_);
        if (compositor_) wl_compositor_destroy(compositor_);
        wl_registry_destroy(registry_);
    }
    bool ready() const { return !failed_ && panel_ && compositor_ && shm_ && seat_; }
    bool visible() const { return surface_; }
    bool owns(InputContext *ic) const { return context_.get() == ic; }
    void hide() {
        pending_ = inside_ = false;
        cancelPress();
        blur_.clear();
        hover_ = Ribbon::None;
        scroll_ = 0;
        ribbon_ = {};
        context_.unwatch();
        list_.reset();
        if (overlay_) zwp_input_panel_surface_v1_destroy(std::exchange(overlay_, nullptr));
        surface_ = nullptr;
        ownedSurface_.reset();
        for (auto &frame : frames_) if (!frame.busy) frame.reset();
    }
    bool repaint() {
        if (!surface_) return false;
        auto it = std::ranges::find_if(frames_, [](auto &frame) { return !frame.busy; });
        pending_ = it == frames_.end();
        if (pending_ || paintFrame(*it)) return true;
        failed_ = true;
        hide();
        return false;
    }
    void colorScheme(bool dark) {
        if (visible() && std::exchange(ribbon_.dark, dark) != dark) repaint();
    }
    void released(Frame &frame) {
        frame.busy = false;
        if (pending_) repaint();
        else if (!visible()) frame.reset();
    }
    bool show(InputContext *ic, Instance *instance, const Preferences &prefs, bool dark) {
        auto &input = ic->inputPanel();
        auto list = input.candidateList();
        const auto notice = modeNotice(input);
        if (!ready() || ((!list || list->empty()) && input.preedit().empty() && notice.empty()) || !ic->hasFocus() ||
            ic->capabilityFlags().test(CapabilityFlag::ClientSideInputPanel)) return false;
        if (!surface_) {
            surface_ = wl_compositor_create_surface(compositor_);
            // All pointer and touch listeners on this connection see our
            // surface. ClassicUI expects wl_surface user data to be a
            // WlSurface. Its own nested userData() stays null for our panel.
            ownedSurface_ = std::make_unique<wayland::WlSurface>(surface_);
            ownedSurface_->preferredBufferScale().connect([this](int32_t scale) {
                const int next = std::clamp(scale, 1, 4);
                if (std::exchange(scale_, next) != next) repaint();
            });
            overlay_ = zwp_input_panel_v1_get_input_panel_surface(panel_, surface_);
            zwp_input_panel_surface_v1_set_overlay_panel(overlay_);
        }
        context_ = ic->watch();
        if (list_.lock() != list) {
            hover_ = Ribbon::None;
            cancelPress();
        }
        list_ = list;
        ribbon_ = {};
        ribbon_.dark = prefs.theme == 2 || (prefs.theme == 0 && dark);
        ribbon_.vertical = prefs.vertical;
        ribbon_.style = prefs.style;
        ribbon_.quiet = prefs.quiet;
        ribbon_.accent = prefs.accent;
        allowBlur_ = looks::materials[prefs.style].blur && !prefs.reduceTransparency && !prefs.privateMode &&
                     !ic->capabilityFlags().test(CapabilityFlag::Sensitive);
        ribbon_.fontSize = prefs.fontSize;
        ribbon_.title = notice.empty() ? input.auxUp().toString() : notice;
        if (!input.preedit().empty()) {
            if (input.preedit().cursor() >= 0)
                ribbon_.caret = int(ribbon_.title.size()) + input.preedit().cursor();
            ribbon_.title += input.preedit().toString();
        } else if (ribbon_.title.empty()) {
            ribbon_.title = input.clientPreedit().toString();
            if (ribbon_.title.empty())
                ribbon_.title = instance->inputMethod(ic) == "prelude" ? "English   Tab" : "Prelude";
        }
        if (!list || list->empty()) return repaint();
        ribbon_.selected = list->cursorIndex();
        if (const auto *pages = list->toPageable()) {
            ribbon_.pagination(pages->currentPage(), pages->totalPages(), pages->hasPrev(), pages->hasNext());
        }
        for (int i = 0; i < list->size(); ++i) {
            ribbon_.items.push_back({list->label(i).empty() ? "" : std::to_string(i + 1),
                instance->outputFilter(ic, list->candidate(i).text()).toString()});
        }
        return repaint();
    }
};

void Frame::released(void *data, wl_buffer *) {
    auto &frame = *static_cast<Frame *>(data);
    frame.owner->released(frame);
}
} // namespace

struct CandidatePanel::Impl {
    Instance *instance;
    const Preferences &prefs;
    StylePublisher publisher;
    std::map<std::string, std::shared_ptr<Window>> displays;
    std::unique_ptr<HandlerTableEntry<WaylandConnectionCreated>> opened;
    std::unique_ptr<HandlerTableEntry<WaylandConnectionClosed>> closed;
    std::unique_ptr<HandlerTableEntry<EventHandler>> focusOut, destroyed, flush, pinyin;
    bool dark = false, panelPreedit = false;
    std::unique_ptr<dbus::Slot> appearance, changed;

    void publish() {
        publisher.publish({1, uint8_t(prefs.style), uint8_t(prefs.accent), uint8_t(prefs.fontSize),
                           uint8_t(prefs.theme == 2 || (prefs.theme == 0 && dark)), uint8_t(prefs.vertical),
                           uint8_t(prefs.quiet), uint8_t(prefs.nativePanel)});
    }

    Impl(Instance *app, const Preferences &options) : instance(app), prefs(options) {
        pinyin = instance->watchEvent(EventType::InputContextUpdatePreedit, EventWatcherPhase::Default,
            [this](Event &event) {
                auto *ic = static_cast<UpdatePreeditEvent &>(event).inputContext();
                protectPinyin(ic->inputPanel(), instance->inputMethod(ic), panelPreedit);
            });
        if (auto *wayland = instance->addonManager().addon("wayland")) {
            opened = wayland->call<IWaylandModule::addConnectionCreatedCallback>(
                [this](const std::string &name, wl_display *display, FocusGroup *) {
                    displays["wayland:" + name] = std::make_shared<Window>(display);
                });
            closed = wayland->call<IWaylandModule::addConnectionClosedCallback>(
                [this](const std::string &name, wl_display *) { displays.erase("wayland:" + name); });
        }
        const auto reset = [this](Event &event) {
            auto *ic = static_cast<InputContextEvent &>(event).inputContext();
            for (auto &[name, window] : displays)
                if (window->owns(ic)) window->hide();
        };
        focusOut = instance->watchEvent(EventType::InputContextFocusOut, EventWatcherPhase::PreInputMethod, reset);
        destroyed = instance->watchEvent(EventType::InputContextDestroyed, EventWatcherPhase::Default, reset);
        flush = instance->watchEvent(EventType::InputContextFlushUI, EventWatcherPhase::Default, [this, reset](Event &event) {
            auto &update = static_cast<InputContextFlushUIEvent &>(event);
            if (update.component() != UserInterfaceComponent::InputPanel) return;
            auto *ic = update.inputContext();
            auto &panel = ic->inputPanel();
            if (ic->hasFocus() && !panel.customInputPanelCallback()) {
                const auto method = instance->inputMethod(ic);
                const bool legacyPinyin = method == "pinyin" || method == "shuangpin";
                // Some clients flush UI before UpdatePreedit. The location
                // of a draft is independent of the user's choice of theme.
                if (legacyPinyin && panelPreedit) protectPinyin(panel, method, true);
                if (!prefs.nativePanel) return reset(event);
                const auto list = panel.candidateList();
                const bool words = list && !list->empty();
                if ((legacyPinyin && (words || !panel.preedit().empty())) || !modeNotice(panel).empty())
                    prepare(ic, true);
                // The client-side UI protocol carries panel preedit but does
                // not include inline spelling. Mirror the native title here.
                if ((method == "prelude" || legacyPinyin) && words && panel.auxUp().empty() &&
                    panel.preedit().empty() && ic->capabilityFlags().test(CapabilityFlag::ClientSideInputPanel)) {
                    if (!panel.clientPreedit().empty()) panel.setAuxUp(Text(panel.clientPreedit().toString()));
                    else if (!legacyPinyin) panel.setAuxUp(Text("English   Tab"));
                }
                if (legacyPinyin && words && panel.auxDown().empty() &&
                    ic->capabilityFlags().test(CapabilityFlag::ClientSideInputPanel)) {
                    if (const auto *p = list->toPageable(); p && p->currentPage() >= 0 && p->totalPages() > 1 &&
                        p->currentPage() < p->totalPages())
                        panel.setAuxDown(Text(std::to_string(p->currentPage() + 1) + "/" + std::to_string(p->totalPages())));
                }
            }
            if (!panel.customInputPanelCallback()) reset(event);
        });
        if (auto *module = instance->addonManager().addon("dbus")) {
            auto *bus = module->call<IDBusModule::bus>();
            const auto *service = "org.freedesktop.portal.Desktop";
            const auto *path = "/org/freedesktop/portal/desktop";
            const auto *iface = "org.freedesktop.portal.Settings";
            auto query = bus->createMethodCall(service, path, iface, "ReadOne");
            query << std::string("org.freedesktop.appearance") << std::string("color-scheme");
            appearance = query.callAsync(3000000, [this](dbus::Message &msg) {
                if (!msg.isError() && msg.signature() == "v") readColor(msg);
                return true;
            });
            changed = bus->addMatch(dbus::MatchRule(service, path, iface, "SettingChanged",
                        {"org.freedesktop.appearance", "color-scheme"}), [this](dbus::Message &msg) {
                std::string group, key;
                msg >> group >> key;
                if (group == "org.freedesktop.appearance" && key == "color-scheme") readColor(msg);
                return false;
            });
        }
    }
    void prepare(InputContext *ic, bool candidates);
    void readColor(dbus::Message &msg) {
        dbus::Variant value;
        msg >> value;
        if (value.signature() != "u") return;
        dark = value.dataAs<uint32_t>() == 1;
        publish();
        if (prefs.theme == 0)
            for (const auto &[name, window] : displays) window->colorScheme(dark);
    }
};

CandidatePanel::CandidatePanel(Instance *app, const Preferences &prefs)
    : impl_(std::make_unique<Impl>(app, prefs)) {}
CandidatePanel::~CandidatePanel() = default;
void CandidatePanel::reload() {
    impl_->panelPreedit = prelude_option(nullptr, "panelPreedit", -1) == 1;
    impl_->publish();
}

void CandidatePanel::prepare(InputContext *ic, bool candidates) {
    impl_->prepare(ic, candidates);
}
void CandidatePanel::Impl::prepare(InputContext *ic, bool candidates) {
    if (ic->frontendName() != "wayland") return;
    auto it = displays.find(ic->display());
    if (it == displays.end()) return;
    const auto &window = it->second;
    if (!prefs.nativePanel || !candidates || !window->ready() || !ic->hasFocus() ||
        ic->capabilityFlags().test(CapabilityFlag::ClientSideInputPanel) || instance->currentUI() != "classicui") {
        if (window->owns(ic)) window->hide();
        return;
    }
    auto *fallback = dynamic_cast<UserInterface *>(instance->addonManager().addon("classicui"));
    if (!fallback) return;
    // Retire a temporary mode indicator before acquiring the overlay role.
    if (!window->visible() && ic->inputPanel().empty() && modeNotice(ic->inputPanel()).empty())
        fallback->update(UserInterfaceComponent::InputPanel, ic);
    ic->inputPanel().setCustomInputPanelCallback(
        [this, weak = std::weak_ptr(window)](InputContext *context) {
            auto overlay = weak.lock();
            if (overlay && overlay->show(context, instance, prefs, dark)) return;
            if (overlay) overlay->hide();
            if (auto *ui = dynamic_cast<UserInterface *>(instance->addonManager().addon("classicui")))
                ui->update(UserInterfaceComponent::InputPanel, context);
        });
}
} // namespace prelude
