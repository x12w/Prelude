#include "../direct/colors.h"
#include <cstring>
#include <memory>
#include <optional>
#include <string>

namespace prelude::global {
namespace {
using KeyFile = std::unique_ptr<GKeyFile, decltype(&g_key_file_unref)>;
using Text = std::unique_ptr<char, decltype(&g_free)>;
std::optional<bool> plasma() {
    KeyFile config(g_key_file_new(), g_key_file_unref);
    const std::string path = std::string(g_get_user_config_dir()) + "/kdeglobals";
    if (!g_key_file_load_from_file(config.get(), path.c_str(), G_KEY_FILE_NONE, nullptr)) return {};
    g_key_file_set_list_separator(config.get(), ',');
    gsize n = 0;
    std::unique_ptr<gint, decltype(&g_free)> rgb(
        g_key_file_get_integer_list(config.get(), "Colors:Window", "BackgroundNormal", &n, nullptr), g_free);
    if (rgb && n >= 3) {
        const int *p = rgb.get();
        return 299LL * p[0] + 587LL * p[1] + 114LL * p[2] < 128000;
    }
    Text name(g_key_file_get_string(config.get(), "General", "ColorScheme", nullptr), g_free);
    if (!name) return {};
    Text lower(g_ascii_strdown(name.get(), -1), g_free);
    return bool(std::strstr(lower.get(), "dark"));
}
} // namespace

Palette::Palette() {
    const auto *desktop = g_getenv("XDG_CURRENT_DESKTOP");
    plasma_ = desktop && std::strstr(desktop, "KDE");
    if (auto *source = g_settings_schema_source_get_default()) {
        if (auto *schema = g_settings_schema_source_lookup(source, "org.gnome.desktop.interface", true)) {
            if (g_settings_schema_has_key(schema, "color-scheme")) settings_ = g_settings_new_full(schema, nullptr, nullptr);
            g_settings_schema_unref(schema);
        }
    }
}

Palette::~Palette() { g_clear_object(&settings_); }

bool Palette::dark() const {
    if (plasma_) {
        if (auto value = plasma()) return *value;
    }
    if (settings_) {
        Text scheme(g_settings_get_string(settings_, "color-scheme"), g_free);
        if (g_strcmp0(scheme.get(), "prefer-dark") == 0) return true;
        if (g_strcmp0(scheme.get(), "prefer-light") == 0) return false;
    }
    const auto *theme = g_getenv("GTK_THEME");
    return theme && (std::strstr(theme, ":dark") || std::strstr(theme, "-dark"));
}
} // namespace prelude::global
