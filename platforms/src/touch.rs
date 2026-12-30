//! The iOS host and keyboard share a small appearance file. Keep desktop
//! dictionaries, network callbacks and learning out of the extension.
use crate::{catalog::invalid, file};
use serde_json::{json, Value};
use std::{
    fs::File,
    io::{self, Read, Write},
    path::Path,
};

const OPTIONS: &[(&str, i32)] = &[
    ("touchLook", 88),
    ("accent", 16),
    ("theme", 2),
    ("quiet", 1),
    ("rememberAccent", 1),
];

fn read(path: &Path) -> io::Result<Value> {
    let mut bytes = Vec::new();
    match File::open(path) {
        Ok(f) => f.take(2049).read_to_end(&mut bytes)?,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(json!({"version":1})),
        Err(e) => return Err(e),
    };
    if bytes.len() > 2048 {
        return Err(invalid("appearance file too large"));
    }
    let doc: Value = serde_json::from_slice(&bytes)?;
    if doc["version"] != 1 {
        return Err(invalid("unknown appearance format"));
    }
    for &(key, hi) in OPTIONS {
        if doc.get(key).is_some()
            && !doc[key]
                .as_i64()
                .is_some_and(|v| (0..=i64::from(hi)).contains(&v))
        {
            return Err(invalid("invalid appearance"));
        }
    }
    Ok(doc)
}

pub fn preference(dir: &Path, key: &str, value: i32) -> io::Result<i32> {
    let &(_, hi) = OPTIONS
        .iter()
        .find(|&&(name, _)| name == key)
        .ok_or_else(|| invalid("unknown appearance option"))?;
    let path = dir.join("appearance-v1.json");
    if value == -1 {
        return Ok(read(&path)?[key].as_i64().unwrap_or(0) as i32);
    }
    if !(0..=hi).contains(&value) {
        return Err(invalid("invalid appearance"));
    }
    let _lock = file::lock(&path)?;
    let mut doc = read(&path)?;
    crate::colors::change(&mut doc, "touchLook", key, value);
    let bytes = serde_json::to_vec(&doc)?;
    if bytes.len() > 2048 {
        return Err(invalid("appearance file too large"));
    }
    file::replace(&path, |f| f.write_all(&bytes))?;
    Ok(value)
}

#[cfg(test)]
#[test]
fn appearance_is_independent_of_desktop_settings() {
    let dir = std::env::temp_dir().join(format!("prelude-touch-{}", std::process::id()));
    std::fs::create_dir(&dir).unwrap();
    assert_eq!(preference(&dir, "accent", -1).unwrap(), 0);
    assert_eq!(preference(&dir, "accent", 16).unwrap(), 16);
    assert_eq!(preference(&dir, "touchLook", 8).unwrap(), 8);
    assert_eq!(preference(&dir, "touchLook", 88).unwrap(), 88);
    assert!(preference(&dir, "touchLook", 89).is_err());
    preference(&dir, "touchLook", 8).unwrap();
    assert!(preference(&dir, "learn", 1).is_err());
    assert_eq!(preference(&dir, "accent", -1).unwrap(), 16);
    assert_eq!(preference(&dir, "touchLook", -1).unwrap(), 8);
    preference(&dir, "rememberAccent", 1).unwrap();
    preference(&dir, "touchLook", 1).unwrap();
    assert_eq!(preference(&dir, "accent", -1).unwrap(), 0);
    preference(&dir, "accent", 5).unwrap();
    preference(&dir, "touchLook", 8).unwrap();
    assert_eq!(preference(&dir, "accent", -1).unwrap(), 16);
    preference(&dir, "touchLook", 1).unwrap();
    assert_eq!(preference(&dir, "accent", -1).unwrap(), 5);
    assert!(!dir.join("desktop-v1.json").exists());
    let path = dir.join("appearance-v1.json");
    std::fs::write(&path, b"broken").unwrap();
    assert!(preference(&dir, "quiet", 1).is_err());
    assert_eq!(std::fs::read(&path).unwrap(), b"broken");
    std::fs::remove_dir_all(dir).unwrap();
}
