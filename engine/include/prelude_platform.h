// Platform package integration. IMEs use the read-only loader; only an
// explicit user action in the separate host application may write updates.
#ifndef PRELUDE_PLATFORM_H
#define PRELUDE_PLATFORM_H
#include "prelude.h"
#include "prelude_style.h"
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
// theme, accent, rememberAccent and quiet are exposed.
// Set value to -1 to read. Returns the effective value or -1 for invalid input.
int32_t prelude_option(const char *user, const char *name, int32_t value);
// Zero when no custom keyboard style is selected. Cache the returned value
// with the presentation, not on each painted key or candidate.
PreKeyStyle prelude_keyboard_style(const char *user);

// Pin the validated layout for one presentation. NULL selects built-in keys.
typedef struct PreLayout PreLayout;
typedef struct PreKeySlot {
    const char *id;      // borrowed logical slot, in display order
    uint32_t row;        // increment at row breaks or split gaps
    uint32_t action;     // output index into the original keys
    double weight;       // output, 0 keeps the host width
} PreKeySlot;
PreLayout *prelude_layout_open(const char *user);
void prelude_layout_close(PreLayout *layout);
int32_t prelude_layout_has(const PreLayout *layout, const char *mode);
// Pass 1..256 initialized slots. A zero result leaves every slot unchanged.
int32_t prelude_layout_apply(const PreLayout *layout, const char *mode,
                             PreKeySlot *slots, size_t count);

// A synchronous, read-only snapshot for settings. kind is prediction, layout
// or style. UTF-8 pointers remain valid only during the visitor call.
typedef struct PreExtension {
    const char *key, *title, *format, *digest; // unused strings are empty
    uint32_t version, active;
} PreExtension;
typedef struct PreCatalog {
    int32_t selected;  // zero based, -1 for built-in, empty or unreadable
    uint32_t readable; // distinguishes an empty list from a damaged one
    // Digest of the complete prediction selection (base and all parts) read
    // with these rows. Empty for built-in predictions or a keyboard catalogue.
    char selection_digest[65];
} PreCatalog;
typedef void (*PreCatalogVisit)(void *context, const PreExtension *item);
PreCatalog prelude_catalog(const char *user, const char *kind, const char *preferred,
                           PreCatalogVisit visit, void *context);

// NULL means the operation failed, "" is a successful empty result. Arguments
// are optional. Free non-NULL results exactly once. See docs/desktop.md.
// iOS uses an explicit App Group user directory. layout.* and style.*:
// list, active, check/install (a=absolute file), activate/remove (a=id),
// pause, reset. check validates without installing and returns one row
// id TAB version TAB displayName TAB sha256 LF (after CRLF normalization).
// active returns the selected document or "". Other commands return
// one active(0/1) TAB id TAB version TAB displayName LF row per entry.
// prediction.catalog returns key TAB label TAB format TAB (digest or -) LF.
// prediction.set (a=absolute file, b=key, c=bundled data directory) and
// prediction.unset (a=NULL, b=key, c=bundled data directory) are blocking.
// prediction.verify additionally reads and checks the files off the UI thread.
// prediction.status reads the selection (bundled or a SHA-256 hex digest).
// Run prediction.install (a = absolute path to a prepared directory) and
// prediction.restore off the UI thread. Both return the new selection.
char *prelude_command(const char *user, const char *name, const char *a, const char *b, const char *c);
void prelude_free_text(char *text);
#if !defined(__APPLE__) || TARGET_OS_OSX
// Read-only. Visit exactly once on success. Copy strings during the callback.
// Pass approval unchanged to words.import with the bytes being confirmed.
// The shared importer rechecks the version and content on every write.
typedef struct PreWordPreview {
    uint32_t version, count;
    const char *sample, *digest, *approval;
} PreWordPreview;
typedef void (*PreWordVisit)(void *context, const PreWordPreview *preview);
uint32_t prelude_preview_words(const char *user, const uint8_t *bytes, size_t len,
                               PreWordVisit visit, void *context);

// Desktop pack rows are delivered once, in stable key order. Copy strings
// during the visitor. A failed open returns NULL, discard any partial rows.
// Pass the localized language group label (never used for interest topics).
typedef struct PrePacks PrePacks;
typedef struct PrePack {
    const char *key, *locale, *title, *group, *description, *channel, *state, *version;
    uint64_t local;
    uint32_t remote, count, kib, enabled, available, newer;
} PrePack;
typedef void (*PrePackVisit)(void *context, const PrePack *row);
typedef void (*PreIndexVisit)(void *context, size_t index);
PrePacks *prelude_packs_open(const char *user, const char *family, const char *channel,
                             const char *languageGroup, PrePackVisit visit, void *context);
