//! Mixed QWERTY/T9 input. The CNN scores syllable boundaries, the trie
//! constrains every step and PIN1 chooses only characters with that reading.
//! Neither the encoder nor this cache retains input or editor context.
use super::{
    data::{invalid, read_blob, Trie},
    dialogue::crc32,
    initials::{self, Initials},
    network::{floats, Adapter, Projection},
    spelling::VOCAB,
    Choice, Resources,
};
use std::{
    collections::HashMap,
    io,
    path::{Path, PathBuf},
    sync::OnceLock,
};

const WIDTH: usize = 64;
const KEYS: usize = 642;
const STRIDE: usize = 16;
const DILATION: [usize; 6] = [1, 1, 2, 1, 3, 2];

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Input {
    Letters,
    Digits,
    RankedDigits,
}

pub(super) struct KeySource {
    path: PathBuf,
    model: OnceLock<Option<Keys>>,
}

struct Keys {
    // The desktop spelling profile already owns this encoder. On iOS only
    // unpack it on demand, using the memory-saving int8 projections.
    mobile: Option<Initials>,
    adapter: Adapter,
    ids: Vec<u16>,
    syllables: HashMap<String, usize>,
    allowed: Vec<Vec<usize>>,
    table: Vec<f32>,
    layers: Vec<Projection>,
    head: Projection,
}

struct Split {
    // Absolute key offsets. Mixed initials cannot be recovered by
    // counting characters in the displayed prediction.
    starts: u64,
    tokens: Vec<usize>,
    legal: Vec<usize>,
    kind: usize,
    probability: f32,
    confidence: f32,
}

impl Keys {
    fn load(path: &Path, trie: &Trie, desktop: Option<&Initials>) -> io::Result<Self> {
        let bytes = read_blob(path, 1 << 20)?;
        let (header, mut r) = bytes
            .split_at_checked(16)
            .ok_or_else(|| invalid("short PDK1"))?;
        let value = |i: usize| u32::from_le_bytes(header[i..i + 4].try_into().unwrap());
        if &header[..4] != b"PDK1" || value(4) != crc32(&bytes[8..]) {
            return Err(invalid("bad PDK1 checksum"));
        }
        let (names, rest) = r
            .split_at_checked(value(12) as usize)
            .ok_or_else(|| invalid("short PDK1 keys"))?;
        r = rest;
        let names = std::str::from_utf8(names).map_err(|_| invalid("bad PDK1 keys"))?;
        let mut syllables = HashMap::new();
        for (i, name) in names.split(',').enumerate() {
            if i < 8 {
                if name.as_bytes() != [b'2' + i as u8] {
                    return Err(invalid("bad PDK1 digits"));
                }
            } else {
                let p = name
                    .strip_prefix('+')
                    .ok_or_else(|| invalid("bad PDK1 token"))?;
                if i >= KEYS
                    || !(1..=6).contains(&p.len())
                    || !(p.bytes().all(|b| b.is_ascii_lowercase())
                        || p.bytes().all(|b| (b'2'..=b'9').contains(&b)))
                    || syllables.insert(p.to_owned(), 26 + i).is_some()
                {
                    return Err(invalid("invalid or duplicate PDK1 syllable"));
                }
            }
        }
        if syllables.len() != KEYS - 8 {
            return Err(invalid("missing PDK1 syllables"));
        }
        let compact = desktop.is_none_or(|m| m.compact);
        let mobile = if desktop.is_none() {
            Some(Initials::compact(&path.with_file_name("initials.bin"))?)
        } else {
            None
        };
        let encoder = desktop.or(mobile.as_ref()).unwrap();
        let mut ids = vec![0u16; 0xa000 - 0x4e00];
        let mut alphabet = Vec::with_capacity(2 * (VOCAB - 1));
        for (i, &ch) in encoder.labels.iter().enumerate().skip(1) {
            let slot = &mut ids[ch as usize - 0x4e00];
            if *slot != 0 {
                return Err(invalid("duplicate PIN1 label"));
            }
            *slot = i as u16;
            alphabet.extend_from_slice(&(ch as u16).to_le_bytes());
        }
        if crc32(&alphabet) != value(8) {
            return Err(invalid("different PIN1 alphabet"));
        }
        // The last six lists further restrict zh/ch/sh and 94/24/74.
        let mut allowed = vec![Vec::new(); 26 + KEYS + 6];
        for (child, sy) in trie.children(0) {
            let (py, num) = (&trie.syllables[sy as usize], &trie.digits[sy as usize]);
            let first = (py.as_bytes()[0] - b'a') as usize;
            let digit = 26 + (num.as_bytes()[0] - b'2') as usize;
            for (word, _) in trie.words(child) {
                let mut chars = word.chars();
                let Some(ch) = chars.next() else { continue };
                if chars.next().is_some() {
                    continue;
                }
                let Some(&id) = ids
                    .get((ch as usize).wrapping_sub(0x4e00))
                    .filter(|&&v| v != 0)
                else {
                    continue;
                };
                allowed[first].push(id as usize);
                allowed[digit].push(id as usize);
                for code in [py, num] {
                    if let Some(&p) = syllables.get(code) {
                        allowed[p].push(id as usize);
                    }
                }
                if let Some(index) = ["zh", "ch", "sh"]
                    .iter()
                    .position(|prefix| py.starts_with(prefix))
                {
                    allowed[26 + KEYS + index].push(id as usize);
                    allowed[26 + KEYS + 3 + index].push(id as usize);
                }
            }
        }
        for row in &mut allowed {
            row.sort_unstable();
            row.dedup();
        }
        let adapter = Adapter::read(&mut r, KEYS, compact)?;
        let table = floats(&mut r, 35 * WIDTH)?;
        let mut layers = Vec::new();
        for _ in DILATION {
            layers.push(Projection::read(&mut r, WIDTH, 3 * WIDTH, true, compact)?);
        }
        let head = Projection::read(&mut r, STRIDE, WIDTH, true, compact)?;
        if !r.is_empty() {
            return Err(invalid("extra PDK1 data"));
        }
        Ok(Self {
            mobile,
            adapter,
            ids,
            syllables,
            allowed,
            table,
            layers,
            head,
        })
    }

