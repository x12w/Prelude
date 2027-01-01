//! The same script module that native keyboards compile, without a Cargo build.
#![allow(dead_code)]
#[path = "../../engine/decoder/src/keys.rs"]
mod keys;
#[path = "../../platforms/src/script_rules.rs"]
mod script_rules;
#[path = "../../platforms/src/scripts.rs"]
mod scripts;

use std::io::{self, BufRead, Write};

fn main() -> io::Result<()> {
    let mut out = io::BufWriter::new(io::stdout().lock());
    for row in io::stdin().lock().lines() {
        let line = row?;
        let (op, text) = line.split_once('\t').unwrap();
        let result = match op {
            "ja" | "ko" => scripts::compose(op, text),
            "ks" => scripts::fold("ko", text),
            "nb" => {
                let key = text.as_bytes()[0];
                let mut near = keys::NEAR[(key - b'a') as usize]
                    .chars()
                    .collect::<Vec<_>>();
                near.sort_unstable();
                let ordered = keys::alphabetical_neighbours(key);
                assert_eq!(near.into_iter().collect::<String>(), ordered);
                ordered.to_owned()
            }
            "ds" => {
                let pair = text.as_bytes();
                let d = keys::key_distance(pair[0] as char, pair[1] as char);
                (4.0 * d * d).round().to_string()
            }
            "t9" => keys::t9(text),
            _ => panic!("unknown test operation {op}"),
        };
        writeln!(out, "{result}")?;
    }
    out.flush()
}
