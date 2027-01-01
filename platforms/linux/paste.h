#pragma once
// Invoked only by Ctrl+Shift+F11, with consent. The helper is a fixed
// executable, never a shell command.
#include "prelude_platform.h"
#include <cerrno>
#include <chrono>
#include <cstdlib>
#include <optional>
#include <string>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef PRELUDE_WL_PASTE
#define PRELUDE_WL_PASTE ""
#define PRELUDE_XCLIP ""
#endif
namespace prelude {
// The text of the clipboard, or nothing if it is empty, huge or slow.
inline std::optional<std::string> clipboardText() {
    const auto display = std::getenv("WAYLAND_DISPLAY");
    const bool wayland = display && *display;
    const char *cmd = wayland ? PRELUDE_WL_PASTE : PRELUDE_XCLIP;
    if (*cmd != '/') return {};
    const char *wl[] = {cmd, "--no-newline", "--type", "text", nullptr};
    const char *x[] = {cmd, "-selection", "clipboard", "-target", "UTF8_STRING", "-out", nullptr};
    int pipes[2];
    if (pipe2(pipes, O_CLOEXEC) < 0) return {};
    posix_spawn_file_actions_t actions;
    if (posix_spawn_file_actions_init(&actions) != 0) {
        close(pipes[0]); close(pipes[1]);
        return {};
    }
    pid_t pid;
    const bool ok = !posix_spawn_file_actions_adddup2(&actions, pipes[1], STDOUT_FILENO) &&
        !posix_spawn_file_actions_addopen(&actions, STDERR_FILENO, "/dev/null", O_WRONLY, 0) &&
        !posix_spawn_file_actions_addopen(&actions, STDIN_FILENO, "/dev/null", O_RDONLY, 0) &&
        !posix_spawn(&pid, cmd, &actions, nullptr, const_cast<char **>(wayland ? wl : x), environ);
    posix_spawn_file_actions_destroy(&actions);
    close(pipes[1]);
    if (!ok) { close(pipes[0]); return {}; }
    using namespace std::chrono;
    const auto until = steady_clock::now() + milliseconds(300);
    std::string text;
    bool complete = false;
    while (text.size() <= 16384) {
        auto left = duration_cast<milliseconds>(until - steady_clock::now()).count();
        pollfd fd{pipes[0], POLLIN, 0};
        if (left < 1 || poll(&fd, 1, int(left)) < 1) break;
        char buf[4096];
        auto n = read(pipes[0], buf, sizeof(buf));
        if (n == 0) { complete = true; break; }
        if (n < 0) break;
        text.append(buf, size_t(n));
    }
    close(pipes[0]);
    if (!complete) kill(pid, SIGKILL);
    int status;
    while (waitpid(pid, &status, 0) < 0)
        if (errno != EINTR) return {};
    if (!complete || !WIFEXITED(status) || WEXITSTATUS(status) || text.find('\0') != std::string::npos)
        return {};
    return text;
}
inline bool pasteMenu(PreludeSession *s) {
    if (!prelude_can_paste(s)) return false;
    const auto text = clipboardText();
    return text && prelude_clipboard(s, text->c_str());
}
} // namespace prelude
