//! Shared native loader and offline package verifier. Only explicit actions
//! in settings applications or the command-line utility supply a network reader.
#[cfg(not(target_os = "ios"))]
pub mod bundles;
mod catalog;
mod colors;
mod commands;
pub mod composition;
#[cfg(not(target_os = "ios"))]
mod entry_catalog;
mod extension_catalog;
mod file;
#[cfg(not(target_os = "ios"))]
mod interests;
#[cfg(not(target_os = "ios"))]
mod interface;
#[cfg(not(target_os = "ios"))]
mod international;
pub mod keyboard;
#[cfg(feature = "local")]
pub mod local;
#[cfg(not(target_os = "ios"))]
mod multilingual;
#[cfg(not(target_os = "ios"))]
mod pack_catalog;
#[cfg(not(target_os = "ios"))]
mod personal;
mod prediction_host;
pub mod predictions;
#[cfg(not(target_os = "ios"))]
mod preferences;
#[cfg(not(target_os = "ios"))]
mod profile;
#[cfg(not(target_os = "ios"))]
mod script_rules;
#[cfg(not(target_os = "ios"))]
mod scripts;
mod store;
#[cfg(target_os = "linux")]
pub mod terminal_focus;
#[cfg(any(target_os = "ios", test))]
mod touch;
#[cfg(target_os = "ios")]
use touch as preferences;
#[cfg(not(target_os = "ios"))]
mod updates;
#[cfg(not(target_os = "ios"))]
mod word_pack;

pub use catalog::{ARCHIVE, MANIFEST};
#[cfg(target_os = "linux")]
pub use interface::display_language;
#[cfg(not(target_os = "ios"))]
pub use interface::text;
#[cfg(not(target_os = "ios"))]
pub use preferences::preference;

/// Local CLI and native windows use the same review lock and eligibility checks.
#[cfg(not(target_os = "ios"))]
pub fn training(dir: &std::path::Path, rebuild: bool) -> std::io::Result<String> {
    commands::command(
        dir,
        if rebuild {
            "history.train"
        } else {
            "history.status"
        },
        "",
        "",
        "",
    )
}
use shurufa_engine::native::Shared;
use std::{
    ffi::{c_char, CStr},
    panic::catch_unwind,
    path::PathBuf,
    slice,
};
pub use store::{Info, Store};

pub fn default_directory() -> Option<PathBuf> {
    #[cfg(target_os = "ios")]
    {
        None
    }
    #[cfg(target_os = "windows")]
    {
        std::env::var_os("LOCALAPPDATA")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .map(|p| p.join("Prelude"))
    }
    #[cfg(target_os = "macos")]
    {
        std::env::var_os("HOME")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .map(|p| p.join("Library/Application Support/Prelude"))
    }
    #[cfg(not(any(target_os = "ios", target_os = "windows", target_os = "macos")))]
    {
        std::env::var_os("XDG_DATA_HOME")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .or_else(|| {
                std::env::var_os("HOME")
                    .map(PathBuf::from)
                    .filter(|p| p.is_absolute())
                    .map(|p| p.join(".local/share"))
            })
            .map(|p| p.join("prelude"))
    }
}

unsafe fn directory(path: *const c_char) -> Option<PathBuf> {
    if path.is_null() {
        return default_directory();
    }
    let dir = PathBuf::from(CStr::from_ptr(path).to_str().ok()?);
    dir.is_absolute().then_some(dir)
}

/// # Safety
/// Each argument must be either NULL or a valid NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn prelude_option(
    user: *const c_char,
    name: *const c_char,
    value: i32,
) -> i32 {
    if name.is_null() || CStr::from_ptr(name).to_bytes().len() > 64 {
        return -1;
    }
    catch_unwind(|| {
        preferences::preference(
            &directory(user)?,
            CStr::from_ptr(name).to_str().ok()?,
            value,
        )
        .ok()
    })
    .ok()
    .flatten()
    .unwrap_or(-1)
}

