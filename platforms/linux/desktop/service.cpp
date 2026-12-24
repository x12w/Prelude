// The application owns its event loop, keyboard and engine. Only the protocol
// frontends and system integration modules are loaded from the runtime.
#include "configdirs.h"
#include "pinyin_preedit.h"
#include <fcitx-utils/dbus/bus.h>
#include <fcitx-utils/event.h>
#include <fcitx-utils/standardpaths.h>
#include <fcitx/addonfactory.h>
#include <fcitx/addonloader.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputcontext.h>
#include <fcitx/inputmethodmanager.h>
#include <fcitx/instance.h>
#include <dbus_public.h>
#include <wayland_public.h>
#include <algorithm>
#include <cerrno>
#include <clocale>
#include <csignal>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <stdexcept>
#include <string>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

FCITX_DEFINE_STATIC_ADDON_REGISTRY(preludeFactories)
FCITX_IMPORT_ADDON_FACTORY(preludeFactories, keyboard);
FCITX_IMPORT_ADDON_FACTORY(preludeFactories, prelude);

namespace {
namespace fs = std::filesystem;
using namespace fcitx;

std::string env(const char *key, const std::string &fallback) {
    const auto *value = std::getenv(key);
    return value && *value ? value : fallback;
}

fs::path xdg(const char *key, const fs::path &fallback) {
    const fs::path value = env(key, "");
    return value.is_absolute() ? value : fallback;
}

bool preparePaths() {
    const fs::path home = env("HOME", "");
    if (!home.is_absolute()) throw std::runtime_error("Set HOME to an absolute path");
    const auto config = xdg("XDG_CONFIG_HOME", home / ".config");
    const auto data = xdg("XDG_DATA_HOME", home / ".local/share");
    const auto settings = config / "prelude/compat";
    // Prefer an explicit Prelude profile over the legacy Fcitx fallback.
    // Keep the system profile's chosen default on first login, too.
    const auto skip = env("SKIP_FCITX_USER_PATH", "");
    const bool user = skip != "1" && skip != "true" && skip != "True";
    const auto hasProfile = [](const fs::path &dir) {
        std::error_code error;
        return fs::is_regular_file(dir / "profile", error);
    };
    bool firstRun = !user || !hasProfile(settings);
    std::string defaults;
    for (const auto &root : prelude::systemConfigDirs()) {
        const auto dir = root / "compat";
        if (!defaults.empty()) defaults += ':';
        defaults += dir.string();
        if (hasProfile(dir)) firstRun = false;
    }
    if (user) {
        if (!defaults.empty()) defaults += ':';
        defaults += (config / "fcitx5").string();
    }
    // A clean install starts in its configured input method, without
    // requiring a separate Ctrl+Space in every newly created editor.
    if (!defaults.empty()) defaults += ':';
    defaults += PRELUDE_DATA_DIR "/defaults";
    setenv("FCITX_CONFIG_HOME", settings.c_str(), 1);
    setenv("FCITX_CONFIG_DIRS", defaults.c_str(), 1);
    setenv("FCITX_DATA_HOME", (data / "prelude/compat").c_str(), 1);
    std::string dirs = PRELUDE_DATA_DIR "/compat:" PRELUDE_SHARE ":";
    if (std::string_view(PRELUDE_COMPAT).size()) {
        dirs += PRELUDE_COMPAT "/share:";
        const auto addons = PRELUDE_COMPAT "/lib/fcitx5:" +
                            StandardPaths::fcitxPath("addondir").string();
        setenv("FCITX_ADDON_DIRS", addons.c_str(), 1);
    }
    dirs += env("XDG_DATA_DIRS", "/usr/local/share:/usr/share");
    setenv("XDG_DATA_DIRS", dirs.c_str(), 1);
    unsetenv("FCITX_DATA_DIRS");
    return firstRun;
}

volatile std::sig_atomic_t signalFd = -1;
void signalHandler(int sig) {
    const int saved = errno;
    const auto byte = static_cast<uint8_t>(sig);
    const auto result = write(signalFd, &byte, sizeof(byte));
    (void)result;
    errno = saved;
}

void setupSignals(Instance &instance) {
    int fds[2];
    if (pipe2(fds, O_CLOEXEC | O_NONBLOCK) != 0)
        throw std::runtime_error("Cannot open signal pipe");
    signalFd = fds[1];
    struct sigaction act{};
    sigemptyset(&act.sa_mask);
    act.sa_handler = signalHandler;
    act.sa_flags = SA_RESTART;
    for (int sig : {SIGTERM, SIGINT, SIGQUIT, SIGUSR1, SIGCHLD})
        sigaction(sig, &act, nullptr);
    std::signal(SIGPIPE, SIG_IGN);
    instance.setSignalPipe(fds[0]);
}

void configureProfile(Instance &instance, bool firstRun) {
    auto &manager = instance.inputMethodManager();
    if (!manager.entry("keyboard-us") || !manager.entry("prelude") ||
        !instance.addonManager().addon("prelude", true))
        throw std::runtime_error("Keyboard or Prelude engine missing");
    auto group = manager.currentGroup();
    auto &items = group.inputMethodList();
    const bool missing = std::ranges::none_of(items, [](const auto &item) {
        return item.name() == "prelude";
    });
    if (missing) items.emplace_back("prelude");
    if (firstRun || missing) {
        // Appending our built-in engine must not change a declared default.
        if (firstRun) group.setDefaultInputMethod("prelude");
        manager.setGroup(std::move(group));
        manager.save();
    }
}

// Register the desktop app's ready name only once the frontends it needs
// have actually started. A failed KWin handoff must trigger rollback.
void checkFrontends(Instance &instance, bool needsSocket) {
    auto &addons = instance.addonManager();
    if (!addons.addon("dbusfrontend"))
        throw std::runtime_error("D-Bus input frontend missing");
    if (!needsSocket) return;
    auto *wayland = addons.addon("wayland");
    if (!wayland || !addons.addon("waylandim"))
        throw std::runtime_error("Wayland input frontend missing");
    // The module reports existing connections synchronously on registration.
    bool connected = false;
    auto probe = wayland->call<IWaylandModule::addConnectionCreatedCallback>(
        [&connected](const std::string &, wl_display *display, FocusGroup *) {
            if (display && wl_display_get_error(display) == 0) connected = true;
        });
    if (!connected) throw std::runtime_error("Wayland input connection unavailable");
}
} // namespace