    fn logits(&self, keys: &str, nine: bool) -> Vec<f32> {
        let n = keys.len();
        let mut state = Vec::with_capacity(n * WIDTH);
        for b in keys.bytes() {
            let id = if nine { b - b'0' + 25 } else { b - b'a' + 1 };
            state.extend_from_slice(&self.table[id as usize * WIDTH..][..WIDTH]);
        }
        let mut neighbors = vec![0.; n * 3 * WIDTH];
        let mut delta = vec![0.; state.len()];
        for (layer, d) in self.layers.iter().zip(DILATION) {
            for (pos, row) in neighbors
                .as_chunks_mut::<{ 3 * WIDTH }>()
                .0
                .iter_mut()
                .enumerate()
            {
                for (i, slot) in row.as_chunks_mut::<WIDTH>().0.iter_mut().enumerate() {
                    let src = pos + i * d;
                    if src >= d && src - d < n {
                        slot.copy_from_slice(&state[(src - d) * WIDTH..][..WIDTH]);
                    } else {
                        slot.fill(0.);
                    }
                }
            }
            layer.run(&neighbors, &mut delta);
            for (x, &v) in state.iter_mut().zip(&delta) {
                *x += v.max(0.);
            }
        }
        let mut scores = vec![0.; n * STRIDE];
        self.head.run(&state, &mut scores);
        scores
    }

