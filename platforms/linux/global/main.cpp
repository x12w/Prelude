#include "endpoint.h"
#include "prelude_platform.h"
#include "../direct/colors.h"
#include "context.h"
#ifdef PRELUDE_GNOME
#include "shell.h"
#endif
#include <algorithm>
#include <array>
#include <cerrno>
#include <cstdio>
#include <charconv>
#include <fcntl.h>
#include <cstdlib>
#include <cstring>
#include <csignal>
#include <string_view>
#include <sys/signalfd.h>
#include <unistd.h>
#include <thread>
#include <vector>

namespace prelude::global {
void serviceError(const char *message, const char *detail) {
    const auto *label = prelude_ui_label(prelude_global_language(), message);
    if (detail) fprintf(stderr, "prelude service: %s (%s)\n", label, detail);
    else fprintf(stderr, "prelude service: %s\n", label);
}

namespace {
bool present(const char *key) {
    const char *value = std::getenv(key);
    return value && *value;
}

int status(bool json) {
    const auto bound = prelude_global_probe();
    const char *wayland = (bound & InputV1) ? "input-method-v1" :
                          (bound & InputV2) ? "input-method-v2" : "none";
    if (!json) {
        const int locale = prelude_global_language();
        const auto text = [locale](const char *key) { return prelude_ui_label(locale, key); };
        const auto state = [&](bool on) { return text(on ? "已开启" : "已关闭"); };
        puts(text(bound ? "独立服务运行中" : "独立服务未运行"));
        printf("  Wayland    %s\n", bound & (InputV1 | InputV2) ? wayland : state(false));
        printf("  XIM        %s\n", state(bound & Xim));
        printf("  GNOME      %s\n", state(bound & Gnome));
        printf("  %s    %s\n", text("本地套接字"), state(bound & Local));
        printf("  %s    %s\n", text("Wayland 原生输入"), state(nativeWayland(bound)));
        return bound ? 0 : 1;
    }
    printf("{\"running\":%s,\"wayland\":\"%s\",\"xim\":%s,\"shell\":%s,\"toolkit\":%s,\"nativeWayland\":%s}\n",
           bound ? "true" : "false", wayland, bound & Xim ? "true" : "false",
           bound & Gnome ? "true" : "false", bound & Local ? "true" : "false",
           nativeWayland(bound) ? "true" : "false");
    return bound ? 0 : 1;
}

int run(std::string_view option, int signals, bool inherited) {
    if (inherited) {
        // The compositor gives its child a private display. Do not also
        // pass that descriptor on to an on-demand input service.
        const std::string_view value(std::getenv("WAYLAND_SOCKET"));
        int fd = -1;
        auto result = std::from_chars(value.begin(), value.end(), fd);
        if (result.ec != std::errc{} || result.ptr != value.end() || fd < 3 ||
            fcntl(fd, F_SETFD, FD_CLOEXEC) < 0) return 1;
    }
    if ((option == "--wayland" && !inherited && !present("WAYLAND_DISPLAY")) ||
        (option == "--xim" && !present("DISPLAY"))) {
        serviceError("请求的显示服务不可用");
        return 1;
    }
    const auto previous = prelude_global_probe();
    if (previous) {
        // A live KWin selection replaces a toolkit-only login process. Never
        // stop the compositor-owned service from an ordinary startup.
        if (!inherited || (previous & InputV1) || !prelude_global_request_stop()) {
            serviceError("此会话已启动输入服务");
            return 1;
        }
        for (int tries = 0; tries < 40 && prelude_global_probe(); ++tries)
            std::this_thread::sleep_for(25ms);
    }
    Context context;
    Palette palette;
    bool dark = palette.dark();
    std::unique_ptr<Running, decltype(&prelude_global_stop)>
        host(prelude_global_start(inherited, dark), prelude_global_stop);
    if (!host) return 1;
    std::vector<std::unique_ptr<Endpoint>> endpoints;
    uint8_t bound = Local;
    [[maybe_unused]] auto add = [&](std::unique_ptr<Endpoint> backend) {
        if (backend) {
            bound |= backend->kind();
            endpoints.push_back(std::move(backend));
        }
    };
#ifdef PRELUDE_WAYLAND
    if (option != "--toolkit" && option != "--xim" && (inherited || present("WAYLAND_DISPLAY")))
        add(wayland(inherited));
#endif
    if (!(bound & (InputV1 | InputV2)) && (option == "--wayland" || (inherited && option == "--auto"))) {
        serviceError("无法接入 Wayland 输入法，请检查当前会话的虚拟键盘设置。");
        return 1;
    }
#ifdef PRELUDE_XIM
    const auto *compat = std::getenv("PRELUDE_X11_COMPAT");
    const bool x11Compat = compat && std::string_view(compat) == "1";
    if ((option == "--auto" || option == "--xim") && present("DISPLAY")) add(xim(x11Compat));
    // Xwayland may be restarted independently of the Wayland session.
    const bool secondaryX = option == "--auto" && (inherited || present("WAYLAND_DISPLAY")) && (bound & Xim);
    auto retryX = Clock::time_point::max();
#endif
    if (!(bound & Xim) && option == "--xim") {
        serviceError("无法在当前 X11 显示器上注册 @im=prelude");
        return 1;
    }
#ifdef PRELUDE_GNOME
    Shell shell;
    const auto *desktop = std::getenv("XDG_CURRENT_DESKTOP");
    if (option == "--auto" && !(bound & (InputV1 | InputV2)) && present("WAYLAND_DISPLAY") &&
        desktop && std::strstr(desktop, "GNOME")) shell.listen();
#endif
    prelude_global_publish(host.get(), bound, dark);
    fprintf(stderr, "prelude service: socket%s%s%s\n",
            bound & InputV1 ? ", Wayland v1" : "", bound & InputV2 ? ", Wayland v2" : "",
            bound & Xim ? ", XIM @im=prelude" : "");

    std::array<pollfd, 5> fds{{{signals, POLLIN, 0}, {prelude_global_control(host.get()), POLLIN, 0}}};
    auto checkPalette = Clock::now() + 2s;
    auto retryEngine = Clock::time_point::max();
    int result = 0;
    for (;;) {
        auto wake = std::min(checkPalette, retryEngine);
        fds[2] = {prelude_global_engine(host.get()), POLLRDHUP, 0};
        size_t count = 3;
        for (auto &endpoint : endpoints) fds[count++] = endpoint->prepare(wake);
        const auto ms = std::chrono::ceil<std::chrono::milliseconds>(wake - Clock::now());
        if (context.wait(fds.data(), count, int(std::max(0ms, ms).count())) < 0) {
            if (errno == EINTR) continue;
            perror("prelude service: poll");
            return 1;
        }
        if (fds[0].revents) break;
        if (fds[1].revents && prelude_global_stopping(host.get())) break;
#ifdef PRELUDE_GNOME
        if (shell.active() != bool(bound & Gnome)) {
            bound ^= Gnome;
            prelude_global_publish(host.get(), bound, dark);
        }
#endif
        const auto now = Clock::now();
        if (fds[2].revents || now >= retryEngine || now >= checkPalette) {
            if (now >= checkPalette) {
                dark = palette.dark();
                checkPalette = now + 2s;
            }
            // A worker upgrade should not have to wait for a palette change.
            prelude_global_publish(host.get(), bound, dark);
            retryEngine = prelude_global_engine(host.get()) < 0 ? now + 100ms : Clock::time_point::max();
        }
        size_t i = 3;
        for (auto it = endpoints.begin(); it != endpoints.end();) {
            const short events = fds[i++].revents;
            if (!(events & (POLLERR | POLLHUP | POLLNVAL)) && (*it)->dispatch(events)) {
                ++it;
                continue;
            }
#ifdef PRELUDE_XIM
            if (secondaryX && (*it)->kind() == Xim) {
                it = endpoints.erase(it);
                bound &= ~Xim;
                prelude_global_publish(host.get(), bound, dark);
                retryX = Clock::now() + 2s;
                continue;
            }
#endif
            serviceError("显示连接已断开");
            result = 1;
            break;
        }
        if (result) break;
#ifdef PRELUDE_XIM
        if (Clock::now() >= retryX) {
            add(xim(x11Compat));
            if (bound & Xim) {
                prelude_global_publish(host.get(), bound, dark);
                retryX = Clock::time_point::max();
            } else {
                retryX = Clock::now() + 10s;
            }
        }
#endif
    }
    endpoints.clear(); // release grabs before dropping the desktop lease
    return result;
}
} // namespace
} // namespace prelude::global

