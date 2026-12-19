//! Find held-out targets appearing anywhere inside a training clause.
//! Print indices only. Do not store text from the training stream.
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, BufRead, BufReader};

fn main() -> io::Result<()> {
    let mut lookup = HashMap::<u64, Vec<(Vec<u8>, usize)>>::new();
    let mut paths = std::env::args_os().skip(1).peekable();
    let short = paths.peek().is_some_and(|s| s == "--short");
    if short {
        paths.next();
    }
    let min_bytes = if short { 9 } else { 21 };
    let prefix_len = min_bytes.min(18);
    // The first three or six Han characters form a filter. Compare full bytes on
    // every hit, so collisions can only affect speed.
    let prefix = |s: &[u8]| {
        s[..prefix_len].chunks_exact(3).fold(0u64, |k, ch| {
            (k << 10) ^ ((ch[1] as u64 & 63) << 6) ^ ch[2] as u64
        })
    };
    for (i, line) in io::stdin().lock().lines().enumerate() {
        let text = line?;
        assert!(text.len() >= min_bytes && text.chars().all(|c| ('一'..='鿿').contains(&c)));
        lookup
            .entry(prefix(text.as_bytes()))
            .or_default()
            .push((text.into_bytes(), i));
    }
    let mut seen = HashSet::new();
    for name in paths {
        let mut reader = BufReader::new(File::open(name)?);
        let mut line = String::new();
        while reader.read_line(&mut line)? != 0 {
            line.retain(|c| !c.is_whitespace());
            assert!(line.chars().all(|c| c.len_utf8() == 3));
            let mut text = line.as_bytes();
            while text.len() >= min_bytes {
                if let Some(bucket) = lookup.get(&prefix(text)) {
                    for (word, id) in bucket {
                        if text.starts_with(word) && seen.insert(*id) {
                            println!("{id}");
                        }
                    }
                }
                text = &text[3..];
            }
            line.clear();
        }
    }
    Ok(())
}
