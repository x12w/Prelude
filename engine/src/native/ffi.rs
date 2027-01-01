//! C adapter for engine/include/prelude.h. Opaque handles must originate here.
//! The older query/select ABI in crate::ffi is unchanged.
use super::{
    editor::{Previous, Trial},
    PredictionRuntime, Privacy, Session, PAGE,
};
use std::{
    ffi::{c_char, CStr, CString},
    panic::{catch_unwind, AssertUnwindSafe},
    path::Path,
    ptr,
};

pub use super::Shared;

pub struct Handle {
    session: Session,
    trial: Option<Box<Trial>>,
    preedit: CString,
    commit: CString,
    english_prefix: CString,
    page: Vec<(CString, CString)>,
}

#[repr(C)]
pub struct View {
    pub revision: u64,
    pub mode: i32,
    pub punctuation: i32,
    pub composing: i32,
    pub cursor: i32,
    pub total: i32,
    pub page: i32,
    pub highlighted: i32,
    pub count: i32,
    pub preedit: *const c_char,
    pub commit: *const c_char,
    pub words: [*const c_char; PAGE],
    pub hints: [*const c_char; PAGE],
}

impl Handle {
    fn trial_event(&mut self, f: impl FnOnce(&mut Trial, &mut Session) -> bool) -> i32 {
        let Some(mut trial) = self.trial.take() else {
            return 0;
        };
        let result = self.update(|session| f(&mut trial, session));
        self.trial = Some(trial);
        result
    }

    fn update(&mut self, f: impl FnOnce(&mut Session) -> bool) -> i32 {
        let last = self.session.revision;
        let panel = self.session.panel_preedit();
        let result = catch_unwind(AssertUnwindSafe(|| {
            let handled = f(&mut self.session);
            if self.session.revision != last || panel != self.session.panel_preedit() {
                self.preedit = CString::new(self.session.preedit()).unwrap();
            }
            if self.session.revision != last {
                self.commit = CString::new(self.session.commit.as_bytes()).unwrap();
                self.english_prefix = CString::new(self.session.english_edit().1).unwrap();
                self.page = self
                    .session
                    .page()
                    .iter()
                    .map(|c| {
                        (
                            CString::new(c.text.as_bytes()).unwrap(),
                            CString::new(c.hint.as_bytes()).unwrap(),
                        )
                    })
                    .collect();
            }
            handled as i32
        }));
        result.unwrap_or_else(|_| {
            // Never unwind into a host process. Drop composition so that a
            // failed event cannot be re-used by a later candidate callback.
            self.session.reset();
            self.preedit = CString::default();
            self.commit = CString::default();
            self.english_prefix = CString::default();
            self.page.clear();
            0
        })
    }
}

/// # Safety
/// dir is NULL or points to a NUL-terminated UTF-8 directory path.
#[no_mangle]
pub unsafe extern "C" fn prelude_load(dir: *const c_char) -> *mut Shared {
    if dir.is_null() {
        return ptr::null_mut();
    }
    let Ok(path) = CStr::from_ptr(dir).to_str() else {
        return ptr::null_mut();
    };
    if path.is_empty() {
        return ptr::null_mut();
    }
    match catch_unwind(|| PredictionRuntime::load(Path::new(path))) {
        Ok(Ok(data)) => Box::into_raw(Box::new(Shared::new(data))),
        _ => ptr::null_mut(),
    }
}

/// # Safety
/// The caller retains data throughout the call. dir must be null or a
/// NUL-terminated UTF-8 path to an immutable prepared directory.
#[no_mangle]
pub unsafe extern "C" fn prelude_reload_predictions(
    data: *const Shared,
    dir: *const c_char,
) -> u64 {
    let Some(data) = data.as_ref() else { return 0 };
    catch_unwind(AssertUnwindSafe(|| {
        let source = if dir.is_null() {
            None
        } else {
            let path = CStr::from_ptr(dir).to_str().ok()?;
            if path.is_empty() {
                return None;
            }
            Some(Path::new(path))
        };
        data.predictions().reload(source).ok()
    }))
    .ok()
    .flatten()
    .unwrap_or(0)
}

/// # Safety
/// data is NULL or a live handle returned by prelude_load.
#[no_mangle]
pub unsafe extern "C" fn prelude_prediction_generation(data: *const Shared) -> u64 {
    data.as_ref().map_or(0, |d| d.predictions().snapshot().0)
}

/// # Safety
/// data is NULL or a live handle returned by prelude_load. Release exactly once.
#[no_mangle]
pub unsafe extern "C" fn prelude_unload(data: *mut Shared) {
    if !data.is_null() {
        drop(Box::from_raw(data));
    }
}

