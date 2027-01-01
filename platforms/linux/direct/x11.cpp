// XIM for X11 and XWayland. RandR and Xft determine placement and scale.
// No session bus, clipboard access or learning on an XIM input context.
#include "editor.h"
#include "../global/endpoint.h"
#ifdef PRELUDE_X11_COMPAT
#include "x11_compat.h"
#endif
#include <vector>
#include <string_view>
#include <xcb-imdkit/encoding.h>
#include <xcb-imdkit/imdkit.h>
#include <xcb/randr.h>
#include <xcb/shape.h>
#define explicit explicit_ // a field of the XKB protocol
#include <xcb/xkb.h>
#undef explicit
#include <xkbcommon/xkbcommon-x11.h>
#include <algorithm>
#include <cmath>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <unistd.h>
#include <utility>

namespace prelude::global {
namespace {
using namespace direct;
struct Free { void operator()(void *p) const { std::free(p); } };
template<class T> std::unique_ptr<T, Free> own(T *p) { return std::unique_ptr<T, Free>(p); }

class Panel final : public Surface {
    xcb_connection_t *x_;
    xcb_screen_t *screen_;
    xcb_visualtype_t *visual_ = nullptr;
    uint8_t depth_ = 0;
    xcb_window_t window_ = 0;
    xcb_gcontext_t gc_ = 0;
    xcb_atom_t composite_ = 0;
    bool mapped_ = false;
    bool shape_ = false, monitors_ = false;
    int randrEvent_ = -1;
    std::vector<uint32_t> pixels_;

public:
    Panel(xcb_connection_t *x, xcb_screen_t *screen, int number) : x_(x), screen_(screen) {
        for (auto d = xcb_screen_allowed_depths_iterator(screen); d.rem; xcb_depth_next(&d))
            for (auto v = xcb_depth_visuals_iterator(d.data); v.rem; xcb_visualtype_next(&v)) {
                if (v.data->_class != XCB_VISUAL_CLASS_TRUE_COLOR || v.data->red_mask != 0xff0000 ||
                    v.data->blue_mask != 0xff) continue;
                if (d.data->depth == 32 || (d.data->depth == 24 && !visual_)) {
                    visual_ = v.data;
                    depth_ = d.data->depth;
                }
            }
        if (!visual_) return;
        const auto *shape = xcb_get_extension_data(x_, &xcb_shape_id);
        shape_ = shape && shape->present;
        const auto *randr = xcb_get_extension_data(x_, &xcb_randr_id);
        if (randr && randr->present) {
            auto r = own(xcb_randr_query_version_reply(x_, xcb_randr_query_version(x_, 1, 5), nullptr));
            monitors_ = r && (r->major_version > 1 || (r->major_version == 1 && r->minor_version >= 5));
            if (monitors_) {
                randrEvent_ = randr->first_event;
                xcb_randr_select_input(x_, screen_->root, XCB_RANDR_NOTIFY_MASK_SCREEN_CHANGE |
                    XCB_RANDR_NOTIFY_MASK_CRTC_CHANGE | XCB_RANDR_NOTIFY_MASK_OUTPUT_CHANGE);
            }
        }
        const auto colors = xcb_generate_id(x);
        xcb_create_colormap(x, XCB_COLORMAP_ALLOC_NONE, colors, screen->root, visual_->visual_id);
        window_ = xcb_generate_id(x);
        const uint32_t values[]{0, 0, 1, 1,
            XCB_EVENT_MASK_BUTTON_PRESS | XCB_EVENT_MASK_BUTTON_RELEASE | XCB_EVENT_MASK_POINTER_MOTION |
                XCB_EVENT_MASK_LEAVE_WINDOW | XCB_EVENT_MASK_EXPOSURE, colors};
        xcb_create_window(x, depth_, window_, screen->root, 0, 0, 1, 1, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT,
            visual_->visual_id, XCB_CW_BACK_PIXEL | XCB_CW_BORDER_PIXEL | XCB_CW_OVERRIDE_REDIRECT |
                XCB_CW_SAVE_UNDER | XCB_CW_EVENT_MASK | XCB_CW_COLORMAP, values);
        gc_ = xcb_generate_id(x);
        xcb_create_gc(x, gc_, window_, 0, nullptr);
        const xcb_atom_t kind = atom("_NET_WM_WINDOW_TYPE_COMBO");
        xcb_change_property(x, XCB_PROP_MODE_REPLACE, window_, atom("_NET_WM_WINDOW_TYPE"), XCB_ATOM_ATOM, 32, 1, &kind);
        const char name[] = "prelude\0Prelude";
        xcb_change_property(x, XCB_PROP_MODE_REPLACE, window_, XCB_ATOM_WM_CLASS, XCB_ATOM_STRING, 8, sizeof name, name);
        composite_ = atom(("_NET_WM_CM_S" + std::to_string(number)).c_str());
    }
    xcb_atom_t atom(const char *name) {
        auto reply = own(xcb_intern_atom_reply(x_, xcb_intern_atom(x_, false, uint16_t(strlen(name)), name), nullptr));
        return reply ? reply->atom : xcb_atom_t(XCB_ATOM_NONE);
    }
    bool usable() const { return window_; }
    bool visible() const override { return mapped_; }
    xcb_window_t window() const { return window_; }

