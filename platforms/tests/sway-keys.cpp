// Test-only virtual keyboard for the headless compositor from desktop-session.py.
// It accepts no user-provided input and will not connect to another display.
#include "virtual-keyboard-unstable-v1-client.h"
#include "wayland-keys.h"
#include <cstdlib>
#include <cstring>
#include <string_view>
#include <sys/mman.h>
#include <unistd.h>
#include <xkbcommon/xkbcommon.h>

namespace {
wl_seat *seat = nullptr;
zwp_virtual_keyboard_manager_v1 *manager = nullptr;
void global(void *, wl_registry *registry, uint32_t id, const char *name, uint32_t) {
    if (std::string_view(name) == "wl_seat" && !seat)
        seat = static_cast<wl_seat *>(wl_registry_bind(registry, id, &wl_seat_interface, 1));
    if (std::string_view(name) == "zwp_virtual_keyboard_manager_v1" && !manager)
        manager = static_cast<zwp_virtual_keyboard_manager_v1 *>(
            wl_registry_bind(registry, id, &zwp_virtual_keyboard_manager_v1_interface, 1));
}
} // namespace

int main() {
    const char *home = std::getenv("HOME"), *runtime = std::getenv("XDG_RUNTIME_DIR"), *name = std::getenv("WAYLAND_DISPLAY");
    if (!home || !runtime || !name || std::getenv("WAYLAND_SOCKET") ||
        !std::filesystem::path(home).filename().string().starts_with("prelude-sway.") ||
        std::filesystem::path(home) / "runtime" != runtime ||
        std::string_view(name) != "prelude-test" || !std::filesystem::is_socket(std::filesystem::path(runtime) / name))
        return 2;
    auto *display = wl_display_connect(name);
    if (!display) return 3;
    auto *registry = wl_display_get_registry(display);
    const wl_registry_listener listener{global, [](void *, wl_registry *, uint32_t) {}};
    wl_registry_add_listener(registry, &listener, nullptr);
    if (wl_display_roundtrip(display) < 0 || !manager || !seat) return 4;
    auto *keyboard = zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(manager, seat);
    auto *context = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    auto *map = xkb_keymap_new_from_names(context, nullptr, XKB_KEYMAP_COMPILE_NO_FLAGS);
    if (!map) return 5;
    char *contents = xkb_keymap_get_as_string(map, XKB_KEYMAP_FORMAT_TEXT_V1);
    int fd = memfd_create("prelude-test-keymap", MFD_CLOEXEC);
    if (fd < 0 || !contents) return 5;
    auto len = strlen(contents) + 1;
    if (write(fd, contents, len) != ssize_t(len)) return 5;
    zwp_virtual_keyboard_v1_keymap(keyboard, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, len);
    close(fd);
    free(contents);
    xkb_keymap_unref(map);
    xkb_context_unref(context);
    if (wl_display_roundtrip(display) < 0) return 5;
    std::filesystem::create_directory(std::filesystem::path(home) / "keyboard");
    const auto result = exercise(display, home, [keyboard](int code, int down) {
        const auto now = std::chrono::steady_clock::now().time_since_epoch();
        zwp_virtual_keyboard_v1_key(keyboard, std::chrono::duration_cast<std::chrono::milliseconds>(now).count(), code, down);
        if (code == KEY_LEFTCTRL || code == KEY_LEFTSHIFT)
            zwp_virtual_keyboard_v1_modifiers(keyboard, down ? (code == KEY_LEFTCTRL ? 4 : 1) : 0, 0, 0, 0);
    });
    zwp_virtual_keyboard_v1_destroy(keyboard);
    wl_display_flush(display);
    wl_display_disconnect(display);
    return result;
}