/// # Safety
/// data is NULL or a live resource handle. The returned session owns a reference.
#[no_mangle]
pub unsafe extern "C" fn prelude_create(data: *const Shared, options: u32) -> *mut Handle {
    let Some(data) = data.as_ref() else {
        return ptr::null_mut();
    };
    let mut session = data.session(options & 1 != 0, options & 2 != 0);
    if options & 4 != 0 {
        session.as_trial();
    }
    Box::into_raw(Box::new(Handle {
        session,
        trial: (options & 4 != 0).then(Box::default),
        preedit: CString::default(),
        commit: CString::default(),
        english_prefix: CString::default(),
        page: Vec::new(),
    }))
}

/// # Safety
/// s is NULL or an exclusively owned session. A desktop adapter must
/// validate the replacement in the original client before delivering it.
#[no_mangle]
pub unsafe extern "C" fn prelude_english_anchor(s: *mut Handle) {
    if let Some(h) = s.as_mut() {
        h.session.english_anchor();
    }
}

/// # Safety
/// s must be NULL or a live handle. prefix is NULL or a writable pointer.
/// The returned bytes are borrowed until the next mutation, like View.
#[no_mangle]
pub unsafe extern "C" fn prelude_english_edit(s: *const Handle, prefix: *mut *const c_char) -> i32 {
    if !prefix.is_null() {
        *prefix = s
            .as_ref()
            .map_or(std::ptr::null(), |h| h.english_prefix.as_ptr());
    }
    s.as_ref().map_or(0, |h| h.session.english_edit().0)
}

/// # Safety
/// s is NULL or a live session from prelude_create. Release exactly once.
#[no_mangle]
pub unsafe extern "C" fn prelude_destroy(s: *mut Handle) {
    if !s.is_null() {
        drop(Box::from_raw(s));
    }
}

/// # Safety
/// data is NULL or a live resource handle. rows is a NUL-terminated UTF-8 TSV.
#[no_mangle]
pub unsafe extern "C" fn prelude_set_shortcuts(data: *const Shared, rows: *const c_char) -> i32 {
    let Some(data) = data.as_ref() else { return 0 };
    if rows.is_null() {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        CStr::from_ptr(rows)
            .to_str()
            .is_ok_and(|s| data.predictions().services.set_shortcuts(s)) as i32
    }))
    .unwrap_or(0)
}

/// # Safety
/// s is NULL or an exclusively owned live session.
#[no_mangle]
pub unsafe extern "C" fn prelude_auto_next(_s: *mut Handle, _enabled: i32) {
    // ABI compatibility for older desktop frontends. Do not mutate the
    // session or invalidate a live selection when they reapply preferences.
}

/// # Safety
/// s is NULL or a live session.
#[no_mangle]
pub unsafe extern "C" fn prelude_passive(_s: *const Handle) -> i32 {
    0
}

/// # Safety
/// s is NULL or a live session.
#[no_mangle]
pub unsafe extern "C" fn prelude_choosing_method(s: *const Handle) -> i32 {
    s.as_ref().is_some_and(|h| h.session.in_methods()) as i32
}

/// # Safety
/// s is NULL or a live session. This is a presentation policy, not a commit.
#[no_mangle]
pub unsafe extern "C" fn prelude_panel_preedit(s: *const Handle) -> i32 {
    s.as_ref().is_some_and(|h| h.session.panel_preedit()) as i32
}

/// # Safety
/// s is NULL or an exclusively owned live session.
#[no_mangle]
pub unsafe extern "C" fn prelude_reset(s: *mut Handle) {
    if let Some(h) = s.as_mut() {
        h.update(|s| {
            s.reset();
            true
        });
    }
}

/// # Safety
/// s is NULL or an exclusively owned session. Confirm only a successful
/// client edit from the matching revision.
#[no_mangle]
pub unsafe extern "C" fn prelude_acknowledge(s: *mut Handle, revision: u64) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        s.as_mut().is_some_and(|h| h.session.acknowledge(revision)) as i32
    }))
    .unwrap_or(0)
}

/// # Safety
/// s is NULL or an exclusively owned live session.
#[no_mangle]
pub unsafe extern "C" fn prelude_privacy(s: *mut Handle, privacy: i32) {
    if let Some(h) = s.as_mut() {
        h.update(|s| {
            s.set_privacy(match privacy {
                0 => Privacy::Normal,
                1 => Privacy::Private,
                _ => Privacy::Secure,
            });
            true
        });
    }
}

/// # Safety
/// s is NULL or exclusively owned. before is NULL or a NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn prelude_context(s: *mut Handle, before: *const c_char) {
    if let Some(h) = s.as_mut() {
        let text = if before.is_null() {
            ""
        } else {
            CStr::from_ptr(before).to_str().unwrap_or_default()
        };
        h.update(|s| {
            s.set_context(text);
            true
        });
    }
}

