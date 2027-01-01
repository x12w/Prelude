//! Private C boundary for the Windows text service. The calls mirror the
//! in-process session of prelude.h, so the same frontend can use either. The
//! library never loads resources, and never passes a password to the service.
use super::{
    pipe::{self, Remote},
    protocol::{Desktop, Frame, CONTEXT_CHARS},
    Host,
};
use crate::keyboard::Style;
use serde_json::{json, Value};
use shurufa_engine::native::{desktop::Appearance, ffi::View, key, Mode, PAGE};
use std::{
    ffi::{c_char, CStr, CString, OsString},
    io,
    os::windows::ffi::OsStringExt,
    panic::{catch_unwind, AssertUnwindSafe},
    path::PathBuf,
    ptr,
    sync::Mutex,
    time::{Duration, Instant},
};

/// Bounds a stalled service, not a latency goal. Usual replies take well
/// under a millisecond, a long sentence on a slow machine takes longer.
const TIMEOUT: Duration = Duration::from_millis(500);
/// After a stall, let applications type without waiting again for a while.
const PAUSE: Duration = Duration::from_secs(2);

/// Owns everything that the C++ caller borrows between two calls.
struct State {
    frame: Frame,
    mode: Mode,
    desktop: Desktop,
    preedit: CString,
    commit: CString,
    prefix: CString,
    page: Vec<(CString, CString)>,
}

impl State {
    fn new(frame: Frame, desktop: Desktop) -> Option<Self> {
        let text = |s: &str| CString::new(s).ok();
        Some(Self {
            mode: Mode::from_code(&frame.mode)?,
            preedit: text(&frame.preedit)?,
            commit: text(&frame.commit)?,
            prefix: text(&desktop.prefix)?,
            page: frame
                .candidates
                .iter()
                .map(|c| Some((text(&c.text)?, text(&c.hint)?)))
                .collect::<Option<_>>()?,
            frame,
            desktop,
        })
    }

    fn drafting(&self) -> bool {
        self.frame.composing || self.frame.methods || !self.page.is_empty()
    }
}

pub struct Desk {
    home: PathBuf,
    remote: Option<Remote>,
    state: Option<State>,
    level: i32,
    /// Survives a restart of the service.
    mode: Option<Mode>,
    /// Something to reset since the last reset.
    used: bool,
    quiet: Option<Instant>,
    /// The key that the current state answers a probe for.
    probed: Option<(u32, u32)>,
}

/// Everything about presentation that is not part of a view.
#[repr(C)]
pub struct Look {
    appearance: Appearance,
    custom: Style,
    page_size: i32,
    panel_preedit: i32,
    methods: i32,
    ui_language: i32,
}

/// Several threads of one application may start using input together.
static WOKEN: Mutex<Option<Instant>> = Mutex::new(None);

impl Desk {
    fn wake(&self) {
        let mut last = WOKEN.lock().unwrap_or_else(|e| e.into_inner());
        if last.is_none_or(|t| t.elapsed() > Duration::from_secs(3)) {
            *last = Some(Instant::now());
            let _ = pipe::wake(&self.home);
        }
    }

    fn connect(&mut self) -> Option<()> {
        if self.remote.is_some() {
            return Some(());
        }
        if self.quiet.is_some_and(|t| t.elapsed() < PAUSE) {
            return None;
        }
        self.quiet = None;
        match pipe::desktop(&self.home, TIMEOUT) {
            Ok(remote) => self.remote = Some(remote),
            Err(e) => {
                if e.kind() == io::ErrorKind::NotFound {
                    self.wake();
                } else {
                    self.quiet = Some(Instant::now());
                }
                return None;
            }
        }
        // A new editor starts private. Follow the level of this field.
        self.set_level(self.level)?;
        let mode = self.mode;
        if let Some(mode) = mode.filter(|&m| self.state.as_ref().is_some_and(|s| s.mode != m)) {
            let code = key::SET_MODE + mode as u32;
            // Declined if the method has been disabled in the meantime.
            self.ask(json!({"op": "key", "key": code}))?;
        }
        self.used = false;
        Some(())
    }

    fn set_level(&mut self, level: i32) -> Option<()> {
        let name = if level == 0 { "profile" } else { "private" };
        self.level = level;
        self.ask(json!({"op": "privacy", "level": name}))
            .map(|_| ())
    }

    /// Send one request on an open connection and keep the reply. A failure
    /// drops the connection and the draft, never repeats the request.
    fn ask(&mut self, op: Value) -> Option<bool> {
        self.probed = None;
        let result = self.remote.as_ref()?.ask(op).and_then(|(frame, desktop)| {
            State::new(frame, desktop).ok_or_else(|| io::ErrorKind::InvalidData.into())
        });
        match result {
            Ok(state) => {
                let handled = state.frame.handled;
                self.mode = Some(state.mode);
                self.state = Some(state);
                Some(handled)
            }
            Err(e) => {
                self.lose(&e);
                None
            }
        }
    }

