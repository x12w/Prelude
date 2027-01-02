#pragma once
#include <cstdint>

// The private socket advertises the protocols actually bound by this process.
namespace prelude::global {
enum Frontend : uint8_t { Local = 1, InputV1 = 2, InputV2 = 4, Xim = 8, Gnome = 16 };

// Protocols a sandbox can use without access to the private client socket.
constexpr bool nativeWayland(uint8_t flags) { return flags & (InputV1 | InputV2 | Gnome); }

// Human-facing diagnostics only. Never load preferences in a key event or probe.
void serviceError(const char *message, const char *detail = nullptr);

extern "C" {
int32_t prelude_global_language();
struct Running;
Running *prelude_global_start(bool managed, bool dark);
void prelude_global_publish(Running *, uint8_t frontends, bool dark);
int prelude_global_control(const Running *);
int prelude_global_engine(const Running *);
bool prelude_global_stopping(const Running *);
bool prelude_global_request_stop();
void prelude_global_stop(Running *);
uint8_t prelude_global_probe();
}
} // namespace prelude::global
