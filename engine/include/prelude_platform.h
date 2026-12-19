// Platform package integration. IMEs use the read-only loader; only an
// explicit user action in the separate host application may write updates.
#ifndef PRELUDE_PLATFORM_H
#define PRELUDE_PLATFORM_H
#include "prelude.h"
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif

// user is a private, absolute directory. NULL resolves to the desktop user's
// data directory, or to bundled-only on iOS without an App Group.
PreludeResources *prelude_load_user(const char *dir, const char *user);
// Changes take effect at the next explicit switch or PRE_CLOSE. Resets for
// lost focus, secure fields and stale connections always cancel input.
enum PreludeBoundary { PRE_ON_SWITCH, PRE_ON_CLOSE };
enum PreludeExitAction { PRE_FIRST, PRE_RAW, PRE_DISCARD };
// Pass -1 to read. Returns the selected action, or -1 on failure.
int32_t prelude_composition_action(const char *user, int32_t event, int32_t choice);
// Undo the last provisional selection before deleting raw keys. Default on.
// Pass -1 to read, 0 to disable or 1 to enable. Returns -1 on error.
int32_t prelude_undo_pick(const char *user, int32_t enabled);
enum PreludeEnglishOperation {
    PRE_EN_STATUS, PRE_EN_CHECK, PRE_EN_INSTALL, PRE_EN_RESTORE
};
typedef struct PreludeEnglishInfo {
    uint32_t current, available, size, compatible, damaged;
    char sha[65];
} PreludeEnglishInfo;

// Blocking local verification. No HTTP or user text. manifest and archive
// are borrowed only for this call. Returns 1 and fills out on success.
int32_t prelude_english_update(const char *user, uint32_t action, uint32_t beta,
    const uint8_t *manifest, size_t length, const uint8_t *archive, size_t size,
    PreludeEnglishInfo *out);
#ifdef __cplusplus
}
#endif
#endif