    fn split(&self, keys: &str, nine: bool) -> Option<Split> {
        let n = keys.len();
        let scores = self.logits(keys, nine);
        if scores.iter().any(|x| !x.is_finite()) {
            return None;
        }
        let mut modes = [0.; 4];
        let mut normalizer = 0.;
        let mut best = [f32::NEG_INFINITY; 41];
        let mut steps = [(0, 0, 0, false); 40];
        best[n] = 0.;
        for i in (0..n).rev() {
            let row = &scores[i * STRIDE..][..13];
            let max = row[..9].iter().copied().fold(f32::NEG_INFINITY, f32::max);
            normalizer += max + row[..9].iter().map(|v| (v - max).exp()).sum::<f32>().ln() - row[0];
            for (v, &x) in modes.iter_mut().zip(&row[9..]) {
                *v += x / n as f32;
            }
            for j in 1..9 {
                let size = if j <= 2 { j } else { j - 2 };
                let end = i + size;
                if end > n {
                    continue;
                }
                let score = row[j] - row[0] + best[end];
                if score <= best[i] {
                    continue;
                }
                let piece = &keys[i..end];
                let b = piece.as_bytes()[0];
                let (token, legal) = if j <= 2 {
                    if !nine && b"iuv".contains(&b) {
                        continue;
                    }
                    let token = if nine {
                        26 + (b - b'2') as usize
                    } else {
                        (b - b'a') as usize
                    };
                    let mut legal = token;
                    if j == 2 {
                        let Some(id) = ["zh", "ch", "sh", "94", "24", "74"]
                            .iter()
                            .position(|&s| piece == s)
                        else {
                            continue;
                        };
                        legal = 26 + KEYS + id;
                    }
                    (token, legal)
                } else if let Some(&id) = self.syllables.get(piece) {
                    (id, id)
                } else {
                    continue;
                };
                if !self.allowed[legal].is_empty() {
                    best[i] = score;
                    steps[i] = (end, token, legal, j <= 2);
                }
            }
        }
        if !best[0].is_finite() {
            return None;
        }
        let (mut tokens, mut legal) = (Vec::new(), Vec::new());
        let mut starts = 0u64;
        let (mut i, mut abbreviated, mut last) = (0, 0, false);
        while i < n {
            let (end, token, allowed, short) = steps[i];
            if end <= i || tokens.len() == 12 {
                return None;
            }
            starts |= 1 << i;
            tokens.push(token);
            legal.push(allowed);
            i = end;
            abbreviated += usize::from(short);
            last = short;
        }
        if tokens.len() < 3 {
            return None;
        }
        let kind = if abbreviated == 0 {
            0
        } else if abbreviated == tokens.len() {
            1
        } else if last && abbreviated == 1 {
            2
        } else {
            3
        };
        let probability = modes
            .iter()
            .map(|v| (v - modes[kind]).exp())
            .sum::<f32>()
            .recip();
        let confidence = (best[0] - normalizer) / n as f32;
        if !probability.is_finite() || !confidence.is_finite() {
            return None;
        }
        Some(Split {
            starts,
            tokens,
            legal,
            kind,
            probability,
            confidence,
        })
    }
}

impl KeySource {
    pub(super) fn prepare(&self, trie: &Trie, initials: Option<&Initials>) -> io::Result<()> {
        let model =
            super::data::optional(&self.path, true, |path| Keys::load(path, trie, initials))?;
        if model.is_none()
            && initials.is_none()
            && self.path.with_file_name("initials.bin").try_exists()?
        {
            return Err(invalid("unpaired initials model"));
        }
        let _ = self.model.set(model);
        Ok(())
    }

    pub(super) fn new(dir: &Path) -> Self {
        Self {
            path: dir.join("dialogue-keys.bin"),
            model: OnceLock::new(),
        }
    }