// Read-only, synchronous. Returns zero-based positions in the same snapshot.
// language: 0 all, 1..9 zh, en, ja, ko, es, fr, de, pt, ru. Empty text
// and group match all. scope: 0 all, 1 installed, 2 with an allowed update.
void prelude_packs_filter(const PrePacks *packs, const char *text, uint32_t language,
                          const char *group, uint32_t scope, PreIndexVisit select, void *context);
void prelude_packs_close(PrePacks *packs);

// Personal settings and dictionary browser. list: phrases, history,
// words or interests. Only interests takes a nonempty installed pack id.
// A NULL index means unreadable. Valid empty lists have a non-NULL index.
// All strings (including sample) are borrowed until entries_close.
typedef struct PreEntries PreEntries;
typedef struct PreEntryList {
    PreEntries *index;
    size_t count, approved, trained;
    uint64_t trained_at;
    uint32_t version;
    const char *sample;
} PreEntryList;
typedef struct PreEntry {
    const char *mode, *code, *text, *note, *label;
    // Opaque selection key for phrases and history. Empty for dictionaries.
    // phrases.save(mode, typed code, text) returns the saved key. Copy it to
    // restore selection after a reload. Never split it or use it to edit.
    const char *record_key;
    uint64_t last;
    uint32_t count, approved;
} PreEntry;
PreEntryList prelude_entries_open(const char *user, const char *list, const char *id);
// Selected positions belong to this snapshot only. Empty mode matches all.
// kind: 0 all, 1 word, 2 phrase, 3 special form. Does not perform file I/O.
void prelude_entries_filter(const PreEntries *items, const char *query, const char *mode,
                            uint32_t kind, PreIndexVisit select, void *context);
// Out-of-range results have NULL strings. For dictionary entries code is
// the reading. For history the translated label describes training state.
PreEntry prelude_entries_at(const PreEntries *items, size_t position);
void prelude_entries_close(PreEntries *items);

// A single read of the desktop settings profile. Keys live for the call.
// Method IDs arrive in display order. Usable IDs match the session menu,
// including its fallback if a previously enabled language disappears.
typedef void (*PreOptionVisit)(void *context, const char *key, int32_t value);
typedef void (*PreMethodVisit)(void *context, int32_t mode, int32_t usable);
int32_t prelude_read_settings(const char *user, void *context, PreOptionVisit option, PreMethodVisit method);
// uiLanguage: zh,en,ja,ko,es,fr,de,pt,ru (0..8), system (9).
int32_t prelude_ui_locale(int32_t setting, const char *system);
// Static interface labels only. Borrowed result may be the supplied key.
// Copy it before invalidating the key. Never free the result.
const char *prelude_ui_label(int32_t locale, const char *key);
// Settings app only. The synchronous reader fetches the supplied absolute
// path from apps.x12w.com over HTTPS. Return the number of bytes written,
// or 0 on error, truncation or excess data. NULL/empty id checks for updates.
typedef size_t (*PreludeReader)(void *ctx, const char *path, uint8_t *bytes, size_t cap);
// current=0 means unreadable. checked=0 for a local-only status read.
typedef struct PreEnglish {
    uint32_t current, available, downloaded, damaged, checked, compatible;
} PreEnglish;
typedef struct PreUpdate {
    uint32_t ok;
    PreEnglish english; // all zero for language and interest packs
} PreUpdate;
PreEnglish prelude_english_status(const char *user);
PreUpdate prelude_sync(const char *user, const char *family, const char *channel,
                       const char *id, PreludeReader reader, void *ctx);
// Same request, legacy text result. Free using prelude_free_text.
char *prelude_download(const char *user, const char *family, const char *channel,
                       const char *id, PreludeReader reader, void *ctx);
// Newline-separated local expression list, or a reading with "reading:<Han>".
char *prelude_assist(const PreludeResources *data, const char *query);
/* Coordinates in screen order (positive Y down), packed as x, y, startsStroke
 * triples. Pass the number of points, not floats. Max 8192. Returns UTF-8
 * "character\treading\n" rows owned by the caller, or NULL on failure.
 * Call on a worker and retain data until it returns. No strokes are stored. */
char *prelude_handwriting(const PreludeResources *data, const float *points, size_t count);
// Same input as prelude_handwriting. Copy both strings before returning.
// Empty reading means unknown. A zero return invalidates all rows.
typedef void (*PreInkVisit)(void *context, const char *text, const char *reading);
uint32_t prelude_ink_candidates(const PreludeResources *data, const float *points, size_t count,
                                PreInkVisit visit, void *context);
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