    // KWin changes Xft.dpi even when Xwayland keeps the same pixel
    // dimensions. Subscribe after XIM opens, preserving its event mask.
    void watchDisplay() {
        auto attrs = own(xcb_get_window_attributes_reply(x_, xcb_get_window_attributes(x_, screen_->root), nullptr));
        if (!attrs) return;
        const uint32_t mask = attrs->your_event_mask | XCB_EVENT_MASK_PROPERTY_CHANGE;
        xcb_change_window_attributes(x_, screen_->root, XCB_CW_EVENT_MASK, &mask);
    }
    bool displayChanged(const xcb_generic_event_t *event) const {
        const auto type = event->response_type & 0x7f;
        if (randrEvent_ >= 0 && (type == randrEvent_ + XCB_RANDR_SCREEN_CHANGE_NOTIFY ||
                                type == randrEvent_ + XCB_RANDR_NOTIFY)) return true;
        if (type != XCB_PROPERTY_NOTIFY) return false;
        const auto *p = reinterpret_cast<const xcb_property_notify_event_t *>(event);
        return p->window == screen_->root && p->atom == XCB_ATOM_RESOURCE_MANAGER;
    }

    // X has no per-window scale. Toolkits agree on Xft.dpi.
    void measure() override {
        auto reply = own(xcb_get_property_reply(x_, xcb_get_property(x_, false, screen_->root,
            XCB_ATOM_RESOURCE_MANAGER, XCB_ATOM_STRING, 0, 1 << 16), nullptr));
        scale = 1;
        if (!reply || !xcb_get_property_value_length(reply.get())) return;
        const std::string_view all(static_cast<char *>(xcb_get_property_value(reply.get())),
                                   size_t(xcb_get_property_value_length(reply.get())));
        const auto at = all.find("Xft.dpi:");
        if (at == all.npos) return;
        const double dpi = std::atof(std::string(all.substr(at + 8, 16)).c_str());
        if (dpi >= 48 && dpi <= 768) scale = std::max(1.0, std::round(dpi / 96 * 8) / 8);
    }

    Rect monitor(const Rect &caret) override {
        Rect best{0, 0, screen_->width_in_pixels, screen_->height_in_pixels};
        if (!monitors_) return best;
        auto reply = own(xcb_randr_get_monitors_reply(x_, xcb_randr_get_monitors(x_, screen_->root, true), nullptr));
        if (!reply) return best;
        int64_t near = -1;
        for (auto m = xcb_randr_get_monitors_monitors_iterator(reply.get()); m.rem; xcb_randr_monitor_info_next(&m)) {
            const Rect r{m.data->x, m.data->y, m.data->width, m.data->height};
            const int64_t dx = std::max({r.x - caret.x, 0, caret.x - (r.x + r.width - 1)});
            const int64_t dy = std::max({r.y - caret.y, 0, caret.y - (r.y + r.height - 1)});
            const int64_t distance = dx * dx + dy * dy;
            if (near < 0 || distance < near) {
                near = distance;
                best = r;
            }
        }
        return best;
    }

