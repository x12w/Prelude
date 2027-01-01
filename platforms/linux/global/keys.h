#pragma once
#include "endpoint.h"
#include <bitset>
#include <utility>

namespace prelude::global {
// An unhandled press must have its matching release, including lone Shift
// which changes mode only on release. A consumed press owns its repeats.
class Keys {
    std::bitset<768> consumed_;
public:
    void reset() { consumed_.reset(); }
    template<class Apply>
    bool filter(Client &client, uint32_t code, uint32_t sym, uint32_t mask, bool release, Apply apply) {
        if (code >= consumed_.size()) return false;
        auto edit = client.key(sym, mask, release);
        bool consume = consumed_[code];
        if (release) consumed_.reset(code);
        else if (edit && edit->handled) {
            consumed_.set(code);
            consume = true;
        }
        if (edit) apply(std::move(*edit));
        return consume;
    }
};
} // namespace prelude::global
