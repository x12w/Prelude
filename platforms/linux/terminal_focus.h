#pragma once
#include <string>
#include <sys/inotify.h>
#include <unistd.h>

// Shared with prelude-local tui. The check is local, non-blocking and
// independent of the selected engine (platforms/src/terminal_focus.rs).
extern "C" bool prelude_tui_focused();
extern "C" int prelude_tui_marker();

// Legacy popups have no periodic refresh. A switch between panes in the
// same terminal window doesn't cause a toolkit focus event either.
class TerminalFocusWatch {
    int fd_ = -1;
public:
    TerminalFocusWatch() {
        const int marker = prelude_tui_marker();
        if (marker < 0) return;
        const auto path = "/proc/self/fd/" + std::to_string(marker);
        fd_ = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
        if (fd_ >= 0 && inotify_add_watch(fd_, path.c_str(), IN_ATTRIB | IN_MODIFY) < 0) {
            close(fd_);
            fd_ = -1;
        }
    }
    ~TerminalFocusWatch() { if (fd_ >= 0) close(fd_); }
    TerminalFocusWatch(const TerminalFocusWatch &) = delete;
    TerminalFocusWatch &operator=(const TerminalFocusWatch &) = delete;
    int fd() const { return fd_; }
    bool claimed() const {
        char events[4096];
        return read(fd_, events, sizeof events) > 0 && prelude_tui_focused();
    }
};
