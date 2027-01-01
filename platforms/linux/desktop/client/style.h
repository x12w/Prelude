#pragma once
#include "prelude_style.h"
#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <fcntl.h>
#include <string>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

namespace prelude {
// Only appearance crosses this boundary. Never share the user's config,
// shortcuts, input, candidate strings, or even the current input method.
// flock is tied to the service's open descriptor. A crash leaves no active
// theme, so launching an ordinary Fcitx session uses its original renderer.
struct ClientStyle {
    uint8_t version = 1, style = 0, accent = 0, fontSize = 13;
    uint8_t dark = 0, vertical = 0, quiet = 0, enabled = 0;

    static std::string path() {
        const char *runtime = std::getenv("XDG_RUNTIME_DIR");
        return runtime && *runtime == '/' ? std::string(runtime) + "/prelude-panel-v1" : "";
    }
};
static_assert(sizeof(ClientStyle) == 8);

// Optional second lease. Old clients can still use the original 8-byte
// record. No extra palette file needs to be created for built-in styles.
struct ClientPalette {
    uint8_t version = 1, reserved[3]{};
    PreKeyStyle style{};
    static std::string path() {
        auto base = ClientStyle::path();
        return base.empty() ? base : base + "-palette";
    }
    bool valid() const {
        for (auto rgb : style.light) if (rgb > 0xffffff) return false;
        for (auto rgb : style.dark) if (rgb > 0xffffff) return false;
        return style.enabled == 1 && style.radius <= 24 && style.border <= 2;
    }
};
static_assert(sizeof(ClientPalette) == 64);

template<class Payload>
class StyleChannel {
    int fd_ = -1;
public:
    static bool valid(int fd, bool fresh = false) {
        struct stat st{};
        return fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_uid == geteuid() &&
               !(st.st_mode & 0077) && st.st_nlink == 1 &&
               st.st_size == (fresh ? 0 : off_t(sizeof(Payload)));
    }

    static bool read(Payload &value) {
        const auto name = Payload::path();
        if (name.empty()) return false;
        const int fd = open(name.c_str(), O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
        if (fd < 0) return false;
        const bool ok = valid(fd) && flock(fd, LOCK_SH | LOCK_NB) == -1 && errno == EWOULDBLOCK &&
                        pread(fd, &value, sizeof(value), 0) == sizeof(value);
        close(fd);
        return ok && value.version == 1;
    }
    StyleChannel() = default;
    StyleChannel(const StyleChannel &) = delete;
    StyleChannel &operator=(const StyleChannel &) = delete;
    ~StyleChannel() { closeChannel(); }
    void closeChannel() {
        if (fd_ >= 0) close(fd_);
        fd_ = -1;
    }
    bool publish(const Payload &style) {
        const auto name = Payload::path();
        if (name.empty()) return false;
        // The runtime directory can be cleaned up while a service is
        // still alive. Never keep updating an unlinked or renamed file.
        if (fd_ >= 0) {
            struct stat held{}, current{};
            if (fstat(fd_, &held) || lstat(name.c_str(), &current) ||
                held.st_dev != current.st_dev || held.st_ino != current.st_ino ||
                !valid(fd_)) closeChannel();
        }
        if (fd_ < 0) {
            constexpr int flags = O_RDWR | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK;
            int fd = open(name.c_str(), flags | O_CREAT | O_EXCL, 0600);
            if (fd < 0 && errno == EEXIST) fd = open(name.c_str(), flags);
            if (fd < 0) return false;
            uint8_t version = 0;
            // A crash between creation and the first write leaves an empty
            // private file. Only recover that case, never an unknown version.
            if (flock(fd, LOCK_EX | LOCK_NB) != 0 ||
                (!valid(fd, true) && (!valid(fd) || pread(fd, &version, 1, 0) != 1 ||
                                      version != style.version))) {
                close(fd);
                return false;
            }
            fd_ = fd;
        }
        if (pwrite(fd_, &style, sizeof(style), 0) != sizeof(style)) {
            closeChannel();
            return false;
        }
        return true;
    }
};

inline bool readStyle(ClientStyle &base, PreKeyStyle &custom) {
    if (!StyleChannel<ClientStyle>::read(base) || base.enabled != 1) return false;
    ClientPalette palette;
    custom = StyleChannel<ClientPalette>::read(palette) && palette.valid() ? palette.style : PreKeyStyle{};
    return true;
}

class StylePublisher {
    StyleChannel<ClientStyle> base_;
    StyleChannel<ClientPalette> palette_;
public:
    void publish(const ClientStyle &style, const PreKeyStyle &custom = {}) {
        if (base_.publish(style) && style.enabled && custom.enabled)
            palette_.publish({1, {}, custom});
        else
            palette_.closeChannel();
    }
};
} // namespace prelude
