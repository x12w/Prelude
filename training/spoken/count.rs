//! Count only reviewed expressions. Output is a sequence of integer counts
//! in the same order as the input list, never arbitrary strings or messages.
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufRead, BufReader};

#[derive(Default)]
struct Node {
    next: HashMap<char, usize>,
    last: usize,
    seen: u32,
    starts: u32,
    whole: u32,
}

fn main() -> io::Result<()> {
    let args: Vec<_> = std::env::args_os().collect();
    // PSR1 keeps its original three-character minimum. PDL1 can also
    // compare competing two-character acknowledgements with the same code.
    let minimum = match args.get(3) {
        None => 3,
        Some(arg) if arg == "--brief" => 2,
        _ => return Err(io::Error::other("expected --brief")),
    };
    let mut nodes = vec![Node::default()];
    let mut rows = vec![];
    let mut heads = vec![0; 65536];
    for line in BufReader::new(File::open(&args[1])?).lines() {
        let text = line?;
        let mut pair = text.chars();
        let han = pair.next().unwrap() as usize;
        let head = pair.next().unwrap() as u8;
        assert!(head.is_ascii_lowercase());
        heads[han] = head;
    }
    let mut codes = HashMap::new();
    for row in io::stdin().lock().lines() {
        let text = row?;
        let (word, key) = text.split_once('\t').unwrap();
        let mut at = 0;
        let mut path = vec![];
        for ch in word.chars() {
            let i = nodes.len();
            at = *nodes[at].next.entry(ch).or_insert(i);
            if at == i {
                nodes.push(Node::default());
            }
            path.push(at);
        }
        let nine: Vec<u8> = key.bytes().map(digit).collect();
        codes.insert(key.as_bytes().to_vec(), 0u32);
        codes.insert(nine.clone(), 0u32);
        rows.push((path, key.to_owned(), nine));
    }
    let mut line = String::new();
    let mut chars = vec![];
    let mut initials = vec![];
    let mut nine = vec![];
    let mut number = 0;
    let mut reader = BufReader::new(File::open(&args[2])?);
    while reader.read_line(&mut line)? > 0 {
        number += 1;
        chars.clear();
        chars.extend(line.chars().filter(|c| !c.is_whitespace()));
        for (index, &ch) in chars.iter().enumerate() {
            if index == 0 || ch == '，' {
                let start = if index == 0 { 0 } else { index + 1 };
                let clause = chars[start..].split(|&c| c == '，').next().unwrap();
                if (minimum..=12).contains(&clause.len()) {
                    initials.clear();
                    nine.clear();
                    for c in clause {
                        let head = heads.get(*c as usize).copied().unwrap_or(0);
                        initials.push(head);
                        nine.push(digit(head));
                    }
                    for key in [&initials, &nine] {
                        if let Some(n) = codes.get_mut(key) {
                            *n += 1;
                        }
                    }
                }
            }
            let mut at = 0;
            let start = index == 0 || chars[index - 1] == '，';
            for (i, c) in chars[index..].iter().enumerate() {
                match nodes[at].next.get(c) {
                    Some(&id) => at = id,
                    None => break,
                }
                let node = &mut nodes[at];
                // Each utterance votes once, even for repeated exclamations.
                if node.last != number {
                    node.last = number;
                    node.seen += 1;
                    if start {
                        node.starts += 1;
                        if chars.get(index + i + 1).is_none_or(|&v| v == '，') {
                            node.whole += 1;
                        }
                    }
                }
            }
        }
        line.clear();
    }
    eprintln!("{number} train messages, {} prefix nodes", nodes.len());
    for (path, key, nine) in rows {
        let end = &nodes[*path.last().unwrap()];
        print!(
            "{} {} {} {} {}",
            end.seen,
            end.starts,
            end.whole,
            codes[key.as_bytes()],
            codes[&nine]
        );
        for id in path {
            print!(" {}", nodes[id].seen);
        }
        println!();
    }
    Ok(())
}

fn digit(c: u8) -> u8 {
    if c.is_ascii_lowercase() {
        include_bytes!("../../prediction/t9.txt")[(c - b'a') as usize]
    } else {
        0
    }
}
