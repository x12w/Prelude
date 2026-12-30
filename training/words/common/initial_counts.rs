//! Read PXT words and their letter initials from the compiler. Emit one
//! byte of aggregate evidence per input row. No training text is exported.
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Write};

fn bucket(count: u32, limits: [u32; 3]) -> u8 {
    limits.partition_point(|&x| x <= count) as u8
}

fn main() -> io::Result<()> {
    let mut files = std::env::args_os().skip(1);
    let mut initial = [0u8; 65536];
    for row in BufReader::new(File::open(files.next().expect("lexicon path"))?).lines() {
        let row = row?;
        let mut fields = row.split('\t');
        let text = fields.next().unwrap();
        let sound = fields.next().expect("lexicon reading");
        if text.chars().count() == 1 {
            let c = text.chars().next().unwrap() as usize;
            if c < initial.len() && initial[c] == 0 {
                initial[c] = sound.as_bytes()[0] - b'a' + 1;
            }
        }
    }
    let mut vocab = HashMap::<u128, u32>::new();
    let mut keys = Vec::new();
    for row in io::stdin().lock().lines() {
        let row = row?;
        let (word, code) = row.split_once('\t').expect("word and initials");
        assert!((3..=6).contains(&code.len()) && word.chars().count() == code.len());
        assert!(code.bytes().all(|c| c.is_ascii_lowercase()));
        let token = word.chars().fold(0u128, |k, c| (k << 16) | c as u128);
        let index = code
            .bytes()
            .fold(0usize, |k, c| (k << 5) | (c - b'a' + 1) as usize);
        vocab.insert(token, 0);
        keys.push((token, index, code.len()));
    }
    // At most five 5-bit initials. Long codes are too sparse for a useful
    // conversation prior. Non-Han characters reset both sliding windows.
    let mut activity = vec![0u32; 1 << 25];
    for path in files {
        for line in BufReader::new(File::open(path)?).lines() {
            let (mut word, mut code, mut run) = (0u128, 0usize, 0usize);
            for c in line?.split_whitespace().flat_map(str::chars) {
                if !('一'..='鿿').contains(&c) {
                    run = 0;
                    continue;
                }
                word = (word << 16) | c as u128;
                code = (code << 5) | initial[c as usize] as usize;
                run += 1;
                for n in 3..=run.min(6) {
                    if n <= 5 {
                        activity[code & ((1 << (5 * n)) - 1)] += 1;
                    }
                    if let Some(count) = vocab.get_mut(&(word & ((1u128 << (16 * n)) - 1))) {
                        *count += 1;
                    }
                }
            }
        }
    }
    let mut out = io::BufWriter::new(io::stdout().lock());
    for (word, key, n) in keys {
        let seen = bucket(vocab[&word], [2, 12, 64]);
        let ambiguity = match n {
            3 => bucket(activity[key], [1800, 7500, 25000]),
            4 => bucket(activity[key], [180, 650, 3600]),
            5 => bucket(activity[key], [30, 140, 620]),
            _ => 0,
        };
        out.write_all(&[seen | ambiguity << 2])?;
    }
    out.flush()
}
