//! Optional 16×16 preview for VGA consoles with no CJK font. Two pixels
//! fit in one text cell. Never load a kernel font or change the console
//! mapping. Other terminals render normal text at their own font size.
use crate::protocol::Frame;
use flate2::read::GzDecoder;
use std::{
    env, fs,
    io::{BufRead, BufReader, Read},
    path::PathBuf,
};

const LIMIT: u64 = 5 * 1024 * 1024;
pub const HEIGHT: usize = 9;
type Glyph = [u16; 16];

pub struct Font(Vec<Glyph>);

impl Font {
    pub fn load() -> Option<Self> {
        let path = match env::var_os("PRELUDE_CONSOLE_FONT") {
            Some(path) => PathBuf::from(path),
            None => env::current_exe()
                .ok()?
                .parent()?
                .join("../share/prelude/console/unifont.hex.gz"),
        };
        let meta = fs::metadata(&path).ok()?;
        if !meta.is_file() || meta.len() > LIMIT {
            return None;
        }
        let input = fs::File::open(&path).ok()?.take(LIMIT);
        if path.extension().is_some_and(|s| s == "gz") {
            Self::parse(GzDecoder::new(input))
        } else {
            Self::parse(input)
        }
    }

    fn parse(reader: impl Read) -> Option<Self> {
        let mut reader = BufReader::new(reader.take(LIMIT + 1));
        let mut table = vec![[0; 16]; 65536];
        let mut line = String::new();
        while reader.read_line(&mut line).ok()? > 0 {
            let (key, hex) = line.trim_end().split_once(':')?;
            if key.len() != 4 || !hex.is_ascii() {
                return None;
            }
            let c = u16::from_str_radix(key, 16).ok()?;
            match hex.len() {
                32 => {} // half-width characters are drawn as text
                64 => {
                    for (n, row) in table[usize::from(c)].iter_mut().enumerate() {
                        *row = u16::from_str_radix(&hex[n * 4..n * 4 + 4], 16).ok()?;
                    }
                }
                _ => return None,
            }
            line.clear();
        }
        (reader.into_inner().limit() > 0).then_some(Self(table))
    }

    fn glyph(&self, c: char) -> Option<&Glyph> {
        self.0.get(c as usize).filter(|g| **g != [0; 16])
    }

    /// Keep whole candidates together. A missing glyph or a selected word
    /// wider than the console falls back to the precise U+ notation.
    pub fn preview(&self, f: &Frame, cells: usize, selected: &str) -> Option<Vec<String>> {
        let mut rows = vec![String::new(); HEIGHT];
        let mut used = 0;
        for (i, item) in f.candidates.iter().enumerate().skip(f.highlighted) {
            let width = item.text.chars().count() * 17 + 1;
            if width < 18 || used + width > cells {
                break;
            }
            let Some(word) = item
                .text
                .chars()
                .map(|c| self.glyph(c))
                .collect::<Option<Vec<_>>>()
            else {
                break;
            };
            let active = i == f.highlighted;
            let style = if active { selected } else { "" };
            let label = if active {
                format!("> {} <", i + 1)
            } else {
                (i + 1).to_string()
            };
            let reset = if style.is_empty() { "" } else { "\x1b[0m" };
            rows[0].push_str(&format!("{style}{label:^width$}{reset}"));
            for (y, row) in rows.iter_mut().skip(1).enumerate() {
                row.push_str(style);
                row.push(' ');
                for g in &word {
                    for x in (0..16).rev() {
                        row.push(match ((g[y * 2] >> x) & 1, (g[y * 2 + 1] >> x) & 1) {
                            (1, 0) => '▀',
                            (0, 1) => '▄',
                            (1, 1) => '█',
                            _ => ' ',
                        });
                    }
                    row.push(' ');
                }
                row.push_str(reset);
            }
            used += width;
        }
        (used != 0).then_some(rows)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_fixed_size_bmp_rows_can_be_drawn() {
        let text = format!("4F60:{}\n", "1F82".repeat(16));
        let font = Font::parse(text.as_bytes()).unwrap();
        assert_eq!(font.glyph('你'), Some(&[0x1f82; 16]));
        assert_eq!(font.glyph('☃'), None);
        assert_eq!(font.glyph('🍚'), None);
        assert!(Font::parse(&b"4F60:bad\n"[..]).is_none());
        assert!(Font::parse(&b"4F60:\x1b[0m\n"[..]).is_none());
    }
}
