#pragma once
// The text service talks to one of two engines through the same calls. By
// default every application shares PreludeServer.exe and loads no resources.
// Configure with PRELUDE_TSF_SERVICE=OFF to keep the engine in-process.
#include "prelude_platform.h"
#include <string>

#ifdef PRELUDE_TSF_SERVICE
extern "C" {
typedef struct PreludeDesk PreludeDesk;
typedef struct PreludeLook {
    PreludeAppearance appearance;
    PreKeyStyle custom;
    int32_t pageSize, panelPreedit, methods, uiLanguage;
} PreludeLook;
// Implemented in src/local/desk.rs.
PreludeDesk *prelude_desk_open(const wchar_t *home);
void prelude_desk_close(PreludeDesk *);
int32_t prelude_desk_probe(PreludeDesk *, uint32_t key, uint32_t modifiers);
void prelude_desk_reset(PreludeDesk *);
void prelude_desk_privacy(PreludeDesk *, int32_t level);
void prelude_desk_context(PreludeDesk *, const char *before);
void prelude_desk_anchor(PreludeDesk *);
int32_t prelude_desk_key(PreludeDesk *, uint32_t key, uint32_t modifiers);
int32_t prelude_desk_choose(PreludeDesk *, uint64_t revision, int32_t index);
int32_t prelude_desk_clipboard(PreludeDesk *, const char *text);
int32_t prelude_desk_acknowledge(PreludeDesk *, uint64_t revision);
int32_t prelude_desk_view(PreludeDesk *, PreludeView *out);
PreludeLook prelude_desk_look(PreludeDesk *);
uint32_t prelude_desk_allows(PreludeDesk *);
uint32_t prelude_desk_request(PreludeDesk *, uint32_t key, uint32_t modifiers);
int32_t prelude_desk_english(PreludeDesk *, const char **prefix);
int32_t prelude_server_main(void);
}
#endif

namespace prelude::engine {
enum Probe { Lost = -1, Pass = 0, Take = 1 };
#ifdef PRELUDE_TSF_SERVICE
using Session = PreludeDesk;
using Look = PreludeLook;
inline void close(Session *s) { prelude_desk_close(s); }
// Refreshes the settings, too. Never applies the key.
inline int probe(Session *s, unsigned key, unsigned mods, bool) { return prelude_desk_probe(s, key, mods); }
inline void reset(Session *s) { prelude_desk_reset(s); }
inline void privacy(Session *s, int level) { prelude_desk_privacy(s, level); }
inline void context(Session *s, const char *before) { prelude_desk_context(s, before); }
inline void anchor(Session *s) { prelude_desk_anchor(s); }
inline bool key(Session *s, unsigned code, unsigned mods) { return prelude_desk_key(s, code, mods); }
inline bool choose(Session *s, uint64_t revision, int index) { return prelude_desk_choose(s, revision, index); }
inline bool clipboard(Session *s, const char *text) { return prelude_desk_clipboard(s, text); }
inline void acknowledge(Session *s, uint64_t revision) { prelude_desk_acknowledge(s, revision); }
inline bool view(Session *s, PreludeView *out) { return prelude_desk_view(s, out); }
inline Look look(Session *s) { return prelude_desk_look(s); }
inline bool canContext(Session *s) { return prelude_desk_allows(s) & 1; }
inline bool canPaste(Session *s) { return prelude_desk_allows(s) & 2; }
inline unsigned request(Session *s, unsigned key, unsigned mods) { return prelude_desk_request(s, key, mods); }
inline int english(Session *s, const char **prefix) { return prelude_desk_english(s, prefix); }
#else
using Session = PreludeSession;
struct Look {
    PreludeAppearance appearance;
    PreKeyStyle custom;
    int pageSize, panelPreedit, methods, uiLanguage;
};
inline void close(Session *s) { prelude_destroy(s); }
inline int probe(Session *s, unsigned key, unsigned mods, bool refresh) {
    if (refresh) prelude_refresh(s);
    return prelude_test(s, key, mods);
}
inline void reset(Session *s) { prelude_reset(s); }
inline void privacy(Session *s, int level) { prelude_privacy(s, level); }
inline void context(Session *s, const char *before) { prelude_context(s, before); }
inline void anchor(Session *s) { prelude_english_anchor(s); }
inline bool key(Session *s, unsigned code, unsigned mods) { return prelude_key(s, code, mods); }
inline bool choose(Session *s, uint64_t revision, int index) { return prelude_choose(s, revision, index); }
inline bool clipboard(Session *s, const char *text) { return prelude_clipboard(s, text); }
inline void acknowledge(Session *s, uint64_t revision) { prelude_acknowledge(s, revision); }
inline bool view(Session *s, PreludeView *out) { return prelude_view(s, out); }
inline Look look(Session *s) {
    return {prelude_appearance(s), prelude_keyboard_style(nullptr), prelude_page_size(s),
            prelude_panel_preedit(s), prelude_choosing_method(s), prelude_ui_language(s)};
}
inline bool canContext(Session *s) { return prelude_can_context(s); }
inline bool canPaste(Session *s) { return prelude_can_paste(s); }
inline unsigned request(Session *s, unsigned key, unsigned mods) { return prelude_context_request(s, key, mods); }
inline int english(Session *s, const char **prefix) { return prelude_english_edit(s, prefix); }
#endif
} // namespace prelude::engine
