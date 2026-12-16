//! These two files contain a choice only. The keyboard never writes text here.
use crate::{catalog::invalid, file};
use shurufa_engine::native::ExitAction;
use std::{
    fs::File,
    io::{self, Read, Write},
    path::{Path, PathBuf},
};

pub const OPTIONS: [&str; 3] = ["first", "raw", "discard"];

fn path(dir: &Path, closing: bool) -> PathBuf {
    dir.join(if closing {
        "on-close.txt"
    } else {
        "on-switch.txt"
    })
}

pub fn read(dir: &Path, closing: bool) -> ExitAction {
    let mut text = String::new();
    if let Ok(f) = File::open(path(dir, closing)) {
        if f.take(16).read_to_string(&mut text).is_ok() {
            match text.trim() {
                "raw" => return ExitAction::Raw,
                "discard" => return ExitAction::Discard,
                _ => {}
            }
        }
    }
    ExitAction::First
}

pub fn set(dir: &Path, closing: bool, choice: i32) -> io::Result<()> {
    let name = OPTIONS
        .get(choice as usize)
        .ok_or_else(|| invalid("unknown action"))?;
    let dst = path(dir, closing);
    let _guard = file::lock(&dst)?;
    file::replace(&dst, |file| writeln!(file, "{name}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn independent_events() {
        let dir = std::env::temp_dir().join(format!("prelude-prefs-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        assert_eq!(read(&dir, false), ExitAction::First);
        set(&dir, false, 1).unwrap();
        set(&dir, true, 2).unwrap();
        assert_eq!(read(&dir, false), ExitAction::Raw);
        assert_eq!(read(&dir, true), ExitAction::Discard);
        assert!(set(&dir, true, 3).is_err());
        assert_eq!(read(&dir, true), ExitAction::Discard);
        set(&dir, true, 0).unwrap();
        assert_eq!(read(&dir, true), ExitAction::First);
        assert_eq!(read(&dir, false), ExitAction::Raw);
        fs::remove_dir_all(dir).unwrap();
    }
}
