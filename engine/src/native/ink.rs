//! Desktop inference for the pinned Android HwCnn graph (platforms/ink.py).
//! Only the handwriting panel touches the model. No strokes survive a call.
use super::data;
use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::OnceLock,
};

type Forms = HashMap<String, char>;
const CLASS_COUNT: usize = 6763;
const SIDE: usize = 48;
const SS: usize = 3;
const RES: usize = SIDE * SS;
const MODEL_BYTES: usize = 3_248_317;

#[derive(Default)]
pub(super) struct Handwriting {
    file: PathBuf,
    network: OnceLock<Option<(Network, Forms)>>,
}

impl Handwriting {
    pub(super) fn new(dir: &Path) -> Self {
        Self {
            file: dir.join("ink.bin"),
            ..Self::default()
        }
    }

    pub(super) fn recognize(
        &self,
        raw: &[f32],
        forms: impl FnOnce() -> Forms,
    ) -> Option<Vec<char>> {
        let paths = paths(raw)?;
        let (model, forms) = self
            .network
            .get_or_init(|| {
                let bytes = data::read_blob(&self.file, MODEL_BYTES).ok()?;
                Some((Network::parse(&bytes)?, forms()))
            })
            .as_ref()?;
        let mut result = model.top(&paths);
        // Preserve the first candidate even when a rare composite is detected.
        if let Some(extra) = model.repeated(&paths, forms) {
            if result[0] != extra {
                result.retain(|v| *v != extra);
                result.insert(1, extra);
                result.truncate(12);
            }
        }
        Some(result)
    }
}

struct Layer {
    weights: Vec<i16>,
    bias: Vec<i32>,
    scale: Vec<f32>,
}

impl Layer {
    fn read(src: &mut &[u8], inputs: usize, channels: usize) -> Option<Self> {
        let mut take = |n: usize| {
            let (first, rest) = src.split_at(n);
            *src = rest;
            first
        };
        let bias = take(channels * 4)
            .as_chunks::<4>()
            .0
            .iter()
            .map(|b| i32::from_le_bytes(*b))
            .collect();
        let scale: Vec<_> = take(channels * 4)
            .as_chunks::<4>()
            .0
            .iter()
            .map(|b| f32::from_le_bytes(*b))
            .collect();
        if scale.iter().any(|s| !s.is_finite() || *s <= 0.) {
            return None;
        }
        let weights = take(channels * inputs)
            .iter()
            .map(|&v| v as i8 as i16)
            .collect();
        Some(Self {
            weights,
            bias,
            scale,
        })
    }

    fn apply(&self, input: &[i16], out: &mut [i16], zero: i16) {
        // Widen before accumulation. Maximum dot product is 2304*128*255.
        // Keeping contiguous i16 rows permits vectorization on x86 and arm64.
        let rows = self.weights.chunks_exact(input.len());
        for (((value, weight), &bias), &scale) in
            out.iter_mut().zip(rows).zip(&self.bias).zip(&self.scale)
        {
            let sum = input
                .iter()
                .zip(weight)
                .map(|(&x, &y)| i32::from(x) * i32::from(y))
                .sum::<i32>();
            let q = (sum.saturating_add(bias) as f32 * scale).round_ties_even();
            *value = (q + f32::from(zero)).clamp(0., 255.) as i16;
        }
    }

    fn conv(&self, input: &[i16], side: usize) -> Vec<i16> {
        let inputs = input.len() / (side * side);
        let outputs = self.bias.len();
        let mut result = vec![0; side * side * outputs];
        let mut patch = vec![0; 9 * inputs];
        for (i, out) in result.chunks_exact_mut(outputs).enumerate() {
            let (x, y) = (i % side, i / side);
            let left = x.saturating_sub(1);
            let len = ((x + 2).min(side) - left) * inputs;
            if x == 0 || x + 1 == side || y == 0 || y + 1 == side {
                patch.fill(0);
            }
            for row in y.saturating_sub(1)..(y + 2).min(side) {
                let beg = (row * side + left) * inputs;
                let dst = ((row + 1 - y) * 3 + left + 1 - x) * inputs;
                patch[dst..dst + len].copy_from_slice(&input[beg..beg + len]);
            }
            self.apply(&patch, out, 0);
        }
        result
    }
}

