//! Narrow UTF-8 command surface for native settings windows. Tables are TSV,
//! without a header. No path or untrusted argument is ever passed to a shell.
#[cfg(not(target_os = "ios"))]
use crate::{bundles, personal, preferences, Store};
use crate::{
    catalog::invalid,
    directory,
    extension_catalog::{Extension, State},
};
use std::{
    ffi::{c_char, CStr, CString},
    io,
    panic::catch_unwind,
    path::Path,
};

pub fn command(dir: &Path, op: &str, a: &str, b: &str, c: &str) -> io::Result<String> {
    if let Some((kind @ ("layout" | "style"), action)) = op.split_once('.') {
        return crate::keyboard::command(dir, kind, action, a);
    }
    match op {
        "prediction.catalog" => crate::predictions::inventory(dir),
        "prediction.parts" => crate::predictions::parts(dir),
        "prediction.set" if Path::new(a).is_absolute() => {
            crate::predictions::component(dir, Path::new(c), b, Some(Path::new(a)))
        }
        "prediction.unset" if a.is_empty() => {
            crate::predictions::component(dir, Path::new(c), b, None)
        }
        "prediction.status" => crate::predictions::status(dir),
        "prediction.install" if Path::new(a).is_absolute() => {
            crate::predictions::install(dir, Path::new(a))
        }
        "prediction.restore" => crate::predictions::restore(dir),
        "prediction.verify" => crate::predictions::verified_status(dir),
        #[cfg(not(target_os = "ios"))]
        _ => desktop_command(dir, op, a, b, c),
        #[cfg(target_os = "ios")]
        _ => Err(invalid("unsupported operation")),
    }
}

#[cfg(not(target_os = "ios"))]
fn desktop_command(dir: &Path, op: &str, a: &str, b: &str, c: &str) -> io::Result<String> {
    #[cfg(all(feature = "local", target_os = "linux"))]
    if op.starts_with("tui.") && Some(dir) == crate::default_directory().as_deref() {
        use crate::local::tui;
        match op {
            "tui.catalog" => return Ok(tui::catalog().to_string()),
            "tui.status" => return Ok(tui::Profile::load()?.summary().to_string()),
            "tui.set" => return tui::change(a, b).map(|()| String::new()),
            _ => {}
        }
    }
    match op {
        "settings" => preferences::Preferences::read(dir)?.summary(dir),
        "move" => preferences::reorder(dir, a, b),
        "english.status" | "english.restore" => {
            let store = Store::new(dir);
            let info = if op == "english.status" {
                store.status()?
            } else {
                store.restore()?
            };
            Ok(format!(
                "{}\t{}\t{}\t{}",
                info.current, info.available, info.size, info.damaged as i32
            ))
        }
        _ => {
            let (kind, action) = op.split_once('.').ok_or_else(|| invalid("operation"))?;
            match kind {
                "words" => crate::word_pack::command(dir, action, a, b),
                "history" | "phrases" => personal::command(dir, kind == "history", action, a, b, c),
                "packs" => bundles::command(dir, action, a, b, c),
                _ => Err(invalid("unknown command")),
            }
        }
    }
}

pub(crate) unsafe fn string<'a>(arg: *const c_char, max: usize) -> Option<&'a str> {
    if arg.is_null() {
        return Some("");
    }
    CStr::from_ptr(arg).to_str().ok().filter(|v| v.len() <= max)
}

/// # Safety
/// user is a borrowed UTF-8 directory or NULL. Both visitors are synchronous.
/// The host owns context and copies keys before its visitor returns.
#[cfg(not(target_os = "ios"))]
#[no_mangle]
pub unsafe extern "C" fn prelude_read_settings(
    user: *const c_char,
    context: *mut std::ffi::c_void,
    option: Option<extern "C" fn(*mut std::ffi::c_void, *const c_char, i32)>,
    method: Option<extern "C" fn(*mut std::ffi::c_void, i32, i32)>,
) -> i32 {
    catch_unwind(|| {
        let (option, method) = (option?, method?);
        let dir = directory(user)?;
        let snapshot = preferences::Preferences::read(&dir)
            .ok()?
            .snapshot(&dir)
            .ok()?;
        for (key, value) in snapshot.values {
            let name = CString::new(key).ok()?;
            option(context, name.as_ptr(), value);
        }
        for mode in snapshot.ordered {
            method(
                context,
                mode as i32,
                i32::from(snapshot.usable.contains(&mode)),
            );
        }
        Some(1)
    })
    .ok()
    .flatten()
    .unwrap_or(0)
}

