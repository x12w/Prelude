// Fixed keystrokes for the private KWin instance in wayland-test.sh only.
// This program is opt-in, built for tests and never installed.
#include "test-input-client.h"
#include "wayland-keys.h"
#include <cstdlib>
#include <filesystem>
#include <string_view>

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
    // Keep the pointer away from candidate hover states and editor tooltips
    // when the private virtual output shrinks during a capture.
    org_kde_kwin_fake_input_pointer_motion_absolute(device, wl_fixed_from_int(2), wl_fixed_from_int(2));
    if (wl_display_roundtrip(display) < 0) return 5;
    const int result = exercise(display, home, [](int code, int down) {
        org_kde_kwin_fake_input_keyboard_key(device, code, down);
    });
    wl_display_disconnect(display);
    return result;
}