    fn lose(&mut self, error: &io::Error) {
        self.remote = None;
        self.state = None;
        self.used = false;
        if error.kind() == io::ErrorKind::TimedOut {
            self.quiet = Some(Instant::now());
        }
    }

    /// -1 if a draft was lost with the connection.
    fn probe(&mut self, key: u32, mods: u32) -> i32 {
        let drafting = self.state.as_ref().is_some_and(State::drafting);
        let op = || json!({"op": "probe", "key": key, "mods": mods});
        if self.remote.is_some() {
            if let Some(handled) = self.ask(op()) {
                self.probed = Some((key, mods));
                return handled.into();
            }
        }
        if drafting {
            self.state = None;
            return -1;
        }
        // Asking about a key changes nothing, so it can be repeated after an
        // idle connection turns out to be closed.
        let handled = self.connect().and_then(|()| self.ask(op()));
        self.probed = handled.map(|_| (key, mods));
        handled.unwrap_or(false).into()
    }

    fn edit(&mut self, op: Value) -> bool {
        self.used = true;
        self.ask(op).unwrap_or(false)
    }

    fn view(&self) -> Option<View> {
        let state = self.state.as_ref()?;
        let frame = &state.frame;
        let mut view = View {
            revision: frame.revision,
            mode: state.mode as i32,
            punctuation: frame.punctuation.into(),
            composing: frame.composing.into(),
            cursor: frame.caret.try_into().ok()?,
            total: frame.total.try_into().ok()?,
            page: frame.page.try_into().ok()?,
            highlighted: frame.highlighted as i32,
            count: state.page.len() as i32,
            preedit: state.preedit.as_ptr(),
            commit: state.commit.as_ptr(),
            words: [ptr::null(); PAGE],
            hints: [ptr::null(); PAGE],
        };
        for (i, (word, hint)) in state.page.iter().enumerate() {
            view.words[i] = word.as_ptr();
            view.hints[i] = hint.as_ptr();
        }
        Some(view)
    }
}

/// Never unwind into the host application.
unsafe fn with<T>(desk: *mut Desk, default: T, f: impl FnOnce(&mut Desk) -> T) -> T {
    let Some(desk) = desk.as_mut() else {
        return default;
    };
    catch_unwind(AssertUnwindSafe(|| f(desk))).unwrap_or(default)
}

unsafe fn text(s: *const c_char) -> String {
    if s.is_null() {
        return String::new();
    }
    CStr::from_ptr(s).to_string_lossy().into_owned()
}

/// Does not connect. Starts the service if it is not running.
///
/// # Safety
/// home is a NUL-terminated UTF-16 path of the installation directory.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_open(home: *const u16) -> *mut Desk {
    if home.is_null() {
        return ptr::null_mut();
    }
    let len = (0..32768).take_while(|&i| *home.add(i) != 0).count();
    let home = OsString::from_wide(std::slice::from_raw_parts(home, len)).into();
    catch_unwind(|| {
        let desk = Desk {
            home,
            remote: None,
            state: None,
            level: 0,
            mode: None,
            used: false,
            quiet: None,
            probed: None,
        };
        desk.wake();
        Box::into_raw(Box::new(desk))
    })
    .unwrap_or(ptr::null_mut())
}

/// # Safety
/// desk is NULL or a live handle from open. Release exactly once.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_close(desk: *mut Desk) {
    if !desk.is_null() {
        drop(Box::from_raw(desk));
    }
}

/// Connects when needed. 1 if the key would be handled, 0 if not or without
/// a service, -1 if the connection and with it a visible draft was lost.
///
/// # Safety
/// desk is NULL or an exclusively owned live handle, as for all calls below.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_probe(desk: *mut Desk, key: u32, mods: u32) -> i32 {
    with(desk, 0, |d| d.probe(key, mods))
}

/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_reset(desk: *mut Desk) {
    with(desk, (), |d| {
        if std::mem::take(&mut d.used) {
            d.ask(json!({"op": "reset"}));
        }
        if d.remote.is_none() {
            d.state = None;
        }
    });
}

/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_privacy(desk: *mut Desk, level: i32) {
    with(desk, (), |d| {
        if d.level != level {
            d.set_level(level);
        }
    });
}

/// # Safety
/// As for prelude_desk_probe. before is NULL or a NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_context(desk: *mut Desk, before: *const c_char) {
    let before = text(before);
    with(desk, (), |d| {
        let skip = before.chars().count().saturating_sub(CONTEXT_CHARS);
        let before: String = before.chars().skip(skip).collect();
        d.edit(json!({"op": "context", "before": before}));
    });
}