/// # Safety
/// All strings are borrowed UTF-8 or NULL. visit runs synchronously and must
/// copy any fields it retains before returning. context belongs to the caller.
#[no_mangle]
pub unsafe extern "C" fn prelude_catalog(
    user: *const c_char,
    kind: *const c_char,
    preferred: *const c_char,
    visit: Option<extern "C" fn(*mut std::ffi::c_void, *const Extension)>,
    context: *mut std::ffi::c_void,
) -> State {
    catch_unwind(|| {
        let dir = directory(user)?;
        let preferred = string(preferred, 64)?;
        let items = match string(kind, 16)? {
            "prediction" => crate::predictions::component_catalog(&dir),
            name => crate::keyboard::catalog(&dir, name),
        }
        .ok()?;
        let send = visit?;
        Some(items.visit(preferred, |entry| send(context, entry)))
    })
    .ok()
    .flatten()
    .unwrap_or(State {
        selected: -1,
        readable: 0,
        selection_digest: [0; 65],
    })
}

/// # Safety
/// All arguments are borrowed UTF-8 C strings or NULL. Free the result exactly
/// once with prelude_free_text on the same linked library.
#[no_mangle]
pub unsafe extern "C" fn prelude_command(
    user: *const c_char,
    name: *const c_char,
    a: *const c_char,
    b: *const c_char,
    c: *const c_char,
) -> *mut c_char {
    catch_unwind(|| {
        #[cfg(target_os = "ios")]
        const LIMIT: usize = 4096;
        #[cfg(not(target_os = "ios"))]
        const LIMIT: usize = personal::LIMIT;
        let s = command(
            &directory(user)?,
            string(name, 64)?,
            string(a, LIMIT)?,
            string(b, 1024)?,
            string(c, 4096)?,
        )
        .ok()?;
        Some(CString::new(s).ok()?.into_raw())
    })
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

/// # Safety
/// text must be NULL or an unmodified, unfreed result of prelude_command.
#[no_mangle]
pub unsafe extern "C" fn prelude_free_text(text: *mut c_char) {
    if !text.is_null() {
        drop(CString::from_raw(text));
    }
}

/// # Safety
/// data is NULL or a valid prelude_load result. query is a UTF-8 C string.
/// Return value follows the same ownership rules as prelude_command.
#[cfg(not(target_os = "ios"))]
#[no_mangle]
pub unsafe extern "C" fn prelude_assist(
    data: *const shurufa_engine::native::ffi::Shared,
    query: *const c_char,
) -> *mut c_char {
    catch_unwind(std::panic::AssertUnwindSafe(|| {
        let data = data.as_ref()?;
        let q = string(query, 256)?.trim().to_lowercase();
        let values = if let Some(word) = q.strip_prefix("reading:") {
            data.reading(word).unwrap_or_default().to_owned()
        } else {
            data.expressions(&q).join("\n")
        };
        Some(CString::new(values).ok()?.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

#[cfg(not(target_os = "ios"))]
unsafe fn recognize(
    data: *const shurufa_engine::native::ffi::Shared,
    points: *const f32,
    count: usize,
    mut emit: impl FnMut(&str, &str) -> Option<()>,
) -> Option<()> {
    if points.is_null() || !(1..=8192).contains(&count) {
        return None;
    }
    let data = data.as_ref()?;
    let words = data.handwritten(std::slice::from_raw_parts(points, count * 3))?;
    for ch in words {
        let mut bytes = [0; 4];
        let word = ch.encode_utf8(&mut bytes);
        emit(word, data.reading(word).unwrap_or_default())?;
    }
    Some(())
}

/// # Safety
/// The resources handle must remain live and points must contain at least
/// count * 3 floats. The callback copies each UTF-8 pair before returning.
#[cfg(not(target_os = "ios"))]
#[no_mangle]
pub unsafe extern "C" fn prelude_ink_candidates(
    data: *const shurufa_engine::native::ffi::Shared,
    points: *const f32,
    count: usize,
    visit: Option<extern "C" fn(*mut std::ffi::c_void, *const c_char, *const c_char)>,
    context: *mut std::ffi::c_void,
) -> u32 {
    catch_unwind(std::panic::AssertUnwindSafe(|| {
        let send = visit?;
        recognize(data, points, count, |word, reading| {
            let word = CString::new(word).ok()?;
            let reading = CString::new(reading).ok()?;
            send(context, word.as_ptr(), reading.as_ptr());
            Some(())
        })?;
        Some(1)
    }))
    .ok()
    .flatten()
    .unwrap_or(0)
}

/// # Safety
/// The resources handle must remain live and points must contain at least
/// count * 3 floats. The caller owns the result, as for prelude_command.
#[cfg(not(target_os = "ios"))]
#[no_mangle]
pub unsafe extern "C" fn prelude_handwriting(
    data: *const shurufa_engine::native::ffi::Shared,
    points: *const f32,
    count: usize,
) -> *mut c_char {
    catch_unwind(std::panic::AssertUnwindSafe(|| {
        let mut out = String::new();
        recognize(data, points, count, |word, reading| {
            out.push_str(word);
            out.push('\t');
            out.push_str(reading);
            out.push('\n');
            Some(())
        })?;
        Some(CString::new(out).ok()?.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}
