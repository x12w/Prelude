//! Character backoff. WX01 is shared with Android SentencePrior, WX05 is
//! trained on the desktop. Each beam state carries only its last four rows.
use super::data::invalid;
use std::fs::File;
use std::io::{self, BufReader, Read};
use std::path::Path;

#[derive(Clone, Copy, Default)]
struct Node {
    first: u32,
    id: u16,
    cost: u8,
    backoff: u8,
}

#[derive(Clone, Copy, Default)]
pub(super) struct History([u32; 4]);

pub(super) struct Model {
    ids: Vec<u16>,
    levels: Vec<Vec<Node>>,
}

impl Model {
    pub(super) fn load(path: &Path) -> io::Result<Self> {
        let mut reader = BufReader::new(File::open(path)?);
        let mut header = [0; 4];
        reader.read_exact(&mut header)?;
        let order = match &header {
            b"WX01" => 3,
            b"WX05" => 5,
            _ => return Err(invalid("unknown character model")),
        };
        let mut counts = Vec::new();
        for &limit in [8191, 1_000_000, 3_000_000, 2_000_000, 1_000_000]
            .iter()
            .take(order)
        {
            reader.read_exact(&mut header)?;
            let n = u32::from_be_bytes(header) as usize;
            if n == 0 || n > limit {
                return Err(invalid("bad character model size"));
            }
            counts.push(n);
        }
        let mut ids = vec![0u16; 0xa000 - 0x4e00];
        let mut levels: Vec<Vec<Node>> = Vec::new();
        for level in 0..order {
            // Zero is the empty history. An extra sentinel terminates the last row.
            let mut nodes = Vec::with_capacity(counts[level] + 2);
            nodes.push(Node::default());
            let mut first = 1u32;
            let mut buf = [0u8; 6];
            let last = level + 1 == order;
            for i in 1..=counts[level] {
                reader.read_exact(&mut buf[..if last { 3 } else { 6 }])?;
                let id = u16::from_be_bytes([buf[0], buf[1]]);
                if level == 0 {
                    if !(0x4e00..0xa000).contains(&id) || ids[id as usize - 0x4e00] != 0 {
                        return Err(invalid("bad character vocabulary"));
                    }
                    ids[id as usize - 0x4e00] = i as u16;
                } else if id == 0 || id as usize > counts[0] {
                    return Err(invalid("unknown character id"));
                }
                nodes.push(Node {
                    first,
                    id,
                    cost: buf[2],
                    backoff: buf[5],
                });
                first = first
                    .checked_add(u16::from_be_bytes([buf[3], buf[4]]) as u32)
                    .ok_or_else(|| invalid("character offsets overflow"))?;
            }
            if !last && first as usize != counts[level + 1] + 1 {
                return Err(invalid("incorrect child count"));
            }
            nodes.push(Node {
                first,
                ..Node::default()
            });
            if level > 0 {
                for pair in levels[level - 1][1..].windows(2) {
                    let range = pair[0].first as usize..pair[1].first as usize;
                    if nodes[range].windows(2).any(|pair| pair[0].id >= pair[1].id) {
                        return Err(invalid("unsorted character model"));
                    }
                }
            }
            levels.push(nodes);
        }
        if reader.read(&mut header)? != 0 {
            return Err(invalid("trailing character data"));
        }
        Ok(Self { ids, levels })
    }

    pub(super) fn order(&self) -> usize {
        self.levels.len()
    }

    fn id(&self, c: char) -> u16 {
        self.ids
            .get((c as usize).wrapping_sub(0x4e00))
            .copied()
            .unwrap_or(0)
    }

    fn children(&self, level: usize, row: u32) -> (usize, &[Node]) {
        let index = &self.levels[level][row as usize..];
        let first = index[0].first as usize;
        (
            first,
            &self.levels[level + 1][first..index[1].first as usize],
        )
    }

    fn advance(&self, history: &mut History, ch: char) -> i32 {
        let id = self.id(ch);
        if id == 0 {
            *history = History::default();
            return 224;
        }
        let mut next = History::default();
        next.0[0] = id as u32;
        let mut cost = self.levels[0][id as usize].cost as i32;
        for (level, &row) in history.0.iter().take(self.order() - 1).enumerate() {
            if row == 0 {
                break;
            }
            let (first, children) = self.children(level, row);
            if let Ok(i) = children.binary_search_by_key(&id, |r| r.id) {
                cost = children[i].cost as i32;
                if level + 2 < self.order() {
                    next.0[level + 1] = (first + i) as u32;
                }
            } else {
                cost += self.levels[level][row as usize].backoff as i32;
            }
        }
        *history = next;
        cost
    }

    pub(super) fn score(&self, mut state: History, word: &str) -> (History, f32) {
        let cost: i32 = word.chars().map(|ch| self.advance(&mut state, ch)).sum();
        (state, -(cost as f32) / 16.)
    }

    pub(super) fn history(&self, context: &str) -> History {
        let start = context
            .char_indices()
            .rev()
            .nth(self.order() - 2)
            .map_or(0, |x| x.0);
        self.score(History::default(), &context[start..]).0
    }

    pub(super) fn followers(&self, state: History, k: usize) -> Vec<(char, f32)> {
        let mut keys = Vec::new();
        for (level, &row) in state.0.iter().take(self.order() - 1).enumerate() {
            if row == 0 {
                break;
            }
            for node in self.children(level, row).1 {
                keys.push(node.id);
            }
        }
        keys.sort_unstable();
        keys.dedup();
        let mut result: Vec<_> = keys
            .into_iter()
            .map(|id| {
                let ch = char::from_u32(self.levels[0][id as usize].id as u32).unwrap();
                let mut hist = state;
                (ch, -(self.advance(&mut hist, ch) as f32) / 16.)
            })
            .collect();
        result.sort_by(|a, b| b.1.total_cmp(&a.1));
        result.truncate(k);
        result
    }
}
