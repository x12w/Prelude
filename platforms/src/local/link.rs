//! Private C boundary for Linux toolkit adapters. They share the Rust
//! wire client, never load resources, and never pass a password to the host.
use super::{
    protocol::{Event, Frame, Input, Level},
    socket,
};
use crate::keyboard::Style;
use shurufa_engine::native::{desktop::Appearance, ffi::View, Mode, PAGE};
use std::{
    ffi::{c_char, c_void, CStr, CString},
    panic::{catch_unwind, AssertUnwindSafe},
    ptr,
    time::Duration,
};

pub struct Link {
    input: socket::Remote,
    /// An input method of the whole session, not a guest in one application.
    resident: bool,
    idle: bool,
    strings: Vec<CString>,
}

/// The C++ caller borrows each string until the next call on this link.
#[repr(C)]
pub struct Screen {
    view: View,
    appearance: Appearance,
    custom: Style,
    page_size: i32,
    panel_preedit: i32,
    methods: i32,
    ui_language: i32,
}

impl Link {
    fn connect(resident: Option<Duration>) -> Option<socket::Remote> {
        let path = socket::path(None, resident.is_some()).ok()?;
        const TIMEOUT: Duration = Duration::from_millis(150);
        let mut remote = socket::resident(&path, resident, TIMEOUT).ok()?;
        remote.join_seat(None).ok()?;
        if resident.is_some() {
            // Only a delivered edit in an eligible field can be learned.
            remote
                .send(Event::Privacy {
                    level: Level::Profile,
                })
                .ok()?;
        }
        Some(remote)
    }

    fn snapshot(&mut self, frame: Frame) -> Option<Screen> {
        self.idle = !frame.composing && !frame.methods && frame.candidates.is_empty();
        self.strings.clear();
        let mut save = |s: String| {
            let s = CString::new(s).ok()?;
            let ptr = s.as_ptr();
            self.strings.push(s);
            Some(ptr)
        };
        let mut view = View {
            revision: frame.revision,
            mode: Mode::from_code(&frame.mode)? as i32,
            punctuation: frame.punctuation as i32,
            composing: frame.composing as i32,
            cursor: frame.caret.try_into().ok()?,
            total: frame.total.try_into().ok()?,
            page: frame.page.try_into().ok()?,
            highlighted: frame.highlighted as i32,
            count: frame.candidates.len() as i32,
            preedit: save(frame.preedit)?,
            commit: save(frame.commit)?,
            words: [ptr::null(); PAGE],
            hints: [ptr::null(); PAGE],
        };
        for (i, item) in frame.candidates.into_iter().enumerate() {
            view.words[i] = save(item.text)?;
            view.hints[i] = save(item.hint)?;
        }
        let t = frame.theme;
        Some(Screen {
            view,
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
    }
}

#[no_mangle]
pub extern "C" fn prelude_link_open(resident: i32, wait_ms: u32) -> *mut Link {
    catch_unwind(|| {
        let resident = resident != 0;
        let wait = Duration::from_millis(wait_ms.into());
        Some(Box::into_raw(Box::new(Link {
            input: Link::connect(resident.then_some(wait))?,
            resident,
            idle: false,
            strings: Vec::new(),
        })))
    })
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}

/// # Safety
/// The link must be null or an exclusively owned live pointer from open.
#[no_mangle]
pub unsafe extern "C" fn prelude_link_close(link: *mut Link) {
    if !link.is_null() {
        drop(Box::from_raw(link));
    }
}

/// # Safety
/// The link is uniquely borrowed. The caller supplies writable storage for
/// one Screen and must discard the link if a transaction fails (-1).
#[no_mangle]
pub unsafe extern "C" fn prelude_link_event(
    link: *mut Link,
    op: u32,
    value: u32,
    mods: u32,
    revision: u64,
    out: *mut Screen,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let link = link.as_mut()?;
        if out.is_null() {
            return None;
        }
        let event = match op {
            0 => Event::View {},
            1 => Event::Reset {},
            2 => Event::Key { key: value, mods },
            3 => Event::Select {
                revision,
                index: value as usize,
            },
            4 => Event::Ack { revision },
            _ => return None,
        };
        if link.idle && matches!(event, Event::Key { .. }) && link.input.disconnected() {
            link.input = Link::connect(link.resident.then_some(Duration::ZERO))?;
        }
        let frame = link.input.send(event).ok()?;
        let handled = frame.handled;
        out.write(link.snapshot(frame)?);
        Some(handled as i32)
    }))
    .ok()
    .flatten()
    .unwrap_or(-1)
}

/// # Safety
/// The link is uniquely borrowed and `before` is a NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn prelude_link_context(link: *mut Link, before: *const c_char) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let (Some(link), false) = (link.as_mut(), before.is_null()) {
            if let Ok(before) = CStr::from_ptr(before).to_str() {
                // A failure shows up in the next event, which reconnects.
                let _ = link.input.context(before);
            }
        }
    }));
}

/// Returns 1 with a new screen, 0 without one, and -1 for a failed link.
///
/// # Safety
/// As for an event. `read` returns a NUL-terminated string that lives until
/// this call returns, or null. It is called only if pasting is allowed.
#[no_mangle]
pub unsafe extern "C" fn prelude_link_clipboard(
    link: *mut Link,
    read: extern "C" fn(*mut c_void) -> *const c_char,
    data: *mut c_void,
    out: *mut Screen,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let link = link.as_mut()?;
        if out.is_null() {
            return None;
        }
        let text = || {
            let text = read(data);
            let text = (!text.is_null()).then(|| CStr::from_ptr(text))?;
            Some(text.to_str().ok()?.to_owned())
        };
        let Some(frame) = link.input.clipboard(text).ok()? else {
            return Some(0);
        };
        let handled = frame.handled;
        out.write(link.snapshot(frame)?);
        Some(handled as i32)
    }))
    .ok()
    .flatten()
    .unwrap_or(-1)
}
