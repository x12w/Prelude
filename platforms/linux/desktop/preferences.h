#pragma once
#include <filesystem>
#include <map>
#include <string>

namespace prelude {
struct Preferences {
    // Linux appearance and shortcuts. Shared options and any explicitly
    // enabled choice learning are handled by the shared desktop profile.
    bool privateMode = false;
    bool wubi = false;
    bool vertical = false;
    bool nativePanel = true;
    int theme = 0; // system, light, dark
    int style = 0, accent = 0; // catalogue indices, stored as stable identifiers
    bool reduceTransparency = false, quiet = false, rememberAccent = false;
    std::map<std::string, std::string> savedAccents;
    int accentForStyle(int index) const;
    void setStyle(int index);
    void setAccent(int index);
    void setRememberAccent(bool enabled);
    int fontSize = 13; // points
    std::map<std::string, std::string> shortcuts;

    static std::filesystem::path path();
    static Preferences load(bool *valid = nullptr);
    std::string encode() const;
    std::string rows() const;
    bool operator==(const Preferences &) const = default;

private:
    // Preserve fields introduced by other versions of the settings clients.
    std::string extra_;
};
} // namespace prelude
