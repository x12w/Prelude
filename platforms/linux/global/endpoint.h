#pragma once
#include "host.h"
#include "../direct/client.h"
#include <chrono>
#include <memory>
#include <poll.h>

namespace prelude::global {
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;
using direct::Client;
using direct::Edit;

// Each frontend owns its connection and focus lifecycle. The main loop is
// the only reader of the display fds. Model and session work lives in Rust.
struct Endpoint {
    virtual ~Endpoint() = default;
    virtual Frontend kind() const = 0;
    virtual pollfd prepare(Clock::time_point &wake) = 0;
    virtual bool dispatch(short events) = 0;
};
std::unique_ptr<Endpoint> wayland(bool inherited);
std::unique_ptr<Endpoint> xim(bool compatibility);
} // namespace prelude::global