struct Network {
    chars: Vec<char>,
    conv: Vec<Layer>,
    hidden: Layer,
    logits: Layer,
}

impl Network {
    fn parse(bytes: &[u8]) -> Option<Self> {
        // All layer sizes and class widths are fixed by PHC1, never file supplied.
        if bytes.len() != MODEL_BYTES || &bytes[..4] != b"PHC1" {
            return None;
        }
        let (labels, mut src) = bytes[4..].split_at(CLASS_COUNT * 3);
        let chars: Vec<_> = std::str::from_utf8(labels).ok()?.chars().collect();
        if chars.len() != CLASS_COUNT || !chars.iter().all(|&v| matches!(v, '一'..='鿿')) {
            return None;
        }
        let mut conv = Vec::new();
        let mut channels = 1;
        for output in [32, 32, 64, 64, 128, 128, 256, 256] {
            conv.push(Layer::read(&mut src, channels * 9, output)?);
            channels = output;
        }
        let hidden = Layer::read(&mut src, 1024, 256)?;
        let logits = Layer::read(&mut src, 256, CLASS_COUNT)?;
        src.is_empty().then_some(Self {
            chars,
            conv,
            hidden,
            logits,
        })
    }

    fn scores(&self, paths: &[Stroke]) -> Vec<i16> {
        let mut x = raster(paths);
        let mut side = SIDE;
        for (layer, block) in self.conv.as_chunks::<2>().0.iter().enumerate() {
            for l in block {
                x = l.conv(&x, side);
            }
            if layer < 3 {
                let channels = x.len() / (side * side);
                let mut dst = 0;
                for y in (0..side).step_by(2) {
                    for j in (0..side).step_by(2) {
                        let src = (y * side + j) * channels;
                        for ch in 0..channels {
                            let a = src + ch;
                            let b = a + side * channels;
                            x[dst] = x[a].max(x[a + channels]).max(x[b]).max(x[b + channels]);
                            dst += 1;
                        }
                    }
                }
                x.truncate(dst);
                side /= 2;
            }
        }
        // 6x6x256 -> 2x2x256 average pool, then flatten in NCHW order.
        let mut pooled = [0; 1024];
        for (i, v) in pooled.iter_mut().enumerate() {
            let mut sum = 0;
            let base = (i % 2) * 3 + ((i / 2) % 2) * 18;
            for y in 0..3 {
                for j in 0..3 {
                    sum += x[(base + y * 6 + j) * 256 + i / 4];
                }
            }
            *v = (sum + 4) / 9;
        }
        let mut emb = [0; 256];
        self.hidden.apply(&pooled, &mut emb, 0);
        let mut out = vec![0; CLASS_COUNT];
        self.logits.apply(&emb, &mut out, 205);
        out
    }

    fn top(&self, paths: &[Stroke]) -> Vec<char> {
        let scores = self.scores(paths);
        let mut order: Vec<_> = (0..scores.len()).collect();
        let key = |&i: &usize| (-scores[i], i);
        order.select_nth_unstable_by_key(12, key);
        order.truncate(12);
        order.sort_unstable_by_key(key);
        order.iter().map(|&i| self.chars[i]).collect()
    }