/// # Safety
/// s is NULL or an exclusively owned live session. before is a UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn prelude_english_after(s: *mut Handle, before: *const c_char) -> i32 {
    prelude_english_after_typed(s, before, std::ptr::null())
}

/// # Safety
/// As for prelude_english_after. typed is NULL or a NUL-terminated UTF-8
/// string of letters verified by the same client immediately before the caret.
#[no_mangle]
pub unsafe extern "C" fn prelude_english_after_typed(
    s: *mut Handle,
    before: *const c_char,
    typed: *const c_char,
) -> i32 {
    let Some(h) = s.as_mut() else {
        return 0;
    };
    if before.is_null() {
        return 0;
    }
    let text = CStr::from_ptr(before).to_str().unwrap_or_default();
    if typed.is_null() {
        return h.update(|session| session.english_after(text));
    }
    let typed = CStr::from_ptr(typed).to_str().unwrap_or_default();
    h.update(|session| session.english_after_typed(text, typed))
}

/// # Safety
/// s is NULL or a live session with no concurrent mutation. out is a buffer
/// of at least 26 floats. No probabilities are returned in private fields.
#[no_mangle]
pub unsafe extern "C" fn prelude_english_keys(s: *const Handle, out: *mut f32) -> i32 {
    if out.is_null() {
        return 0;
    }
    let Some(h) = s.as_ref() else {
        return 0;
    };
    if let Ok(Some(p)) = catch_unwind(AssertUnwindSafe(|| h.session.english_keys())) {
        ptr::copy_nonoverlapping(p.as_ptr(), out, 26);
        1
    } else {
        0
    }
}

/// # Safety
/// s is NULL or a live session with no concurrent mutation.
#[no_mangle]
pub unsafe extern "C" fn prelude_test(s: *const Handle, key: u32, mods: u32) -> i32 {
    s.as_ref().is_some_and(|h| h.session.test(key, mods)) as i32
}

/// # Safety
/// s must be a live session or NULL. Returns the PRE_CONTEXT_* flags.
#[no_mangle]
pub unsafe extern "C" fn prelude_context_request(s: *const Handle, key: u32, mods: u32) -> u32 {
    s.as_ref()
        .map_or(0, |h| h.session.context_request(key, mods))
}

/// # Safety
/// s must be NULL or exclusively owned. previous must be safe to use until
/// session destruction. It borrows the text and must not re-enter the session.
#[no_mangle]
pub unsafe extern "C" fn prelude_trial_boundary(s: *mut Handle, previous: Option<Previous>) {
    if let Some(trial) = s.as_mut().and_then(|h| h.trial.as_mut()) {
        trial.previous = previous;
    }
}

/// # Safety
/// s must be a live session or NULL. The returned text is borrowed until the
/// next mutation. A regular session never records or exposes a document.
#[no_mangle]
pub unsafe extern "C" fn prelude_trial_text(s: *const Handle) -> *const c_char {
    s.as_ref()
        .and_then(|h| h.trial.as_ref())
        .map_or(ptr::null(), |t| t.c_str())
}

/// # Safety
/// s must be NULL or an exclusively owned session.
#[no_mangle]
pub unsafe extern "C" fn prelude_trial_clear(s: *mut Handle) {
    if let Some(h) = s.as_mut() {
        h.trial_event(|t, s| {
            t.clear(s);
            true
        });
    }
}

/// # Safety
/// s must be NULL or an exclusively owned session. literal is the Unicode
/// scalar to insert for unhandled printable keys, or 0 for no fallback.
#[no_mangle]
pub unsafe extern "C" fn prelude_trial_key(
    s: *mut Handle,
    key: u32,
    mods: u32,
    literal: u32,
) -> i32 {
    s.as_mut()
        .map_or(0, |h| h.trial_event(|t, s| t.key(s, key, mods, literal)))
}

/// # Safety
/// s must be NULL or an exclusively owned session.
#[no_mangle]
pub unsafe extern "C" fn prelude_trial_choose(s: *mut Handle, revision: u64, index: i32) -> i32 {
    s.as_mut()
        .map_or(0, |h| h.trial_event(|t, s| t.choose(s, revision, index)))
}

/// # Safety
/// s is NULL or an exclusively owned live session.
#[no_mangle]
pub unsafe extern "C" fn prelude_key(s: *mut Handle, key: u32, mods: u32) -> i32 {
    s.as_mut().map_or(0, |h| h.update(|s| s.key(key, mods)))
}

/// # Safety
/// data and s must be live handles or NULL. Observe the borrowed fd on
/// the session's owner thread only. Failure keeps synchronous operation.
#[cfg(target_os = "linux")]
#[no_mangle]
pub unsafe extern "C" fn prelude_watch_predictions(data: *const Shared, s: *mut Handle) -> i32 {
    let (Some(data), Some(h)) = (data.as_ref(), s.as_mut()) else {
        return -1;
    };
    let Some(worker) = data.worker() else {
        return -1;
    };
    h.session.watch_predictions(worker.clone())
}