    void show(const Client &client, const Rect &caret, const Rect &bounds) override {
        const int width = int(std::ceil(client.width() * scale)), height = int(std::ceil(client.height() * scale));
        if (width <= 0 || height <= 0 || width > 16384 || height > 16384 || int64_t(width) * height > 16 * 1024 * 1024) return hide();
        const int gap = int(std::lround(4 * scale));
        int x = std::clamp(caret.x, bounds.x, std::max(bounds.x, bounds.x + bounds.width - width));
        int y = caret.y + caret.height + gap;
        if (y + height > bounds.y + bounds.height) y = caret.y - gap - height;
        y = std::clamp(y, bounds.y, std::max(bounds.y, bounds.y + bounds.height - height));
        pixels_.assign(size_t(width) * height, 0);
        if (!client.paint(pixels_.data(), width, height, width * 4, scale)) return hide();
        const uint32_t place[]{uint32_t(x), uint32_t(y), uint32_t(width), uint32_t(height), XCB_STACK_MODE_ABOVE};
        xcb_configure_window(x_, window_, XCB_CONFIG_WINDOW_X | XCB_CONFIG_WINDOW_Y | XCB_CONFIG_WINDOW_WIDTH |
            XCB_CONFIG_WINDOW_HEIGHT | XCB_CONFIG_WINDOW_STACK_MODE, place);
        if (shape_) shape(width, height);
        if (!std::exchange(mapped_, true)) xcb_map_window(x_, window_);
        draw(width, height);
    }
    void hide() override {
        if (std::exchange(mapped_, false)) xcb_unmap_window(x_, window_);
    }
    void redraw(const Client &client) override {
        const int width = int(std::ceil(client.width() * scale)), height = int(std::ceil(client.height() * scale));
        if (!mapped_ || pixels_.size() != size_t(width) * height) return;
        std::ranges::fill(pixels_, 0);
        if (client.paint(pixels_.data(), width, height, width * 4, scale)) draw(width, height);
    }

private:
    // Without a compositor alpha has no effect. Cut the corners instead.
    void shape(int width, int height) {
        auto owner = own(xcb_get_selection_owner_reply(x_, xcb_get_selection_owner(x_, composite_), nullptr));
        if (depth_ == 32 && owner && owner->owner) {
            xcb_shape_mask(x_, XCB_SHAPE_SO_SET, XCB_SHAPE_SK_BOUNDING, window_, 0, 0, XCB_PIXMAP_NONE);
            return;
        }
        std::vector<xcb_rectangle_t> rows;
        for (int y = 0; y < height; ++y) {
            const auto *row = pixels_.data() + size_t(y) * width;
            int left = 0, right = width;
            while (left < right && row[left] >> 24 < 128) ++left;
            while (right > left && row[right - 1] >> 24 < 128) --right;
            if (left == right) continue;
            if (!rows.empty() && rows.back().x == left && rows.back().width == right - left &&
                rows.back().y + rows.back().height == y) ++rows.back().height;
            else rows.push_back({int16_t(left), int16_t(y), uint16_t(right - left), 1});
        }
        xcb_shape_rectangles(x_, XCB_SHAPE_SO_SET, XCB_SHAPE_SK_BOUNDING, XCB_CLIP_ORDERING_YX_BANDED,
                             window_, 0, 0, uint32_t(rows.size()), rows.data());
    }
    void draw(int width, int height) {
        const uint32_t limit = std::min<uint32_t>(xcb_get_maximum_request_length(x_), 1 << 18) * 4 - 64;
        const int step = std::max(1, int(limit / (width * 4)));
        for (int y = 0; y < height; y += step) {
            const int rows = std::min(step, height - y);
            xcb_put_image(x_, XCB_IMAGE_FORMAT_Z_PIXMAP, window_, gc_, uint16_t(width), uint16_t(rows), 0, int16_t(y),
                0, depth_, uint32_t(rows * width * 4), reinterpret_cast<const uint8_t *>(pixels_.data() + size_t(y) * width));
        }
    }
};

// XIM. The panel shows the spelling, over the spot that a client reports.
// Drawing it in place would cost most clients their caret position.
class XimServer {
    xcb_connection_t *x_;
    xcb_window_t root_;
    Editor &editor_;
    xcb_im_t *im_ = nullptr;
    std::map<xcb_im_client_t *, bool> utf8_;
    xkb_context *xkb_ = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    xkb_keymap *keymap_ = nullptr;
    xkb_state *state_ = nullptr;
    int device_ = -1;