int main() try {
    umask(077);
    std::setlocale(LC_ALL, "");
    const bool needsSocket = std::getenv("WAYLAND_SOCKET") != nullptr;
    const bool firstRun = preparePaths();
    {
        fcitx::dbus::Bus session(fcitx::dbus::BusType::Session);
        if (!session.isOpen()) throw std::runtime_error("No session bus");
        if (!session.serviceOwner("org.fcitx.Fcitx5", 1000000).empty()) {
            std::cerr << "Another input service is active. Switch via desktop settings.\n";
            return 2;
        }
    }
    char name[] = "prelude-service";
    char modules[] = "--disable=clipboard,cloudpinyin";
    char *args[] = {name, modules, nullptr};
    fcitx::Instance instance(2, args);
    setupSignals(instance);
    instance.addonManager().registerDefaultLoader(&preludeFactories());
    instance.initialize();
    if (instance.exiting()) return 1;
    checkFrontends(instance, needsSocket);
    configureProfile(instance, firstRun);
    auto pinyin = instance.watchEvent(EventType::InputContextUpdatePreedit, EventWatcherPhase::Default,
        [&instance](Event &event) {
            auto *ic = static_cast<UpdatePreeditEvent &>(event).inputContext();
            prelude::protectPinyin(ic->inputPanel(), instance.inputMethod(ic));
        });
    auto *module = instance.addonManager().addon("dbus", true);
    auto *bus = module ? module->call<fcitx::IDBusModule::bus>() : nullptr;
    if (!bus || !bus->requestName("org.wenxian.Prelude.Service", fcitx::dbus::RequestNameFlag::None))
        throw std::runtime_error("Cannot register Prelude service");
    instance.setRunning(true);
    const bool success = instance.eventLoop().exec();
    instance.setRunning(false);
    return success ? 0 : 1;
} catch (const std::exception &error) {
    std::cerr << "prelude-service: " << error.what() << '\n';
    return 1;
}
