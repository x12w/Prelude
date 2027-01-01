//! Keyboard geometry shared by the standalone engine, native input sessions,
//! and evaluation tools. No decoder or presentation dependencies.
include!("key_rules.rs");

/// Map lowercase ASCII letters only, preserving literal separators and digits.
pub fn digit(c: u8) -> u8 {
    if c.is_ascii_lowercase() {
        DIGITS.as_bytes()[(c - b'a') as usize]
    } else {
        c
    }
}

pub fn t9(text: &str) -> String {
    let mut code = String::with_capacity(text.len());
    for c in text.chars() {
        code.push(if c.is_ascii() {
            digit(c as u8) as char
        } else {
            c
        });
    }
    code
}

/// Search order matters for equal scores. The standalone engine visits
/// alphabetically, while native sessions traverse the physical rows.
pub fn alphabetical_neighbours(c: u8) -> &'static str {
    if c.is_ascii_lowercase() {
        ALPHABETICAL_NEAR[(c - b'a') as usize]
    } else {
        ""
    }
}

pub fn key_pos(c: char) -> Option<(f64, f64)> {
    QWERTY.iter().enumerate().find_map(|(r, row)| {
        let indent = (QWERTY[0].len() as f64 - row.len() as f64) / 2.0;
        row.find(c).map(|i| (i as f64 + indent, r as f64))
    })
}

pub fn key_distance(a: char, b: char) -> f64 {
    match (key_pos(a), key_pos(b)) {
        (Some(p), Some(q)) => ((p.0 - q.0).powi(2) + (p.1 - q.1).powi(2)).sqrt(),
        _ => 9.0,
    }
}