/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_anchor(desk: *mut Desk) {
    with(desk, (), |d| {
        d.edit(json!({"op": "anchor"}));
    });
}

/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_key(desk: *mut Desk, key: u32, mods: u32) -> i32 {
    with(desk, 0, |d| {
        d.edit(json!({"op": "key", "key": key, "mods": mods}))
            .into()
    })
}

/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_choose(desk: *mut Desk, revision: u64, index: i32) -> i32 {
    with(desk, 0, |d| {
        (index >= 0 && d.edit(json!({"op": "select", "revision": revision, "index": index}))).into()
    })
}

/// # Safety
/// As for prelude_desk_probe. text is NULL or a NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_clipboard(desk: *mut Desk, clip: *const c_char) -> i32 {
    let clip = text(clip);
    with(desk, 0, |d| {
        d.edit(json!({"op": "clipboard", "text": clip})).into()
    })
}

/// Strings borrowed from the last view stay valid.
///
/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_acknowledge(desk: *mut Desk, revision: u64) -> i32 {
    with(desk, 0, |d| {
        let Some(remote) = &d.remote else { return 0 };
        match remote.ask(json!({"op": "ack", "revision": revision})) {
            Ok((frame, _)) => frame.handled.into(),
            Err(_) => {
                // The text is already in the document. Reconnect for the
                // next key, with the finished view still in place.
                d.remote = None;
                0
            }
        }
    })
}

/// Pointers are borrowed until the next call other than acknowledge.
///
/// # Safety
/// As for prelude_desk_probe. out is NULL or a writable View.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_view(desk: *mut Desk, out: *mut View) -> i32 {
    if out.is_null() {
        return 0;
    }
    with(desk, 0, |d| match d.view() {
        Some(view) => {
            out.write(view);
            1
        }
        None => 0,
    })
}

/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_look(desk: *mut Desk) -> Look {
    let empty = Look {
        appearance: Appearance::default(),
        custom: Style::default(),
        page_size: PAGE as i32,
        panel_preedit: 1,
        methods: 0,
        ui_language: 0,
    };
    with(desk, None, |d| {
        let frame = &d.state.as_ref()?.frame;
        let t = frame.theme;
        Some(Look {
            appearance: Appearance {
                look: t.look,
                accent: t.accent,
                theme: t.theme,
                font_size: t.font_size,
                vertical: t.vertical.into(),
                quiet: t.quiet.into(),
                opaque: t.opaque.into(),
            },
            custom: t.custom.unwrap_or_default(),
            page_size: frame.page_size as i32,
            panel_preedit: frame.panel_preedit.into(),
            methods: frame.methods.into(),
            ui_language: frame.ui_language,
        })
    })
    .unwrap_or(empty)
}

/// Bit 0 if surrounding text may be read, bit 1 if a paste may be offered.
///
/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_allows(desk: *mut Desk) -> u32 {
    with(desk, 0, |d| {
        d.state.as_ref().map_or(0, |s| {
            u32::from(s.desktop.context) | u32::from(s.desktop.paste) << 1
        })
    })
}

/// PRE_CONTEXT_* flags. Usually known from the probe of the same key.
///
/// # Safety
/// As for prelude_desk_probe.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_request(desk: *mut Desk, key: u32, mods: u32) -> u32 {
    with(desk, 0, |d| {
        if d.probed != Some((key, mods)) {
            d.probe(key, mods);
        }
        d.state.as_ref().map_or(0, |s| s.desktop.request)
    })
}

/// # Safety
/// As for prelude_desk_probe. prefix is NULL or a writable pointer, and is
/// borrowed like a view.
#[no_mangle]
pub unsafe extern "C" fn prelude_desk_english(desk: *mut Desk, prefix: *mut *const c_char) -> i32 {
    let (edit, word) = with(desk, (0, c"".as_ptr()), |d| {
        d.state
            .as_ref()
            .map_or((0, c"".as_ptr()), |s| (s.desktop.edit, s.prefix.as_ptr()))
    });
    if !prefix.is_null() {
        *prefix = word;
    }
    edit
}

/// The windowless service program next to the text service. Learning still
/// needs the user's setting, an ordinary field and a delivered commit.
#[no_mangle]
pub extern "C" fn prelude_server_main() -> i32 {
    let run = || {
        let lease = pipe::Lease::take()?;
        let mut data = std::env::current_exe()?;
        data.set_file_name("data");
        let host = Host::open(&data, crate::default_directory(), true)?;
        pipe::serve(lease, host, None)
    };
    match catch_unwind(run) {
        Ok(Ok(())) => 0,
        Ok(Err(e)) if e.kind() == io::ErrorKind::AddrInUse => 0,
        _ => 1,
    }
}
