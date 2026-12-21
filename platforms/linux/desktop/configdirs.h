#pragma once
#include <cstdlib>
#include <filesystem>
#include <sstream>
#include <string>
#include <vector>

namespace prelude {
// Keep the normal user files writable. System profiles are read-only defaults
// in XDG order and must not be picked up from the working directory.
inline std::vector<std::filesystem::path> systemConfigDirs() {
    const auto *dirs = std::getenv("XDG_CONFIG_DIRS");
    std::istringstream paths(dirs && *dirs ? dirs : "/etc/xdg");
    std::vector<std::filesystem::path> result;
    for (std::string dir; std::getline(paths, dir, ':');) {
        const std::filesystem::path path(dir);
        if (path.is_absolute()) result.push_back(path / "prelude");
    }
    return result;
}
} // namespace prelude