    struct Context final : Field {
        XimServer &xim;
        xcb_im_input_context_t *ic;
        bool utf8;
        Context(XimServer &x, xcb_im_input_context_t *c, bool u) : xim(x), ic(c), utf8(u) {}
        ~Context() override { xim.editor_.leave(this); }
        Rect caret() override {
            auto window = xcb_im_input_context_get_focus_window(ic);
            if (!window) window = xcb_im_input_context_get_client_window(ic);
            const auto mask = xcb_im_input_context_get_preedit_attr_mask(ic);
            const auto *attr = xcb_im_input_context_get_preedit_attr(ic);
            Rect at;
            if (mask & XCB_XIM_XNSpotLocation_MASK) {
                // The spot is a baseline. Leave room for descenders below
                // it and for a line of text above.
                at = {attr->spot_location.x, attr->spot_location.y - 16, 0, 20};
            } else if (auto size = own(xcb_get_geometry_reply(xim.x_, xcb_get_geometry(xim.x_, window), nullptr))) {
                at = {0, size->height, 0, 0};
            }
            if (auto moved = own(xcb_translate_coordinates_reply(xim.x_, xcb_translate_coordinates(
                    xim.x_, window, xim.root_, int16_t(at.x), int16_t(at.y)), nullptr))) {
                at.x = moved->dst_x;
                at.y = moved->dst_y;
            }
            return at;
        }
        void commit(const std::string &text) override {
            if (utf8) return xcb_im_commit_string(xim.im_, ic, XCB_XIM_LOOKUP_CHARS, text.data(), uint32_t(text.size()), 0);
            size_t size = 0;
            if (auto encoded = own(xcb_utf8_to_compound_text(text.data(), text.size(), &size)))
                xcb_im_commit_string(xim.im_, ic, XCB_XIM_LOOKUP_CHARS, encoded.get(), uint32_t(size), 0);
        }
        void preedit(const std::string &, int) override {}
    };

