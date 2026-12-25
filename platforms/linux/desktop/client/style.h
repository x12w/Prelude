#pragma once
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

    static bool valid(int fd, bool fresh = false) {
        struct stat st{};
        return fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_uid == geteuid() &&
               !(st.st_mode & 0077) && st.st_nlink == 1 &&
               st.st_size == (fresh ? 0 : off_t(sizeof(ClientStyle)));
    }

    bool read() {
        const auto name = path();
        if (name.empty()) return false;
        const int fd = open(name.c_str(), O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
        if (fd < 0) return false;
        const bool ok = valid(fd) && flock(fd, LOCK_SH | LOCK_NB) == -1 && errno == EWOULDBLOCK &&
                        pread(fd, this, sizeof(*this), 0) == sizeof(*this);
        close(fd);
        return ok && version == 1 && enabled == 1;
    }
};
static_assert(sizeof(ClientStyle) == 8);

class StylePublisher {
    int fd_ = -1;
public:
    StylePublisher() = default;
    StylePublisher(const StylePublisher &) = delete;
    StylePublisher &operator=(const StylePublisher &) = delete;
    ~StylePublisher() {
        if (fd_ >= 0) close(fd_);
    }
    void publish(const ClientStyle &style) {
        if (fd_ < 0) {
            const auto name = ClientStyle::path();
            if (name.empty()) return;
            constexpr int flags = O_RDWR | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK;
            int fd = open(name.c_str(), flags | O_CREAT | O_EXCL, 0600);
            const bool fresh = fd >= 0;
            if (!fresh && errno == EEXIST) fd = open(name.c_str(), flags);
            if (fd < 0) return;
            uint8_t version = 0;
            if (!ClientStyle::valid(fd, fresh) || flock(fd, LOCK_EX | LOCK_NB) != 0 ||
                (!fresh && (pread(fd, &version, 1, 0) != 1 || version != style.version))) {
                close(fd);
                return;
            }
            fd_ = fd;
        }
        if (pwrite(fd_, &style, sizeof(style), 0) != sizeof(style)) {
            close(fd_);
            fd_ = -1;
        }
    }
};
} // namespace prelude
