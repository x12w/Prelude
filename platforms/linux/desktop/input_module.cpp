#include "integration.h"
#include <link.h>
#include <string_view>

namespace prelude {
QString Integration::inputModule() {
    // Inspect only this settings process. Environment variables alone cannot
    // tell which of two identically named Qt plugins the loader selected.
    struct Modules { bool direct = false, fcitx = false, panel = false; } loaded;
    dl_iterate_phdr([](dl_phdr_info *obj, size_t, void *data) {
        auto &m = *static_cast<Modules *>(data);
        const std::string_view path(obj->dlpi_name ? obj->dlpi_name : "");
        const auto name = path.substr(path.find_last_of('/') + 1);
        m.direct |= name == "libprelude-qt-client.so";
        m.fcitx |= name == "libfcitx5platforminputcontextplugin.so";
        m.panel |= name == "libprelude-panel.so" || name.starts_with("libprelude-panel.so.");
        return 0;
    }, &loaded);
    if (loaded.direct) return QStringLiteral("prelude-local");
    if (loaded.fcitx) return loaded.panel ? QStringLiteral("prelude") : QStringLiteral("fcitx");
    return QStringLiteral("other");
}
} // namespace prelude