    /// Return the leading inserted sentence with its raw syllable offsets.
    /// A later dialogue pass may move it, so a list index is not sufficient.
    pub(super) fn supplement(
        &self,
        res: &Resources,
        keys: &str,
        context: &str,
        input: Input,
        exact: bool,
        out: &mut Vec<Choice>,
    ) -> Option<(String, u64)> {
        let n = keys.len();
        if !(3..=40).contains(&n)
            || keys.contains('\'')
            || keys.bytes().all(|b| b == keys.as_bytes()[0])
        {
            return None;
        }
        // The mobile digit-only encoder has already ranked one character
        // per key. Do not fill the same slots again with a second encoder.
        let nine = input != Input::Letters;
        let aligned = input == Input::RankedDigits
            && context.is_empty()
            && out
                .iter()
                .take(5)
                .any(|c| c.consumed == n && c.hint.is_empty() && c.text.chars().count() == n);
        let letters = !nine && !keys.contains(['a', 'e', 'i', 'o', 'u', 'v']);
        let short = initials::short(keys);
        if letters && (res.initials.is_some() || !short && !initials::accepts(keys)) {
            return None;
        }
        let model = self
            .model
            .get_or_init(|| Keys::load(&self.path, &res.trie, res.initials.as_deref()).ok())
            .as_ref()?;
        let encoder = res.initials.as_deref().or(model.mobile.as_ref())?;
        let split = if letters {
            let tokens: Vec<_> = keys.bytes().map(|b| (b - b'a') as usize).collect();
            Split {
                starts: (1 << n) - 1,
                legal: tokens.clone(),
                tokens,
                kind: 1,
                probability: 1.,
                confidence: 0.,
            }
        } else {
            let s = model.split(keys, nine)?;
            if s.probability < 0.25 || s.confidence < -0.7 {
                return None;
            }
            if s.kind == 1 && (!nine || aligned) {
                return None;
            }
            if aligned && n >= 7 && (s.probability < 0.78 || s.confidence < -0.24) {
                return None;
            }
            if s.kind == 0 || s.kind == 2 {
                if n <= 6 || s.probability < 0.55 || s.confidence < -0.30 {
                    return None;
                }
            } else if nine && (n <= 6 && s.probability < 0.85 || exact && s.probability < 0.46) {
                return None;
            }
            s
        };
        let mut input = context
            .trim_end()
            .chars()
            .rev()
            .take(8)
            .map(|ch| {
                model
                    .ids
                    .get((ch as usize).wrapping_sub(0x4e00))
                    .copied()
                    .unwrap_or(0) as usize
            })
            .take_while(|&id| id != 0)
            .collect::<Vec<_>>();
        input.reverse();
        input.extend(split.tokens.iter().map(|v| VOCAB + v));
        let allowed = split
            .legal
            .iter()
            .map(|&id| model.allowed[id].as_slice())
            .collect::<Vec<_>>();
        if allowed.iter().any(|v| v.is_empty()) {
            return None;
        }
        let extra = split
            .tokens
            .iter()
            .any(|&id| id >= 26)
            .then_some(&model.adapter);
        let weight = match split.kind {
            3 => 0.35,
            1 if allowed.len() <= 6 => 0.32,
            1 => 0.65,
            _ => 0.52,
        };
        let scores = encoder.convert(&res.model, context, &input, &allowed, extra, weight);
        let mut slot = match split.kind {
            1 if letters && n > 3 && !exact => 0,
            1 if nine && exact => 4,
            3 if exact => 3,
            0 | 2 => 2,
            _ => 1,
        };
        if aligned && n >= 7 {
            slot = slot.max(4);
        }
        let limit = match split.kind {
            0 => 2,
            2 => 3,
            _ => 5,
        };
        let mut opening = None;
        for (_, text) in scores.into_iter().take(limit) {
            if slot >= 5 || Choice::protect_single(out, n) {
                break;
            }
            if let Some(i) = out.iter().position(|v| v.text == text) {
                if i <= slot && out[i].consumed == n && out[i].hint.is_empty() {
                    slot = slot.max(i + 1);
                    continue;
                }
                out.remove(i);
            }
            let at = slot.min(out.len());
            out.insert(at, Choice::new(&text, n));
            if opening.is_none() {
                opening = Some((text, split.starts));
            }
            slot = at + 1;
        }
        opening
    }
}
