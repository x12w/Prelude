//! Encode approved outputs and input characters as integers. A row contains
//! the next dictionary token and, where available, a short spoken ending.
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader, BufWriter, Write};
use std::path::Path;

const WINDOW: usize = 16;
fn main() -> io::Result<()> {
    let args = std::env::args_os().collect::<Vec<_>>();
    let root = Path::new(&args[1]);
    let labels = std::fs::read_to_string(root.join("labels"))?;
    let vocab = labels
        .lines()
        .enumerate()
        .map(|(i, w)| (w, i as u16 + 2))
        .collect::<HashMap<_, _>>();
    assert_eq!(vocab.len(), 12286);
    let mut chars = vec![1; 65536];
    for (&w, &id) in &vocab {
        if w.len() == 3 {
            chars[w.chars().next().unwrap() as usize] = id;
        }
    }
    for (i, file) in args[2..].iter().enumerate() {
        let mut out = BufWriter::new(File::create(root.join(format!("{i}.ids")))?);
        let mut f = BufReader::new(File::open(file)?);
        let mut line = String::new();
        let mut rows = 0;
        while f.read_line(&mut line)? > 0 {
            // One training example per clause. No label or state crosses
            // a speaker change, comma or the end of a message.
            for clause in line.trim().split('，') {
                let clause = clause.trim();
                let mut n = 0;
                let mut row = [[0u16; 3]; WINDOW];
                let total = clause.bytes().filter(|&b| b != b' ').count() / 3;
                if total < 2 {
                    continue;
                }
                let start = total.saturating_sub(WINDOW + 1);
                let mut text = [0u8; 3 * (WINDOW + 1)];
                for word in clause.split_whitespace() {
                    for (pos, ch) in word.char_indices() {
                        if n >= start {
                            let p = n - start;
                            text[3 * p..][..3].copy_from_slice(&word.as_bytes()[pos..pos + 3]);
                            if p > 0 {
                                let id = vocab.get(&word[pos..]).copied().unwrap_or(0);
                                // PLG1 predicts indices 2..size-1. Inside a
                                // word, downweight the remaining characters.
                                row[p - 1][1] = if pos > 0 && id > 0 { id | 0x8000 } else { id };
                            }
                            if p < WINDOW {
                                row[p][0] = chars[ch as usize];
                            }
                        }
                        n += 1;
                    }
                }
                let len = n - start;
                for size in 2..=4.min(len - 1) {
                    let suffix = std::str::from_utf8(&text[3 * (len - size)..3 * len]).unwrap();
                    if let Some(&id) = vocab.get(suffix) {
                        row[len - size - 1][2] = id;
                    }
                }
                if row.iter().all(|r| r[1] == 0 && r[2] == 0) {
                    continue;
                }
                for id in row.into_iter().flatten() {
                    out.write_all(&id.to_le_bytes())?;
                }
                rows += 1;
            }
            line.clear();
        }
        out.flush()?;
        eprintln!("stream {i}: {rows} encoded clauses");
    }
    Ok(())
}
