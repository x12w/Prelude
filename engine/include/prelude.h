// Prelude native input session. All strings are UTF-8, all indexes zero based.
// Model data is immutable and may be shared. A session is single-threaded
// and belongs to exactly one input context. The default session has no history.
#ifndef PRELUDE_NATIVE_H
#define PRELUDE_NATIVE_H
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct PreludeResources PreludeResources;
typedef struct PreludeSession PreludeSession;
// PRE_ENGLISH stays literal (solitary Shift). Prediction is opt-in.
// PRE_T9 is reserved for PRE_TOUCH sessions. Desktop digits select
// candidates and do not change the active input method.
enum PreludeMode { PRE_PINYIN = 0, PRE_ENGLISH = 1, PRE_WUBI = 2, PRE_T9 = 3, PRE_ENGLISH_PREDICT = 4,
    PRE_JAPANESE, PRE_KOREAN, PRE_SPANISH, PRE_FRENCH, PRE_GERMAN, PRE_PORTUGUESE, PRE_RUSSIAN };
enum PreludeOptions { PRE_TOUCH = 1, PRE_LIGHT = 2, PRE_TRIAL = 4 };
enum PreludePrivacy { PRE_NORMAL = 0, PRE_PRIVATE = 1, PRE_SECURE = 2 };
enum PreludeModifiers { PRE_SHIFT = 1, PRE_CTRL = 2, PRE_ALT = 4, PRE_META = 8, PRE_CAPS = 16 };
// Send printable ASCII (including space) as its actual character. Send
// PRE_TOGGLE only on a solitary Shift release, never for a Shift chord.
enum PreludeKey {
    PRE_BACKSPACE = 256, PRE_DELETE, PRE_RETURN, PRE_ESCAPE, PRE_LEFT, PRE_RIGHT,
    PRE_HOME, PRE_END, PRE_UP, PRE_DOWN, PRE_PAGE_UP, PRE_PAGE_DOWN, PRE_TAB,
    PRE_TOGGLE, PRE_PUNCTUATION, PRE_PREDICT, PRE_SCHEME, PRE_F12,
    PRE_SET_PINYIN, PRE_SET_ENGLISH, PRE_SET_WUBI, PRE_SET_T9, PRE_FINISH,
    PRE_SET_ENGLISH_PREDICT, PRE_CLOSE, PRE_SWITCH_OUT,
    // Shorten predictions for one verified plain Backspace on desktop.
    // The host handles the actual deletion exactly once.
    PRE_ENGLISH_ERASED,
    // The client already deleted the character and confirmed the new suffix,
    // but cannot guarantee another range edit. Offer append-only choices.
    PRE_ENGLISH_ERASED_BY_CLIENT, PRE_NEXT_MODE, PRE_EXPRESSIONS, PRE_F9, PRE_METHODS,
    PRE_SET_MODE = 300 // add a PreludeMode to select a specific enabled layout
};
enum { PRE_PAGE_SIZE = 9 };
typedef struct PreludeView {
    uint64_t revision;
    int32_t mode, punctuation, composing, cursor, total, page, highlighted, count;
    const char *preedit, *commit;
    const char *words[PRE_PAGE_SIZE], *hints[PRE_PAGE_SIZE];
} PreludeView;

// dir must point to a prepared resource directory. NULL on invalid/missing
// resources. Sessions retain their own reference to the data.
PreludeResources *prelude_load(const char *dir);
// Synchronous, local-only. Call on a loader thread and retain data until
// it returns. dir is a prepared prediction directory, NULL reloads the
// bundled one. A successful replacement returns its generation (initially
// 1), zero rejects the entire update. Each active spelling, page and
// pending prediction keeps its original snapshot until commit or cancel.
// No profile, shortcut, English or host setting is replaced.
uint64_t prelude_reload_predictions(const PreludeResources *data, const char *dir);
uint64_t prelude_prediction_generation(const PreludeResources *data);
void prelude_unload(PreludeResources *data);
PreludeSession *prelude_create(const PreludeResources *data, uint32_t options);
void prelude_destroy(PreludeSession *s);
// Notify optional, explicitly enabled personalization of a successfully
// delivered candidate. Never call on failure, loss of focus or replay.
int32_t prelude_acknowledge(PreludeSession *s, uint64_t revision);
typedef struct PreludeAppearance {
    int32_t look, accent, theme, fontSize, vertical, quiet, opaque;
} PreludeAppearance;
// Refresh the local settings before an OS key probe. Does not apply the key.
void prelude_refresh(PreludeSession *s);
PreludeAppearance prelude_appearance(const PreludeSession *s);
int32_t prelude_ui_language(const PreludeSession *s);
int32_t prelude_page_size(const PreludeSession *s);
int32_t prelude_can_context(const PreludeSession *s);
// For a desktop key press, query before requesting any client text.
// START_ENGLISH invalidates an old anchor even if READ is absent.
enum PreludeContext { PRE_CONTEXT_READ = 1, PRE_CONTEXT_START_ENGLISH = 2 };
uint32_t prelude_context_request(const PreludeSession *s, uint32_t key, uint32_t modifiers);

