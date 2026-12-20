//! Narrow UTF-8 command surface for native settings windows. Tables are TSV,
//! without a header. No path or untrusted argument is ever passed to a shell.
use crate::{bundles, catalog::invalid, directory, personal, preferences, Store};
use std::{
    ffi::{c_char, CStr, CString},
    io,
    panic::catch_unwind,
    path::Path,
};

pub fn command(dir: &Path, op: &str, a: &str, b: &str, c: &str) -> io::Result<String> {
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

unsafe fn string<'a>(arg: *const c_char, max: usize) -> Option<&'a str> {
    if arg.is_null() {
        return Some("");
    }
    CStr::from_ptr(arg).to_str().ok().filter(|v| v.len() <= max)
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
        let s = command(
            &directory(user)?,
            string(name, 64)?,
            string(a, personal::LIMIT)?,
            string(b, 1024)?,
            string(c, 1024)?,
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

// The application supplies a bounded HTTPS reader for the fixed official host.
// Only this verifier decides which digest to request. The input service never
// supplies a reader or starts an update on its own.
type Reader = unsafe extern "C" fn(*mut std::ffi::c_void, *const c_char, *mut u8, usize) -> usize;

fn download(
    dir: &Path,
    family: &str,
    channel: &str,
    id: &str,
    mut read: impl FnMut(&str, usize) -> io::Result<Vec<u8>>,
) -> io::Result<String> {
    if !matches!(channel, "stable" | "beta")
        || !matches!(family, "languages" | "interests" | "english")
    {
        return Err(invalid("unknown source"));
    }
    let path = if family == "english" {
        "languages"
    } else {
        family
    };
    let mut fetch =
        |name: &str, limit: usize| read(&format!("/prelude/{path}/v1/{channel}/{name}"), limit);
    if family != "english" {
        return bundles::sync(dir, family, channel, (!id.is_empty()).then_some(id), fetch);
    }
    if !matches!(id, "" | "en") {
        return Err(invalid("unknown english package"));
    }
    let store = Store::new(dir);
    let receipt = fetch("manifest.json", crate::MANIFEST)?;
    let mut info = store.update(channel, &receipt, None)?;
    if !id.is_empty() && (info.current != info.available || info.damaged) {
        if !info.compatible {
            return Err(invalid("no compatible English update"));
        }
        let data = fetch(&format!("{}.plp", info.sha), info.size)?;
        info = store.update(channel, &receipt, Some(&data))?;
    }
    Ok(format!(
        "{}\t{}\t{}\t{}\t{}",
        info.current, info.available, info.size, info.damaged as i32, info.compatible as i32
    ))
}

/// # Safety
/// Each argument is a valid UTF-8 C string or NULL. A reader borrows ctx,
/// the ASCII path and at most cap bytes of output storage until it returns.
/// It must report failure (0) if there are any trailing bytes.
#[no_mangle]
pub unsafe extern "C" fn prelude_download(
    user: *const c_char,
    family: *const c_char,
    channel: *const c_char,
    id: *const c_char,
    reader: Option<Reader>,
    ctx: *mut std::ffi::c_void,
) -> *mut c_char {
    catch_unwind(|| {
        let reader = reader?;
        let value = download(
            &directory(user)?,
            string(family, 16)?,
            string(channel, 8)?,
            string(id, 128)?,
            |path, cap| {
                let name = CString::new(path).map_err(|_| invalid("archive location"))?;
                let mut data = vec![0u8; cap];
                let length = reader(ctx, name.as_ptr(), data.as_mut_ptr(), cap);
                if length == 0 || length > cap {
                    return Err(invalid("download incomplete"));
                }
                data.truncate(length);
                Ok(data)
            },
        )
        .ok()?;
        Some(CString::new(value).ok()?.into_raw())
    })
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

/// # Safety
/// The resources handle must remain live and points must contain at least
/// count * 3 floats. The caller owns the result, as for prelude_command.
#[no_mangle]
pub unsafe extern "C" fn prelude_handwriting(
    data: *const shurufa_engine::native::ffi::Shared,
    points: *const f32,
    count: usize,
) -> *mut c_char {
    catch_unwind(std::panic::AssertUnwindSafe(|| {
        if points.is_null() || !(1..=8192).contains(&count) {
            return None;
        }
        let data = data.as_ref()?;
        let words = data.handwritten(std::slice::from_raw_parts(points, count * 3))?;
        let mut out = String::new();
        for ch in words {
            out.push(ch);
            out.push('\t');
            out.push_str(data.reading(&ch.to_string()).unwrap_or_default());
            out.push('\n');
        }
        Some(CString::new(out).ok()?.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}