int main(int argc, char **argv) {
    using namespace prelude::global;
    std::string_view mode = argc == 1 ? "--auto" : argc == 2 ? argv[1] : "";
    if (mode == "--check" || mode == "--status") return status(mode == "--check");
    if (mode == "--stop") {
        if (!prelude_global_request_stop()) {
            serviceError("没有可停止的独立会话。如果输入法由桌面管理，请在桌面设置中切换。");
            return 1;
        }
        for (int i = 0; i < 60; ++i) {
            std::this_thread::sleep_for(25ms);
            const auto bound = prelude_global_probe();
            if (!bound || (bound & InputV1)) return 0;
        }
        return 1;
    }
    if (mode != "--auto" && mode != "--wayland" && mode != "--xim" && mode != "--toolkit") {
        fputs("Usage: prelude service run [--auto|--wayland|--xim|--toolkit]\n"
              "  --auto     Use the compositor and XIM where available, with local toolkit clients.\n"
              "  --wayland Require the compositor input method. Do not open X11.\n"
              "  --xim      Require ownership of @im=prelude. Do not open Wayland.\n"
              "  --toolkit  Serve local clients only (Qt, GTK, terminal).\n"
              "  prelude status --json   Report the endpoints of the existing service as JSON.\n"
              "  prelude service stop    Stop an ordinary session service owned by this user.\n", stdout);
        return mode == "--help" ? 0 : 2;
    }
    signal(SIGPIPE, SIG_IGN);
    const bool inherited = present("WAYLAND_SOCKET") && (mode == "--auto" || mode == "--wayland");
    sigset_t mask;
    sigemptyset(&mask);
    sigaddset(&mask, SIGTERM);
    if (inherited) {
        // KWin waits synchronously for its child to exit. A signalfd cannot
        // wake a Wayland roundtrip that needs KWin itself to dispatch. Only
        // the disposable display adapter exits here; the input host is a
        // separate process and the next adapter reclaims the socket lease.
        struct sigaction action{};
        action.sa_handler = [](int) { _exit(0); };
        sigemptyset(&action.sa_mask);
        if (sigaction(SIGTERM, &action, nullptr) < 0 ||
            sigprocmask(SIG_UNBLOCK, &mask, nullptr) < 0) return 1;
        sigemptyset(&mask);
    }
    for (int sig : {SIGINT, SIGHUP}) sigaddset(&mask, sig);
    if (sigprocmask(SIG_BLOCK, &mask, nullptr) < 0) return 1;
    int fd = signalfd(-1, &mask, SFD_CLOEXEC | SFD_NONBLOCK);
    if (fd < 0) return 1;
    const int result = run(mode, fd, inherited);
    close(fd);
    return result;
}