// In-memory trial document. Only PRE_TRIAL accepts these calls. The optional
// boundary function returns the previous grapheme start in UTF-16 units. It
// lives until session destruction and must not call back into the session.
typedef size_t (*PreTrialPrevious)(const char *text, size_t end);
void prelude_trial_boundary(PreludeSession *s, PreTrialPrevious previous);
// Borrow until the next mutation. NULL for a regular session.
const char *prelude_trial_text(const PreludeSession *s);
// Reset cancels composition. Clear also discards the trial document.
void prelude_trial_clear(PreludeSession *s);
// Pass a printable Unicode scalar for fallback insertion, 0 otherwise.
int32_t prelude_trial_key(PreludeSession *s, uint32_t key, uint32_t modifiers, uint32_t literal);
int32_t prelude_trial_choose(PreludeSession *s, uint64_t revision, int32_t index);
// No background polling. On an explicit paste shortcut, check privacy and
// prelude_can_paste before obtaining any text, then present it for selection.
int32_t prelude_can_paste(const PreludeSession *s);
int32_t prelude_clipboard(PreludeSession *s, const char *text);
// Reset cancels composition and drops all context. Privacy changes do likewise.
// PRE_PRIVATE still converts, PRE_SECURE passes every event through.
void prelude_reset(PreludeSession *s);
void prelude_privacy(PreludeSession *s, int32_t privacy);
// Retained for binary compatibility. Desktop predictions require input.
// This setter is inert and the passive-state query always returns 0.
void prelude_auto_next(PreludeSession *s, int32_t enabled);
int32_t prelude_passive(const PreludeSession *s);
// The visible choices are enabled methods, not text. Esc restores the draft.
int32_t prelude_choosing_method(const PreludeSession *s);
// When true, keep view.preedit and its caret in the candidate panel only.
// Do not start an editor composition. Deliver view.commit as usual.
int32_t prelude_panel_preedit(const PreludeSession *s);
// Replace explicit pinyin shortcuts (lowercase key, TAB, single-line phrase).
// Empty TSV clears the table. Returns 0 on invalid input. Never used in private
// fields. A change takes effect on the next composition refresh.
int32_t prelude_set_shortcuts(const PreludeResources *data, const char *rows);
// Call when idle, with at most 64 preceding characters. Ignored in private mode.
void prelude_context(PreludeSession *s, const char *before);
// Touch clients with immediate insertion only. A choice appends a suffix.
// Recheck the document context before choosing and reset on selection changes.
int32_t prelude_english_after(PreludeSession *s, const char *before);
// Opt in to corrections only for a whole ASCII prefix the touch keyboard
// itself inserted. A NULL, stale or partial typed run allows suffixes only.
int32_t prelude_english_after_typed(PreludeSession *s, const char *before, const char *typed);
// Call after prelude_context, before the first literal letter, only when
// the desktop client can verify and replace that word. Expires at a boundary.
void prelude_english_anchor(PreludeSession *s);
// Predictive English emits each literal key immediately. Only an explicit
// choice can request an edit. prefix (optional) borrows the exact typed ASCII.
// PRE_EN_APPEND inserts only the missing suffix and space. PRE_EN_REPLACE
// requires an anchor or a verified touch run, and a fresh match before the caret. Never
// insert the full replacement at a stale position. Without an anchor the
// engine offers suffixes only. Reset on external movement or rejected edits.
enum PreludeEnglishEdit { PRE_EN_IDLE, PRE_EN_TYPING, PRE_EN_APPEND, PRE_EN_REPLACE };
int32_t prelude_english_edit(const PreludeSession *s, const char **prefix);
// Writes 26 A-Z probabilities on success. No output in private/secure fields.
int32_t prelude_english_keys(const PreludeSession *s, float out[26]);
// test is side-effect free. key and choose return 1 on success. Only deliver
// view.commit after that success, once, before showing the next preedit.
// choose rejects stale UI callbacks and out-of-page indexes.
int32_t prelude_test(const PreludeSession *s, uint32_t key, uint32_t modifiers);
int32_t prelude_key(PreludeSession *s, uint32_t key, uint32_t modifiers);
int32_t prelude_choose(PreludeSession *s, uint64_t revision, int32_t index);
#if defined(__linux__) && !defined(__ANDROID__)
// Optional for Linux event loops. Watch the returned fd for readability
// (borrowed, -1 keeps synchronous mode). After an edit, publish preedit
// immediately. While pending, old candidate callbacks are invalid. On fd
// readiness call collect on the input thread and repaint if it returns 1.
// Collection never commits. Remove the watch before unwatch or destroy.
int32_t prelude_watch_predictions(const PreludeResources *data, PreludeSession *s);
void prelude_unwatch_predictions(PreludeSession *s);
int32_t prelude_prediction_pending(const PreludeSession *s);
int32_t prelude_collect_prediction(PreludeSession *s);
#endif
// Borrowed strings are valid until the next mutating call. Do not free them.
// cursor counts Unicode scalars, highlighted and index are page-relative.
int32_t prelude_view(const PreludeSession *s, PreludeView *out);
#ifdef __cplusplus
}
#endif
#endif