    void handle(xcb_im_client_t *client, xcb_im_input_context_t *ic, int op, void *arg) {
        if (op == XCB_XIM_ENCODING_NEGOTIATION) {
            if (arg) utf8_[client] = *static_cast<uint16_t *>(arg) == 1;
            return;
        }
        if (op == XCB_XIM_DISCONNECT) {
            utf8_.erase(client);
            return;
        }
        if (!ic) return;
        if (op == XCB_XIM_CREATE_IC) {
            xcb_im_input_context_set_data(ic, new Context(*this, ic, utf8_[client]),
                [](void *data) { delete static_cast<Context *>(data); });
            return;
        }
        auto *field = static_cast<Context *>(xcb_im_input_context_get_data(ic));
        if (!field) return;
        switch (op) {
        case XCB_XIM_DESTROY_IC: editor_.leave(field); break;
        case XCB_XIM_SET_IC_VALUES: editor_.moved(field); break;
        case XCB_XIM_SET_IC_FOCUS: editor_.enter(field); break;
        case XCB_XIM_UNSET_IC_FOCUS: editor_.leave(field); break;
        case XCB_XIM_RESET_IC: editor_.reset(field); break;
        case XCB_XIM_FORWARD_EVENT: {
            auto *event = static_cast<xcb_key_press_event_t *>(arg);
            const bool release = (event->response_type & 0x7f) == XCB_KEY_RELEASE;
            bool handled = false;
            if (state_) {
                // Core events carry the group in bits 13 and 14. The mouse
                // buttons in between mean nothing to a keyboard.
                const uint32_t mods = event->state & 0xff;
                xkb_state_update_mask(state_, mods, 0, 0, 0, 0, (event->state >> 13) & 3);
                handled = editor_.key(field, xkb_state_key_get_one_sym(state_, event->detail), mods, release, event->detail);
            }
            if (!handled) xcb_im_forward_event(im_, ic, event);
            break;
        }
        default: break;
        }
    }

public:
    XimServer(xcb_connection_t *x, xcb_screen_t *screen, Editor &editor) : x_(x), root_(screen->root), editor_(editor) {
        xcb_compound_text_init();
        uint8_t first = 0;
        if (xkb_ && xkb_x11_setup_xkb_extension(x, 1, 0, XKB_X11_SETUP_XKB_EXTENSION_NO_FLAGS, nullptr, nullptr, &first, nullptr)) {
            device_ = xkb_x11_get_core_keyboard_device_id(x);
            events = first;
            const uint16_t kinds = XCB_XKB_EVENT_TYPE_NEW_KEYBOARD_NOTIFY | XCB_XKB_EVENT_TYPE_MAP_NOTIFY;
            const uint16_t parts = 0xff;
            xcb_xkb_select_events(x, XCB_XKB_ID_USE_CORE_KBD, kinds, 0, kinds, parts, parts, nullptr);
        }
        layout();
    }
    ~XimServer() {
        if (im_) {
            xcb_im_close_im(im_);
            xcb_im_destroy(im_);
        }
        xkb_state_unref(state_);
        xkb_keymap_unref(keymap_);
        xkb_context_unref(xkb_);
    }
    int events = -1;
    void layout() {
        auto *map = device_ < 0 ? nullptr
            : xkb_x11_keymap_new_from_device(xkb_, x_, device_, XKB_KEYMAP_COMPILE_NO_FLAGS);
        if (!map) return;
        xkb_state_unref(state_);
        xkb_keymap_unref(keymap_);
        keymap_ = map;
        state_ = xkb_state_new(map);
    }
    bool open(int screen) {
        if (!state_) return false;
        static uint32_t styles[]{
            XCB_IM_PreeditPosition | XCB_IM_StatusNothing, XCB_IM_PreeditPosition | XCB_IM_StatusNone,
            XCB_IM_PreeditNothing | XCB_IM_StatusNothing, XCB_IM_PreeditNothing | XCB_IM_StatusNone};
        static char compound[] = "COMPOUND_TEXT", utf8[] = "UTF8_STRING";
        static char *names[]{compound, utf8};
        const xcb_im_styles_t style{std::size(styles), styles};
        const xcb_im_encodings_t encoding{std::size(names), names};
        const auto window = xcb_generate_id(x_);
        xcb_create_window(x_, XCB_COPY_FROM_PARENT, window, root_, 0, 0, 1, 1, 0,
                          XCB_WINDOW_CLASS_INPUT_OUTPUT, XCB_COPY_FROM_PARENT, 0, nullptr);
        im_ = xcb_im_create(x_, screen, window, "prelude", XCB_IM_ALL_LOCALES, &style, nullptr, nullptr, &encoding,
            XCB_EVENT_MASK_KEY_PRESS | XCB_EVENT_MASK_KEY_RELEASE,
            [](xcb_im_t *, xcb_im_client_t *client, xcb_im_input_context_t *ic, const xcb_im_packet_header_fr_t *head,
               void *, void *arg, void *self) { static_cast<XimServer *>(self)->handle(client, ic, head->major_opcode, arg); },
            this);
        if (!im_) return false;
        xcb_im_set_use_sync_mode(im_, true);
        if (xcb_im_open_im(im_)) return true;
        xcb_im_destroy(std::exchange(im_, nullptr));
        return false;
    }
    bool filter(xcb_generic_event_t *event) { return im_ && xcb_im_filter_event(im_, event); }
};

using Display = std::unique_ptr<xcb_connection_t, decltype(&xcb_disconnect)>;

class X11 final : public Endpoint {
    Display display;
    Panel panel;
    // XIM cannot report password purpose. Only context-free private edits
    // are allowed, even if the service permits learning in other clients.
    Editor editor{panel, false};
    XimServer xim;
#ifdef PRELUDE_X11_COMPAT
    Bus bus{editor};
#endif
    std::unique_ptr<xcb_generic_event_t, Free> queued;