/// Open one input host. Resource selection, profile options, user learning
/// and prediction reloads must not depend on the frontend transport.
pub fn open_input(bundled: &std::path::Path, user: Option<PathBuf>) -> std::io::Result<Shared> {
    let handle = prediction_host::open(bundled, user.as_deref())?;
    if let Some(path) = user {
        #[cfg(not(target_os = "ios"))]
        handle.configure_desktop(profile::Profile::new(path.clone(), &handle));
        handle.configure_english(path.join(store::FILE), store::read_verified);
        let prefs = path.clone();
        handle.configure_undo_pick(move || composition::undo_pick(&prefs));
        handle.configure_exits(move |closing| composition::read(&path, closing));
    }
    Ok(handle)
}

/// # Safety
/// dir and user must be UTF-8 C strings or NULL. Same ownership as prelude_load.
#[no_mangle]
pub unsafe extern "C" fn prelude_load_user(dir: *const c_char, user: *const c_char) -> *mut Shared {
    catch_unwind(|| {
        if dir.is_null() {
            return None;
        }
        let bundled = std::path::Path::new(CStr::from_ptr(dir).to_str().ok()?);
        if bundled.as_os_str().is_empty() {
            return None;
        }
        let handle = open_input(bundled, directory(user)).ok()?;
        Some(Box::into_raw(Box::new(handle)))
    })
    .ok()
    .flatten()
    .unwrap_or(std::ptr::null_mut())
}

/// # Safety
/// user is NULL or an absolute path encoded as a UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn prelude_undo_pick(user: *const c_char, enabled: i32) -> i32 {
    catch_unwind(|| {
        let Some(path) = directory(user) else {
            return -1;
        };
        if !(-1..=1).contains(&enabled)
            || enabled != -1 && composition::set_undo_pick(&path, enabled == 1).is_err()
        {
            return -1;
        }
        i32::from(composition::undo_pick(&path))
    })
    .unwrap_or(-1)
}

/// # Safety
/// user is either NULL or a valid UTF-8 C string for the user's own directory.
#[no_mangle]
pub unsafe extern "C" fn prelude_composition_action(
    user: *const c_char,
    event: i32,
    choice: i32,
) -> i32 {
    catch_unwind(|| {
        let Some(path) = directory(user) else {
            return -1;
        };
        if !(0..=1).contains(&event) {
            return -1;
        }
        if choice != -1 && composition::set(&path, event == 1, choice).is_err() {
            return -1;
        }
        composition::read(&path, event == 1) as i32
    })
    .unwrap_or(-1)
}

#[repr(C)]
pub struct EnglishInfo {
    current: u32,
    available: u32,
    size: u32,
    compatible: u32,
    damaged: u32,
    sha: [u8; 65],
}

/// # Safety
/// user must be a C string or NULL. Each non-empty input must point to a
/// readable slice of that length. out is writable and does not alias input.
#[no_mangle]
pub unsafe extern "C" fn prelude_english_update(
    user: *const c_char,
    action: u32,
    beta: u32,
    manifest: *const u8,
    len: usize,
    archive: *const u8,
    size: usize,
    out: *mut EnglishInfo,
) -> i32 {
    if out.is_null() || len > MANIFEST || size > ARCHIVE || beta > 1 {
        return 0;
    }
    catch_unwind(|| {
        let Some(path) = directory(user) else {
            return 0;
        };
        let store = Store::new(&path);
        let status = match action {
            0 => store.status(),
            1 | 2 if !manifest.is_null() && len > 0 => {
                let bytes = if action == 2 {
                    if archive.is_null() || size == 0 {
                        return 0;
                    }
                    Some(slice::from_raw_parts(archive, size))
                } else {
                    None
                };
                store.update(
                    if beta == 1 { "beta" } else { "stable" },
                    slice::from_raw_parts(manifest, len),
                    bytes,
                )
            }
            3 => store.restore(),
            _ => return 0,
        };
        let Ok(status) = status else {
            return 0;
        };
        let mut sha = [0; 65];
        sha[..status.sha.len()].copy_from_slice(status.sha.as_bytes());
        out.write(EnglishInfo {
            current: status.current,
            available: status.available,
            size: status.size as u32,
            compatible: status.compatible as u32,
            damaged: status.damaged as u32,
            sha,
        });
        1
    })
    .unwrap_or(0)
}
