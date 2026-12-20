// Platform package integration. IMEs use the read-only loader; only an
// explicit user action in the separate host application may write updates.
#ifndef PRELUDE_PLATFORM_H
#define PRELUDE_PLATFORM_H
#include "prelude.h"
#include <stddef.h>
#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif
#ifdef __cplusplus
extern "C" {
#endif

// user is a private, absolute directory. NULL resolves to the desktop user's
// data directory, or to bundled-only on iOS without an App Group.
PreludeResources *prelude_load_user(const char *dir, const char *user);
// The three desktop hosts share the same keys. On iOS only touchLook,
// theme, accent, rememberAccent and quiet are exposed. Other commands are desktop-only.
// Set value to -1 to read. Returns the effective value or -1 for invalid input.
int32_t prelude_option(const char *user, const char *name, int32_t value);
#if !defined(__APPLE__) || TARGET_OS_OSX
// uiLanguage: zh,en,ja,ko,es,fr,de,pt,ru (0..8), system (9).
int32_t prelude_ui_locale(int32_t setting, const char *system);
// Static interface labels only. Borrowed result may be the supplied key.
// Copy it before invalidating the key. Never free the result.
const char *prelude_ui_label(int32_t locale, const char *key);
// NULL means the operation failed, "" is a successful empty result. Arguments
// are optional. Free non-NULL results exactly once. See docs/desktop.md.
char *prelude_command(const char *user, const char *name, const char *a, const char *b, const char *c);
// Settings app only. The synchronous reader fetches the supplied absolute
// path from apps.x12w.com over HTTPS. Return the number of bytes written,
// or 0 on error, truncation or excess data. NULL/empty id checks for updates.
typedef size_t (*PreludeReader)(void *ctx, const char *path, uint8_t *bytes, size_t cap);
char *prelude_download(const char *user, const char *family, const char *channel,
                       const char *id, PreludeReader reader, void *ctx);
void prelude_free_text(char *text);
// Newline-separated local expression list, or a reading with "reading:<Han>".
char *prelude_assist(const PreludeResources *data, const char *query);
/* Coordinates in screen order (positive Y down), packed as x, y, startsStroke
 * triples. Pass the number of points, not floats. Max 8192. Returns UTF-8
 * "character\treading\n" rows owned by the caller, or NULL on failure.
 * Call on a worker and retain data until it returns. No strokes are stored. */
char *prelude_handwriting(const PreludeResources *data, const float *points, size_t count);
#endif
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