    void event(xcb_generic_event_t *e) {
        if (xim.filter(e)) return;
        const int type = e->response_type & 0x7f;
        if (type == xim.events) return xim.layout();
        const auto pointer = type == XCB_BUTTON_PRESS ? Pointer::Press : type == XCB_BUTTON_RELEASE ? Pointer::Release
            : type == XCB_MOTION_NOTIFY ? Pointer::Move : Pointer::Leave;
        if (type == XCB_BUTTON_PRESS || type == XCB_BUTTON_RELEASE || type == XCB_MOTION_NOTIFY || type == XCB_LEAVE_NOTIFY) {
            const auto *b = reinterpret_cast<xcb_button_press_event_t *>(e);
            if (b->event == panel.window()) editor.pointer(pointer, b->detail, b->event_x, b->event_y);
        } else if (type == XCB_EXPOSE) {
            editor.pointer(Pointer::Expose, 0, 0, 0);
        }
    }
public:
    X11(Display x, xcb_screen_t *screen, int number)
        : display(std::move(x)), panel(display.get(), screen, number), xim(display.get(), screen, editor) {}
    Frontend kind() const override { return Frontend::Xim; }
    bool open(int number, [[maybe_unused]] bool compatibility) {
        if (!panel.usable() || !xim.open(number)) return false;
        panel.watchDisplay();
#ifdef PRELUDE_X11_COMPAT
        if (compatibility && !bus.open()) return false;
#endif
        return xcb_flush(display.get()) > 0;
    }
    pollfd prepare(Clock::time_point &wake) override {
        auto *x = display.get();
        xcb_flush(x);
        if (!queued) queued.reset(xcb_poll_for_queued_event(x));
        if (queued || xcb_connection_has_error(x)) wake = Clock::now();
        return {xcb_get_file_descriptor(x), POLLIN, 0};
    }
    bool dispatch(short) override {
        auto *x = display.get();
        bool reflow = false;
        // Bound a burst so the other display and timers also get a turn.
        for (int i = 0; i < 256; ++i) {
            if (!queued) queued.reset(xcb_poll_for_event(x));
            if (!queued) break;
            if (panel.displayChanged(queued.get())) reflow = true;
            else event(queued.get());
            queued.reset();
        }
        // Coalesce a monitor transition into one measurement. A hidden
        // panel also needs the new scale before the next keystroke.
        if (reflow && editor.focus()) {
            panel.measure();
            editor.moved(editor.focus());
        }
        return !xcb_connection_has_error(x);
    }
};
} // namespace

std::unique_ptr<Endpoint> xim(bool compatibility) {
    int number = 0;
    Display display(xcb_connect(nullptr, &number), xcb_disconnect);
    if (!display || xcb_connection_has_error(display.get())) return {};
    auto screen = xcb_setup_roots_iterator(xcb_get_setup(display.get()));
    for (int i = 0; i < number && screen.rem; ++i) xcb_screen_next(&screen);
    if (!screen.rem) return {};
    auto backend = std::make_unique<X11>(std::move(display), screen.data, number);
    if (!backend->open(number, compatibility)) return {};
    return backend;
}
} // namespace prelude::global