    // Same conservative component fallback as Android HwCnn.suggestRepeated.
    fn repeated(&self, paths: &[Stroke], forms: &Forms) -> Option<char> {
        if forms.is_empty() || !(6..=60).contains(&paths.len()) {
            return None;
        }
        let (left, right) = bounds(paths, 0);
        let (top, bottom) = bounds(paths, 1);
        let (w, h) = (right - left, bottom - top);
        if w <= h * 0.5 || h <= w * 0.5 {
            return None;
        }
        let (upper, lower) = split(paths, 1, top, h)?;
        let (l, r) = bounds(&upper, 0);
        let (a, b) = split(&lower, 0, left, w)?;
        let mut parts = vec![a, b];
        if l > left + w * 0.1 && r < right - w * 0.1 {
            parts.push(upper);
        } else {
            let (c, d) = split(&upper, 0, left, w)?;
            parts.extend([c, d]);
        }
        let least = parts.iter().map(Vec::len).min()?;
        for part in &parts {
            let (l, r) = bounds(part, 0);
            let (t, b) = bounds(part, 1);
            if least < 2
                || part.len() > least + 2
                || !(0.18..=0.65).contains(&((r - l) / w))
                || !(0.18..=0.65).contains(&((b - t) / h))
            {
                return None;
            }
        }
        let mut component = None;
        let mut matched = None;
        for part in &parts {
            let scores = self.scores(part);
            let &high = scores.iter().max()?;
            let index = scores.iter().position(|v| *v == high)?;
            let total: f32 = scores
                .iter()
                .map(|s| (f32::from(s - high) * 0.105159484).exp())
                .sum();
            if total.ln() > 1.35 || component.is_some_and(|i| i != index) {
                return None;
            }
            component = Some(index);
            matched = Some(*forms.get(&format!("{}{}", parts.len(), self.chars[index]))?);
        }
        matched
    }
}

type Stroke = Vec<[f32; 2]>;

fn paths(raw: &[f32]) -> Option<Vec<Stroke>> {
    if raw.is_empty() || raw.len() > 8192 * 3 || !raw.len().is_multiple_of(3) {
        return None;
    }
    let mut out = Vec::new();
    for triple in raw.as_chunks::<3>().0 {
        if !triple
            .iter()
            .all(|v| v.is_finite() && v.abs() <= 1_000_000.)
        {
            return None;
        }
        if triple[2] == 1. {
            if out.len() >= 128 {
                return None;
            }
            out.push(Vec::new());
        } else if triple[2] != 0. {
            return None;
        }
        out.last_mut()?.push([triple[0], triple[1]]);
    }
    Some(out)
}

fn bounds(strokes: &[Stroke], axis: usize) -> (f32, f32) {
    strokes
        .iter()
        .flatten()
        .fold((f32::MAX, f32::MIN), |(lo, hi), v| {
            (lo.min(v[axis]), hi.max(v[axis]))
        })
}

fn split(
    strokes: &[Stroke],
    axis: usize,
    origin: f32,
    size: f32,
) -> Option<(Vec<Stroke>, Vec<Stroke>)> {
    let (mut a, mut b) = (Vec::new(), Vec::new());
    for path in strokes {
        let (lo, hi) = bounds(std::slice::from_ref(path), axis);
        if lo < origin + 0.38 * size && hi > origin + 0.62 * size {
            return None;
        }
        if lo + hi < 2. * origin + size {
            a.push(path.clone());
        } else {
            b.push(path.clone());
        }
    }
    (a.len() >= 2 && b.len() >= 2).then_some((a, b))
}

