#pragma once
#include <fcntl.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>

namespace prelude {
// Never reuse mapped memory until the compositor releases its wl_buffer.
template<class Owner> struct PanelBuffer {
    Owner *owner = nullptr;
    wl_buffer *buffer = nullptr;
    void *pixels = MAP_FAILED;
    size_t bytes = 0;
    int width = 0, height = 0;
    bool busy = false;
    ~PanelBuffer() { reset(); }
    void reset() {
        if (buffer) wl_buffer_destroy(buffer);
        buffer = nullptr;
        if (pixels != MAP_FAILED) munmap(pixels, bytes);
        pixels = MAP_FAILED;
    }
    bool allocate(Owner *window, wl_shm *shm, int w, int h) {
        if (buffer && w == width && h == height) return true;
        if (w <= 0 || h <= 0 || w > 16384 || h > 16384 || size_t(w) * h > 16777216) return false;
        reset();
        owner = window;
        width = w;
        height = h;
        bytes = size_t(w) * h * 4;
        const int fd = memfd_create("prelude-panel", MFD_CLOEXEC | MFD_ALLOW_SEALING);
        if (fd < 0) return false;
        if (ftruncate(fd, bytes) == 0) {
            // Some compositors import wl_shm buffers through udmabuf, which
            // requires a file whose size cannot shrink under the mapping.
            fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL);
            pixels = mmap(nullptr, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        }
        if (pixels != MAP_FAILED) {
            if (auto *pool = wl_shm_create_pool(shm, fd, int(bytes))) {
                buffer = wl_shm_pool_create_buffer(pool, 0, w, h, 4 * w, WL_SHM_FORMAT_ARGB8888);
                wl_shm_pool_destroy(pool);
            }
        }
        close(fd);
        static const wl_buffer_listener listener{released};
        if (buffer) wl_buffer_add_listener(buffer, &listener, this);
        return buffer;
    }
    void present(wl_surface *surface) {
        busy = true;
        wl_surface_attach(surface, buffer, 0, 0);
        wl_surface_damage_buffer(surface, 0, 0, width, height);
        wl_surface_commit(surface);
    }
    static void released(void *data, wl_buffer *) {
        auto &frame = *static_cast<PanelBuffer *>(data);
        frame.owner->released(frame);
    }
};

} // namespace prelude
