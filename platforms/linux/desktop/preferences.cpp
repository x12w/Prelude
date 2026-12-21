#include "preferences.h"
#include "configdirs.h"
#include "catalog.h"
#include <nlohmann/json.hpp>
#include <cstdlib>
#include <fstream>

namespace prelude {
using Json = nlohmann::json;

static int indexOf(const auto &catalog, const std::string &id) {
    for (int i = 0; i < int(catalog.size()); ++i)
        if (catalog[i].id == id) return i;
    return -1;
}

std::filesystem::path Preferences::path() {
    if (auto base = std::getenv("XDG_CONFIG_HOME"); base && base[0] == '/')
        return std::filesystem::path(base) / "prelude/desktop.json";
    if (auto home = std::getenv("HOME"); home && home[0] == '/')
        return std::filesystem::path(home) / ".config/prelude/desktop.json";
    return {};
}

Preferences Preferences::load(bool *valid) {
    if (valid) *valid = false;
    std::error_code ec;
    auto file = path();
    if (file.empty()) return {};
    auto size = std::filesystem::file_size(file, ec);
    if (ec == std::errc::no_such_file_or_directory) {
        for (const auto &root : systemConfigDirs()) {
            file = root / "desktop.json";
            size = std::filesystem::file_size(file, ec);
            if (ec != std::errc::no_such_file_or_directory) break;
        }
    }
    if (ec == std::errc::no_such_file_or_directory) {
        if (valid) *valid = true;
        return {};
    }
    if (ec || size == 0 || size > 512 * 1024) return {};
    std::ifstream in(file, std::ios::binary);
    std::string bytes(size, '\0');
    if (!in.read(bytes.data(), size)) return {};
    try {
        const auto json = Json::parse(bytes, [](int depth, auto, auto &) { return depth < 5; });
        Preferences p;
        // json::value<int> otherwise truncates decimal and overflowing settings.
        const auto inRange = [&](const char *key, int lo, int hi) {
            const auto it = json.find(key);
            return it == json.end() || (it->is_number_integer() && *it >= lo && *it <= hi);
        };
        if (!json.is_object() || !inRange("version", 1, 1) || !inRange("theme", 0, 2) ||
            !inRange("fontSize", 10, 22)) return {};
        p.autoNext = json.value("autoNext", p.autoNext);
        p.privateMode = json.value("privateMode", p.privateMode);
        p.wubi = json.value("wubi", p.wubi);
        p.vertical = json.value("vertical", p.vertical);
        p.nativePanel = json.value("nativePanel", p.nativePanel);
        p.theme = json.value("theme", p.theme);
        p.style = indexOf(looks::materials, json.value("style", "frosted"));
        p.accent = indexOf(looks::accents, json.value("accent", "ocean"));
        p.quiet = json.value("quiet", false);
        p.rememberAccent = json.value("rememberAccent", false);
        p.savedAccents = json.value("savedAccents", p.savedAccents);
        if (p.savedAccents.size() > looks::materials.size()) return {};
        for (const auto &[style, accent] : p.savedAccents)
            if (indexOf(looks::materials, style) < 0 || indexOf(looks::accents, accent) < 0) return {};
        p.reduceTransparency = json.value("reduceTransparency", false);
        if (p.style < 0 || p.accent < 0) return {};
        p.fontSize = json.value("fontSize", p.fontSize);
        p.shortcuts = json.value("shortcuts", p.shortcuts);
        if (p.shortcuts.size() > 1000) return {};
        for (const auto &[key, word] : p.shortcuts) {
            if (key.empty() || key.size() > 32 || key.find_first_not_of("abcdefghijklmnopqrstuvwxyz") != std::string::npos ||
                word.empty() || word.size() > 256 || word.find_first_of("\r\n\t\0", 0, 4) != std::string::npos)
                return {};
        }
        if (valid) *valid = true;
        return p;
    } catch (const Json::exception &) {
        return {};
    }
}

void Preferences::setStyle(int index) {
    if (index == style) return;
    style = index;
    if (!rememberAccent) return;
    const auto &material = looks::materials.at(index);
    const auto saved = savedAccents.find(std::string(material.id));
    setAccent(saved == savedAccents.end() ? material.suggested : indexOf(looks::accents, saved->second));
}

void Preferences::setAccent(int index) {
    accent = index;
    if (rememberAccent)
        savedAccents[std::string(looks::materials.at(style).id)] = looks::accents.at(index).id;
}

void Preferences::setRememberAccent(bool enabled) {
    rememberAccent = enabled;
    if (enabled) setAccent(accent);
}

std::string Preferences::encode() const {
    return Json{{"version", 1}, {"autoNext", autoNext}, {"privateMode", privateMode},
                {"wubi", wubi}, {"vertical", vertical}, {"theme", theme},
                {"style", looks::materials.at(style).id}, {"accent", looks::accents.at(accent).id},
                {"rememberAccent", rememberAccent}, {"savedAccents", savedAccents},
                {"quiet", quiet}, {"reduceTransparency", reduceTransparency}, {"fontSize", fontSize}, {"nativePanel", nativePanel}, {"shortcuts", shortcuts}}.dump(2) + "\n";
}

std::string Preferences::rows() const {
    std::string text;
    for (const auto &[key, word] : shortcuts) text += key + "\t" + word + "\n";
    return text;
}
} // namespace prelude