fn raster(strokes: &[Stroke]) -> Vec<i16> {
    let (l, r) = bounds(strokes, 0);
    let (t, b) = bounds(strokes, 1);
    let k = 40. / (r - l).max(b - t).max(0.001) * SS as f32;
    let transform = |v: &[f32; 2]| {
        [
            (v[0] - (l + r) / 2.) * k + (RES / 2) as f32,
            (v[1] - (t + b) / 2.) * k + (RES / 2) as f32,
        ]
    };
    let mut image = vec![false; RES * RES];
    for stroke in strokes {
        let mut a = transform(&stroke[0]);
        for b in stroke
            .iter()
            .skip(usize::from(stroke.len() > 1))
            .map(transform)
        {
            let x = a[0].min(b[0]) - 3.;
            let y = a[1].min(b[1]) - 3.;
            let end_x = (a[0].max(b[0]) + 3.).ceil() as usize;
            let end_y = (a[1].max(b[1]) + 3.).ceil() as usize;
            let (vx, vy) = (b[0] - a[0], b[1] - a[1]);
            let vv = vx * vx + vy * vy;
            for row in (y as usize)..=end_y.min(RES - 1) {
                for col in (x as usize)..=end_x.min(RES - 1) {
                    let (wx, wy) = (col as f32 - a[0], row as f32 - a[1]);
                    let t = if vv > 0. {
                        ((wx * vx + wy * vy) / vv).clamp(0., 1.)
                    } else {
                        0.
                    };
                    let (dx, dy) = (wx - t * vx, wy - t * vy);
                    if dx * dx + dy * dy <= 9. {
                        image[row * RES + col] = true;
                    }
                }
            }
            a = b;
        }
    }
    let mut out = vec![0; SIDE * SIDE];
    for (i, v) in out.iter_mut().enumerate() {
        let mut count = 0;
        let start = (i / SIDE * RES + i % SIDE) * SS;
        for y in 0..SS {
            for x in 0..SS {
                count += i16::from(image[start + y * RES + x]);
            }
        }
        *v = (count * 255 + 4) / 9;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    #[ignore = "run platforms/tests/check-ink.sh with the Android reference runtime"]
    fn mobile_graph() {
        use std::{fs, io::Read};
        let root = PathBuf::from(std::env::var_os("PRELUDE_INK_TEST").unwrap());
        let data = fs::read(root.join("reference")).unwrap();
        let mut src = data.as_slice();
        let model = Network::parse(&fs::read(root.join("ink.bin")).unwrap()).unwrap();
        let assist = super::super::desktop::Assist::load(&root);
        let start = std::time::Instant::now();
        let (mut n, mut wrong, mut max_diff, mut changed, mut all) = (0, 0, 0, 0, 0);
        while !src.is_empty() {
            let mut b = [0u8; 4];
            src.read_exact(&mut b).unwrap();
            let count = u32::from_be_bytes(b);
            let mut pull = || {
                src.read_exact(&mut b).unwrap();
                f32::from_be_bytes(b)
            };
            let raw: Vec<_> = (0..count * 3).map(|_| pull()).collect();
            let pen = paths(&raw).unwrap();
            let rasterized = raster(&pen);
            assert!(rasterized
                .iter()
                .zip(&src[..SIDE * SIDE])
                .all(|(a, b)| *a == i16::from(*b)));
            src = &src[SIDE * SIDE..];
            let scores = model.scores(&pen);
            let expected: Vec<_> = (0..CLASS_COUNT)
                .map(|_| {
                    src.read_exact(&mut b).unwrap();
                    f32::from_be_bytes(b)
                })
                .collect();
            let high = *scores.iter().max().unwrap();
            let best = expected.iter().copied().fold(f32::NEG_INFINITY, f32::max);
            let i = scores.iter().position(|v| *v == high).unwrap();
            let j = expected.iter().position(|v| *v == best).unwrap();
            wrong += usize::from(i != j);
            let mut differences = 0;
            for (v, refval) in scores.iter().zip(expected.iter()) {
                let diff = (v - high - ((refval - best) / 0.105159484).round() as i16).abs();
                differences += usize::from(diff != 0);
                max_diff = max_diff.max(diff);
                all += 1;
            }
            changed += differences;
            eprintln!(
                "trace {n}: native {} / Android {}, {differences} differing relative logits",
                model.chars[i], model.chars[j]
            );
            if n >= 12 {
                let result = assist.handwritten(&raw).unwrap();
                let label = ['垚', '犇', '焱', '淼', '燚'][n - 12];
                eprintln!("top two: {:?}", &result[..2]);
                assert!(result[..2].contains(&label));
            }
            n += 1;
        }
        eprintln!("{n} traces, {wrong} different top, {changed}/{all} different relative logits, max error {max_diff} steps, {:?}",start.elapsed());
        assert_eq!(n, 17);
        assert_eq!(wrong, 0);
        assert!(max_diff <= 1);
    }

    #[test]
    fn stroke_contract() {
        assert!(paths(&[]).is_none());
        assert!(paths(&[1., 2., 0.]).is_none());
        assert!(paths(&[f32::NAN, 1., 1.]).is_none());
        assert!(paths(&[0., 0., 1., 0.]).is_none());
        assert!(paths(&[0., 1., 1.].repeat(129)).is_none());
        assert!(Network::parse(b"PHC1").is_none());
        let a = paths(&[0., 0., 1., 1., 2., 0., 2., 1., 1.]).unwrap();
        let b = paths(&[99., 13., 1., 109., 33., 0., 119., 23., 1.]).unwrap();
        assert_eq!(raster(&a), raster(&b));
        assert!(raster(&a).contains(&255));
    }
}