/// # Safety
/// Remove the event source before calling this on an idle or reset session.
#[cfg(target_os = "linux")]
#[no_mangle]
pub unsafe extern "C" fn prelude_unwatch_predictions(s: *mut Handle) {
    if let Some(h) = s.as_mut() {
        h.session.unwatch_predictions();
    }
}

/// # Safety
/// s must be NULL or a live handle.
#[cfg(target_os = "linux")]
#[no_mangle]
pub unsafe extern "C" fn prelude_prediction_pending(s: *const Handle) -> i32 {
    s.as_ref().is_some_and(|h| h.session.pending()) as i32
}

/// # Safety
/// s must be NULL or an exclusively owned session. Never replay a commit
/// from a prediction notification.
#[cfg(target_os = "linux")]
#[no_mangle]
pub unsafe extern "C" fn prelude_collect_prediction(s: *mut Handle) -> i32 {
    s.as_mut().map_or(0, |h| {
        h.update(|s| {
            let revision = s.revision;
            if s.pending() {
                s.sync();
            }
            s.collect(false) || revision != s.revision
        })
    })
}

/// # Safety
/// s is NULL or an exclusively owned live session.
#[no_mangle]
pub unsafe extern "C" fn prelude_choose(s: *mut Handle, revision: u64, index: i32) -> i32 {
    s.as_mut()
        .map_or(0, |h| h.update(|s| s.choose(revision, index as usize)))
}

/// # Safety
/// out is NULL or a writable View. s must be a live session or NULL.
/// Pointers in the result are borrowed until the next mutation or destruction.
#[no_mangle]
pub unsafe extern "C" fn prelude_view(s: *const Handle, out: *mut View) -> i32 {
    if out.is_null() {
        return 0;
    }
    let Some(h) = s.as_ref() else {
        return 0;
    };
    let sess = &h.session;
    let state = sess.snapshot();
    let mut v = View {
        revision: state.revision,
        mode: state.mode as i32,
        punctuation: state.punctuation as i32,
        composing: state.composing as i32,
        cursor: state.caret as i32,
        total: state.total as i32,
        page: state.page as i32,
        highlighted: state.highlighted as i32,
        count: h.page.len() as i32,
        preedit: h.preedit.as_ptr(),
        commit: h.commit.as_ptr(),
        words: [ptr::null(); PAGE],
        hints: [ptr::null(); PAGE],
    };
    for (i, (word, hint)) in h.page.iter().enumerate() {
        v.words[i] = word.as_ptr();
        v.hints[i] = hint.as_ptr();
    }
    out.write(v);
    1
}

/// # Safety
/// s must be NULL or a live handle. Refresh privacy before querying.
#[no_mangle]
pub unsafe extern "C" fn prelude_can_context(s: *const Handle) -> i32 {
    s.as_ref().is_some_and(|h| h.session.can_context()) as i32
}
/// # Safety
/// s must be NULL or a live handle.
#[no_mangle]
pub unsafe extern "C" fn prelude_page_size(s: *const Handle) -> i32 {
    s.as_ref().map_or(PAGE, |h| h.session.page_size()) as i32
}
/// # Safety
/// s must be NULL or a live handle. Query before touching the clipboard.
#[no_mangle]
pub unsafe extern "C" fn prelude_can_paste(s: *const Handle) -> i32 {
    s.as_ref().is_some_and(|h| h.session.clipboard_enabled()) as i32
}
/// # Safety
/// s must be NULL or a live handle and text a UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn prelude_clipboard(s: *mut Handle, text: *const c_char) -> i32 {
    let Some(h) = s.as_mut() else { return 0 };
    if text.is_null() {
        return 0;
    }
    h.update(|s| CStr::from_ptr(text).to_str().is_ok_and(|v| s.clipboard(v)))
}

/// # Safety
/// s must be NULL or a live handle. This never commits text.
#[no_mangle]
pub unsafe extern "C" fn prelude_refresh(s: *mut Handle) {
    if let Some(h) = s.as_mut() {
        h.update(|s| {
            s.sync();
            true
        });
    }
}
/// # Safety
/// s must be NULL or a live handle. Refresh before reading.
#[no_mangle]
pub unsafe extern "C" fn prelude_appearance(s: *const Handle) -> super::desktop::Appearance {
    s.as_ref()
        .map(|h| h.session.appearance())
        .unwrap_or_default()
}

/// # Safety
/// s must be NULL or a live handle. Refresh before reading.
#[no_mangle]
pub unsafe extern "C" fn prelude_ui_language(s: *const Handle) -> i32 {
    s.as_ref().map_or(0, |h| h.session.ui_language())
}
