// Value copies can be captured by asynchronous pickers after a refresh.
#pragma once
#include "prelude_platform.h"
#include <map>
#include <memory>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace prelude {
struct InkCandidate {
    std::string text, reading;
};
inline std::vector<InkCandidate> recognizeInk(const PreludeResources *data, const std::vector<float> &sample) {
    std::vector<InkCandidate> result;
    auto copy = [](void *ctx, const char *text, const char *reading) {
        static_cast<std::vector<InkCandidate> *>(ctx)->push_back({text, reading});
    };
    if (sample.size() % 3 || !prelude_ink_candidates(data, sample.data(), sample.size() / 3, copy, &result))
        result.clear();
    return result;
}

struct WordPreview {
    uint32_t version = 0, count = 0;
    std::string sample, digest, approval;

    explicit WordPreview(std::string_view bytes, const char *user = nullptr) {
        auto copy = [](void *ctx, const PreWordPreview *v) {
            auto &p = *static_cast<WordPreview *>(ctx);
            p.version = v->version;
            p.count = v->count;
            p.sample = v->sample;
            p.digest = v->digest;
            p.approval = v->approval;
        };
        prelude_preview_words(user, reinterpret_cast<const uint8_t *>(bytes.data()), bytes.size(), copy, this);
    }
    explicit operator bool() const { return version != 0; }
};

struct DesktopSettings {
    std::map<std::string, int> values;
    std::vector<int> ordered, available;

    bool reload() {
        auto option = [](void *ctx, const char *key, int32_t value) {
            static_cast<DesktopSettings *>(ctx)->values.emplace(key, value);
        };
        auto method = [](void *ctx, int32_t mode, int32_t usable) {
            auto &data = *static_cast<DesktopSettings *>(ctx);
            data.ordered.push_back(mode);
            if (usable) data.available.push_back(mode);
        };
        DesktopSettings next;
        if (!prelude_read_settings(nullptr, &next, option, method)) return false;
        *this = std::move(next);
        return true;
    }
};

struct PackItem {
    std::string key, locale, title, group, description, channel, state, version;
    uint64_t local;
    uint32_t remote, count, kib;
    bool enabled, available, newer;
};

class PackCatalog {
    std::unique_ptr<PrePacks, decltype(&prelude_packs_close)> index{nullptr, prelude_packs_close};
    std::vector<PackItem> items;
public:
    bool load(const std::string &family, const std::string &channel, const std::string &languageGroup) {
        auto append = [](void *context, const PrePack *r) {
            static_cast<PackCatalog *>(context)->items.push_back({
                r->key, r->locale, r->title, r->group, r->description, r->channel, r->state, r->version,
                r->local, r->remote, r->count, r->kib, r->enabled != 0, r->available != 0, r->newer != 0
            });
        };
        items.clear();
        index.reset(prelude_packs_open(nullptr, family.c_str(), channel.c_str(),
                                       languageGroup.c_str(), append, this));
        if (!index) items.clear();
        return bool(index);
    }
    const std::vector<PackItem> &entries() const { return items; }
    std::vector<size_t> filter(const std::string &query, int language, const std::string &group, int scope) const {
        std::vector<size_t> matches;
        prelude_packs_filter(index.get(), query.c_str(), language, group.c_str(), scope,
            [](void *context, size_t i) { static_cast<std::vector<size_t> *>(context)->push_back(i); },
            &matches);
        return matches;
    }
};

// Rows borrow the UTF-8 strings in this snapshot. Copy selected values
// before opening a picker or dispatching an asynchronous action.
class EntryCatalog {
    std::unique_ptr<PreEntries, decltype(&prelude_entries_close)> owner{nullptr, prelude_entries_close};
    PreEntryList info{};
public:
    void clear() { owner.reset(); info = {}; }
    bool load(const char *list, const std::string &id = {}, const char *user = nullptr) {
        info = prelude_entries_open(user, list, id.c_str());
        owner.reset(info.index);
        return bool(owner);
    }
    const PreEntryList &summary() const { return info; }
    size_t size() const { return info.count; }
    PreEntry at(size_t i) const { return prelude_entries_at(owner.get(), i); }
    std::vector<size_t> filter(const std::string &query, const char *mode = nullptr, int kind = 0) const {
        std::vector<size_t> matches;
        prelude_entries_filter(owner.get(), query.c_str(), mode, kind,
            [](void *context, size_t i) { static_cast<std::vector<size_t> *>(context)->push_back(i); },
            &matches);
        return matches;
    }
};

struct ExtensionItem {
    std::string key, title, format, digest;
    uint32_t version;
    bool active;
};

struct ExtensionCatalog {
    std::vector<ExtensionItem> entries;
    int selected;
    bool readable;
    std::string selectionDigest;

    explicit ExtensionCatalog(const char *kind, const std::string &preferred = {}) {
        auto append = [](void *context, const PreExtension *row) {
            auto &items = static_cast<ExtensionCatalog *>(context)->entries;
            items.push_back({row->key, row->title, row->format, row->digest, row->version, row->active != 0});
        };
        const auto state = prelude_catalog(nullptr, kind, preferred.c_str(), append, this);
        selected = state.selected;
        readable = state.readable != 0;
        selectionDigest = state.selection_digest;
    }
};
}
