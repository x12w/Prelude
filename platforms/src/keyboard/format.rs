//! Portable format, mirrored by Android's KeyboardExtension. Keep button
//! identities and colours as data. There are no commands or external paths.
use super::layout::{Layout, Placement};
use super::rules;
use crate::catalog::invalid;
use std::{
    collections::{HashMap, HashSet},
    io,
};

pub(super) const LIMIT: usize = rules::MAX_DOCUMENT;

#[derive(Clone, Copy, Eq, PartialEq)]
pub(super) enum Kind {
    Layout,
    Style,
}

impl Kind {
    pub(super) fn key(self) -> &'static str {
        match self {
            Self::Layout => "layout",
            Self::Style => "style",
        }
    }
}

/// Keep in sync with PreKeyStyle in prelude_style.h. All channels are RGB24.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
#[cfg_attr(feature = "local", derive(serde::Serialize, serde::Deserialize))]
#[repr(C)]
pub struct Style {
    pub enabled: u32,
    pub light: [u32; 6],
    pub dark: [u32; 6],
    pub radius: u32,
    pub border: u32,
}

pub(super) struct Entry {
    pub id: String,
    pub name: String,
    pub version: u32,
    pub document: String,
    pub style: Option<Style>,
    pub layout: Layout,
}

fn require(valid: bool) -> io::Result<()> {
    valid
        .then_some(())
        .ok_or_else(|| invalid("invalid keyboard extension"))
}

fn number(s: &str, max: u32) -> io::Result<u32> {
    require(
        (1..=rules::VERSION_DIGITS).contains(&s.len())
            && (s == "0" || !s.starts_with('0'))
            && s.bytes().all(|c| c.is_ascii_digit()),
    )?;
    s.parse()
        .ok()
        .filter(|&n| n <= max)
        .ok_or_else(|| invalid("invalid number"))
}

fn valid_name(c: char) -> bool {
    !c.is_control() && rules::FORBIDDEN_NAME.binary_search(&(c as u32)).is_err()
}

fn layout(lines: &[&str]) -> io::Result<Layout> {
    let mut modes = Layout::default();
    for line in lines {
        let fields: Vec<_> = line.split('\t').collect();
        let &[mode, from, to, ref extra @ ..] = fields.as_slice() else {
            return Err(invalid("layout row"));
        };
        let index = rules::LAYOUT_MODES
            .iter()
            .position(|&name| name == mode)
            .ok_or_else(|| invalid("unknown layout mode"))?;
        require(!modes.0.contains_key(mode) && extra.len() <= 1)?;
        let mut placements = HashMap::new();
        let mut keys = HashSet::new();
        let mut widths = extra.first().map(|s| s.split(' '));
        let mut distinct = HashSet::new();
        let mut targets = to.split(' ');
        for slot in from.split(' ') {
            let function = rules::FUNCTION_KEYS.contains(&slot);
            require(function || rules::LAYOUT_KEYS[index].split(' ').any(|s| s == slot))?;
            let key = targets.next().ok_or_else(|| invalid("missing key"))?;
            require(keys.insert(key))?;
            let weight = if let Some(ref mut units) = widths {
                let v = number(units.next().unwrap_or(""), rules::MAX_WEIGHT as u32)?;
                require(!function && v >= rules::MIN_WEIGHT as u32)?;
                distinct.insert(v);
                Some(v)
            } else {
                None
            };
            let row = Placement {
                key: key.into(),
                weight,
            };
            require(placements.insert(slot.to_owned(), row).is_none())?;
        }
        require(
            placements.len() >= 2
                && targets.next().is_none()
                && placements.keys().all(|k| keys.contains(k.as_str())),
        )?;
        if let Some(mut units) = widths {
            require(units.next().is_none() && distinct.len() >= 2)?;
        } else {
            require(from != to)?;
        }
        modes.0.insert(mode.into(), placements);
    }
    Ok(modes)
}

fn luminance(rgb: u32) -> f64 {
    let channel = |bits: u32| {
        let c = f64::from(bits & 255) / 255.;
        if c <= 0.04045 {
            c / 12.92
        } else {
            ((c + 0.055) / 1.055).powf(2.4)
        }
    };
    0.2126 * channel(rgb >> 16) + 0.7152 * channel(rgb >> 8) + 0.0722 * channel(rgb) + 0.05
}

fn contrast(a: u32, b: u32) -> f64 {
    let (a, b) = (luminance(a), luminance(b));
    a.max(b) / a.min(b)
}

fn palette(line: &str, tag: &str) -> io::Result<[u32; 6]> {
    let mut fields = line.split('\t');
    require(fields.next() == Some(tag))?;
    let mut p = [0; 6];
    for rgb in &mut p {
        let raw = fields
            .next()
            .and_then(|s| s.strip_prefix('#'))
            .filter(|s| s.len() == 6 && s.bytes().all(|b| b.is_ascii_hexdigit()))
            .ok_or_else(|| invalid("invalid RGB"))?;
        *rgb = u32::from_str_radix(raw, 16).map_err(|_| invalid("invalid RGB"))?;
    }
    require(
        fields.next().is_none()
            && p[..3]
                .iter()
                .all(|&bg| contrast(p[3], bg) >= rules::TEXT_CONTRAST)
            && contrast(p[4], p[5]) >= rules::TEXT_CONTRAST
            && contrast(p[4], p[0]) >= rules::ACCENT_CONTRAST,
    )?;
    Ok(p)
}

fn style(lines: &[&str]) -> io::Result<Style> {
    let &[day, night, shape] = lines else {
        return Err(invalid("expected a style"));
    };
    let parts: Vec<_> = shape.split('\t').collect();
    let &["shape", radius, border] = parts.as_slice() else {
        return Err(invalid("shape row"));
    };
    Ok(Style {
        enabled: 1,
        light: palette(day, "light")?,
        dark: palette(night, "dark")?,
        radius: number(radius, rules::MAX_RADIUS as u32)?,
        border: number(border, rules::MAX_BORDER as u32)?,
    })
}

pub(super) fn parse(kind: Kind, source: &[u8]) -> io::Result<Entry> {
    require(source.len() <= LIMIT)?;
    let document = std::str::from_utf8(source)
        .map_err(|_| invalid("invalid UTF-8"))?
        .replace("\r\n", "\n");
    require(document.ends_with('\n') && !document.contains('\r'))?;
    let mut rows = document.split_terminator('\n');
    let fields: Vec<_> = rows.next().unwrap_or_default().split('\t').collect();
    let &[tag, id, version, name] = fields.as_slice() else {
        return Err(invalid("extension header"));
    };
    require(
        (1..=rules::MAX_ID).contains(&id.len())
            && id.as_bytes()[0].is_ascii_lowercase()
            && id
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-'),
    )?;
    let version = number(version, rules::MAX_VERSION as u32)?;
    require(
        version > 0
            && (1..=rules::MAX_NAME).contains(&name.chars().count())
            && name.trim() == name
            && name.chars().all(valid_name),
    )?;
    let lines: Vec<_> = rows.take(rules::LAYOUT_MODES.len() + 1).collect();
    require((1..=rules::LAYOUT_MODES.len()).contains(&lines.len()))?;
    let (style, layout) = match (kind, tag) {
        (Kind::Layout, rules::LAYOUT_TAG) => (None, layout(&lines)?),
        (Kind::Style, rules::STYLE_TAG) => (Some(style(&lines)?), Layout::default()),
        _ => return Err(invalid("wrong extension type")),
    };
    Ok(Entry {
        id: id.into(),
        version,
        name: name.into(),
        style,
        layout,
        document,
    })
}
