#pragma once
#include <glib.h>
#include <poll.h>
#include <vector>

namespace prelude::global {
// Poll the display, control and GLib sources together. In particular an
// asynchronous desktop peer must never block keyboard or display dispatch.
class Context {
    GMainContext *context_ = g_main_context_default();
    std::vector<GPollFD> descriptors_;
public:
    Context() { g_main_context_acquire(context_); }
    Context(const Context &) = delete;
    ~Context() { g_main_context_release(context_); }

    int wait(pollfd *native, size_t count, int ms) {
        gint priority, timeout;
        g_main_context_prepare(context_, &priority);
        int n = 0;
        for (;;) {
            descriptors_.resize(count + n);
            const int need = g_main_context_query(context_, priority, &timeout, descriptors_.data(), n);
            if (need <= n) { n = need; break; }
            n = need;
        }
        for (size_t i = 0; i < count; ++i)
            descriptors_[n + i] = {native[i].fd, gushort(native[i].events), 0};
        if (timeout >= 0 && timeout < ms) ms = timeout;
        const int result = g_poll(descriptors_.data(), n + count, ms);
        if (result < 0) return result;
        for (size_t i = 0; i < count; ++i) native[i].revents = descriptors_[n + i].revents;
        if (g_main_context_check(context_, priority, descriptors_.data(), n)) g_main_context_dispatch(context_);
        return result;
    }
};
} // namespace prelude::global
