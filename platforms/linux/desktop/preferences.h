#pragma once
#include <filesystem>
#include <map>
#include <string>

namespace prelude {
struct Preferences {
    // Only explicit user settings and shortcuts live here. The input service
    // never writes application text or a history of accepted candidates.
    bool autoNext = true;
    bool privateMode = false;
    bool wubi = false;
    bool vertical = false;
    bool nativePanel = true;
    int theme = 0; // system, light, dark
    int style = 0, accent = 0; // catalogue indices, stored as stable identifiers
    bool reduceTransparency = false;
    int fontSize = 13; // points
    std::map<std::string, std::string> shortcuts;

    static std::filesystem::path path();
    static Preferences load(bool *valid = nullptr);
    std::string encode() const;
    std::string rows() const;
    bool operator==(const Preferences &) const = default;
};
} // namespace prelude
