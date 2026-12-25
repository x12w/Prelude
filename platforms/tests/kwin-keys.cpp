// Fixed keystrokes for the private KWin instance in wayland-test.sh only.
// This program is opt-in, built for tests and never installed.
#include "test-input-client.h"
#include <linux/input-event-codes.h>
#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <string_view>
#include <thread>

using namespace std::chrono_literals;

namespace {
org_kde_kwin_fake_input *device = nullptr;
void global(void *, wl_registry *registry, uint32_t id, const char *iface, uint32_t version) {
    if (std::string_view(iface) == "org_kde_kwin_fake_input" && version >= 4 && !device)
        device = static_cast<org_kde_kwin_fake_input *>(
            wl_registry_bind(registry, id, &org_kde_kwin_fake_input_interface, 4));
}
void removed(void *, wl_registry *, uint32_t) {}
} // namespace

int main() {
    const char *home = std::getenv("HOME");
    const char *runtime = std::getenv("XDG_RUNTIME_DIR");
    const char *name = std::getenv("WAYLAND_DISPLAY");
    if (!home || !runtime || !name || std::getenv("WAYLAND_SOCKET") ||
        std::string_view(name) != "prelude-test" ||
        !std::filesystem::path(home).filename().string().starts_with("prelude-kwin.") ||
        std::filesystem::path(home) / "runtime" != runtime) return 2;
    auto *display = wl_display_connect("prelude-test");
    if (!display) return 3;
    auto *registry = wl_display_get_registry(display);
    const wl_registry_listener listener{global, removed};
    wl_registry_add_listener(registry, &listener, nullptr);
    if (wl_display_roundtrip(display) < 0 || !device) return 4;
    org_kde_kwin_fake_input_authenticate(device, "Prelude test", "Private virtual keyboard test");
    if (wl_display_roundtrip(display) < 0) return 5;
    // Keep the device alive while the test window acquires keyboard focus.
    for (int i = 0; !std::filesystem::exists(std::filesystem::path(home) / "ready"); ++i) {
        if (i == 200) return 6;
        std::this_thread::sleep_for(100ms);
    }
    int typed = 0;
    for (const auto key : {KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE,
                           KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_LEFT, KEY_ENTER,
                           KEY_R, KEY_E, KEY_N, KEY_G, KEY_O, KEY_N, KEY_G, KEY_SPACE,
                           KEY_1, KEY_SPACE, KEY_TAB, KEY_N, KEY_I, KEY_H, KEY_A, KEY_O}) {
        org_kde_kwin_fake_input_keyboard_key(device, key, 1);
        if (wl_display_roundtrip(display) < 0) return 7;
        std::this_thread::sleep_for(35ms);
        org_kde_kwin_fake_input_keyboard_key(device, key, 0);
        if (wl_display_roundtrip(display) < 0) return 7;
        std::this_thread::sleep_for(65ms);
        if (++typed == 5) {
            // Leave nihao in preedit while the service reloads each look.
            const auto base = std::filesystem::path(home);
            std::filesystem::create_directory(base / "composing");
            for (int i = 0; !std::filesystem::exists(base / "restyled"); ++i) {
                if (i == 100) return 8;
                std::this_thread::sleep_for(100ms);
            }
        } else if (typed == 6) {
            // No gap between edits, cancellation and the next confirmation.
            // A leaked key or stale conversion changes the client's result.
            for (const auto fast : {KEY_J, KEY_I, KEY_N, KEY_T, KEY_I, KEY_A, KEY_N,
                                    KEY_W, KEY_A, KEY_N, KEY_S, KEY_H, KEY_A, KEY_N,
                                    KEY_G, KEY_ESC, KEY_N, KEY_I, KEY_H, KEY_A, KEY_O, KEY_SPACE}) {
                org_kde_kwin_fake_input_keyboard_key(device, fast, 1);
                org_kde_kwin_fake_input_keyboard_key(device, fast, 0);
            }
            if (wl_display_roundtrip(display) < 0) return 7;
        }
    }
    wl_display_disconnect(display);
}
