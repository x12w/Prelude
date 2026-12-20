//! Fixed Transformer operators for the desktop networks. No ONNX interpreter,
//! dynamic loading, worker threads or mutable state in the host application.
use super::data::invalid;
use std::io;

pub(super) const DIM: usize = 192;
const HEAD: usize = 32;
pub(super) const WINDOW: usize = 64;
const BLOCK: usize = 16;

pub(super) fn floats(reader: &mut &[u8], n: usize) -> io::Result<Vec<f32>> {
    let bytes = reader
        .get(..4 * n)
        .ok_or_else(|| invalid("missing floats"))?;
    let values = bytes
        .as_chunks::<4>()
        .0
        .iter()
        .map(|b| f32::from_le_bytes(*b))
        .collect::<Vec<_>>();
    if !values.iter().all(|v| v.is_finite() && v.abs() <= 1000.) {
        return Err(invalid("invalid weights"));
    }
    *reader = &reader[bytes.len()..];
    Ok(values)
}

pub(super) struct Quantized {
    rows: Vec<i8>,
    scales: Vec<f32>,
}

impl Quantized {
    pub(super) fn read(input: &mut &[u8], rows: usize, cols: usize) -> io::Result<Self> {
        let (raw, rest) = input
            .split_at_checked(rows * cols)
            .ok_or_else(|| invalid("short weights"))?;
        *input = rest;
        Ok(Self::from_bytes(raw, floats(input, rows)?))
    }
    pub(super) fn from_bytes(raw: &[u8], scales: Vec<f32>) -> Self {
        Self {
            rows: raw.iter().map(|&v| v as i8).collect(),
            scales,
        }
    }
    pub(super) fn row<const N: usize>(&self, id: usize, out: &mut [f32; N]) {
        let scale = self.scales[id];
        for (x, &w) in out.iter_mut().zip(&self.rows[id * N..][..N]) {
            *x = w as f32 * scale;
        }
    }
}

impl Quantized {
    fn tile(&self, index: usize, output: &mut [f32]) {
        let scales: &[f32; BLOCK] = self.scales[index * BLOCK..][..BLOCK].try_into().unwrap();
        let weights = &self.rows[index * output.len()..][..output.len()];
        for (dst, src) in output
            .as_chunks_mut::<BLOCK>()
            .0
            .iter_mut()
            .zip(weights.as_chunks::<BLOCK>().0)
        {
            for k in 0..BLOCK {
                dst[k] = src[k] as f32 * scales[k];
            }
        }
    }
}

enum Tiles {
    Expanded(Vec<f32>),
    Compact(Quantized),
}

pub(super) struct Projection {
    size: usize,
    weights: Tiles,
    bias: Vec<f32>,
}

impl Projection {
    pub(super) fn read(
        r: &mut &[u8],
        rows: usize,
        cols: usize,
        bias: bool,
        compact: bool,
    ) -> io::Result<Self> {
        let q = Quantized::read(r, rows, cols)?;
        let bias = if bias {
            floats(r, rows)?
        } else {
            vec![0.; rows]
        };
        Ok(Self::from_weights(q, bias, compact))
    }

    pub(super) fn from_weights(mut q: Quantized, bias: Vec<f32>, compact: bool) -> Self {
        let rows = q.scales.len();
        let cols = q.rows.len() / rows;
        debug_assert!(
            rows.is_multiple_of(BLOCK) && rows == bias.len() && q.rows.len() == rows * cols
        );
        // Tile across output channels. The keyboard extension keeps its
        // projection matrices in int8 and decodes only one tile at a time.
        let mut packed = vec![0i8; cols * rows];
        for (i, row) in q.rows.chunks_exact(cols).enumerate() {
            let start = i / BLOCK * BLOCK * cols + i % BLOCK;
            for (j, &w) in row.iter().enumerate() {
                packed[start + j * BLOCK] = w;
            }
        }
        q.rows = packed;
        let weights = if compact {
            Tiles::Compact(q)
        } else {
            let mut values = vec![0.; rows * cols];
            for (i, tile) in values.chunks_exact_mut(BLOCK * cols).enumerate() {
                q.tile(i, tile);
            }
            Tiles::Expanded(values)
        };
        Self {
            size: rows,
            weights,
            bias,
        }
    }

    pub(super) fn run(&self, x: &[f32], result: &mut [f32]) {
        #[cfg(target_arch = "x86_64")]
        if std::is_x86_feature_detected!("avx2") {
            // SAFETY: the OS and CPU support AVX2. Both paths use identical
            // safe slice operations and the same accumulation order.
            return unsafe { self.wide(x, result) };
        }
        self.project(x, result)
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx2")]
    fn wide(&self, x: &[f32], result: &mut [f32]) {
        self.project(x, result)
    }

    #[inline(always)]
    fn project(&self, x: &[f32], result: &mut [f32]) {
        let cols = match &self.weights {
            Tiles::Expanded(w) => w.len(),
            Tiles::Compact(q) => q.rows.len(),
        } / self.size;
        debug_assert_eq!(x.len() / cols * self.size, result.len());
        let mut tile = match self.weights {
            Tiles::Compact(_) => vec![0.; BLOCK * cols],
            Tiles::Expanded(_) => Vec::new(),
        };
        for i in 0..self.size / BLOCK {
            let w = match &self.weights {
                Tiles::Expanded(w) => &w[i * BLOCK * cols..][..BLOCK * cols],
                Tiles::Compact(q) => {
                    q.tile(i, &mut tile);
                    &tile[..]
                }
            };
            let offset = i * BLOCK;
            let initial: [f32; BLOCK] = self.bias[offset..offset + BLOCK].try_into().unwrap();
            for (input, out) in x.chunks(4 * cols).zip(result.chunks_mut(4 * self.size)) {
                if input.len() > cols {
                    // The same tiled projection works for a tail of two or
                    // three tokens. Reuse an existing row for each empty
                    // lane. The output zip below stores only real tokens.
                    let mut rows = input.chunks_exact(cols);
                    let a0 = rows.next().unwrap();
                    let b0 = rows.next().unwrap();
                    let c0 = rows.next().unwrap_or(a0);
                    let d0 = rows.next().unwrap_or(b0);
                    let ws = w.as_chunks::<BLOCK>().0;
                    let mut a = initial;
                    let mut b = initial;
                    let mut c = initial;
                    let mut d = initial;
                    for (k, row) in ws.iter().enumerate() {
                        let x0 = a0[k];
                        let x1 = b0[k];
                        let x2 = c0[k];
                        let x3 = d0[k];
                        for j in 0..BLOCK {
                            a[j] += row[j] * x0;
                            b[j] += row[j] * x1;
                            c[j] += row[j] * x2;
                            d[j] += row[j] * x3;
                        }
                    }
                    for (dst, src) in out.chunks_exact_mut(self.size).zip([a, b, c, d]) {
                        dst[offset..offset + BLOCK].copy_from_slice(&src);
                    }
                } else {
                    for (src, dst) in input
                        .chunks_exact(cols)
                        .zip(out.chunks_exact_mut(self.size))
                    {
                        let mut a = initial;
                        for (&v, row) in src.iter().zip(w.as_chunks::<BLOCK>().0) {
                            for j in 0..BLOCK {
                                a[j] += v * row[j];
                            }
                        }
                        dst[offset..offset + BLOCK].copy_from_slice(&a);
                    }
                }
            }
        }
    }
}

// tanh(z) = z / (1 + z² / (3 + z² / (5 + ...))). The twelfth
// convergent allows the compiler to vectorize independent GELUs without
// a libm call per feature. Saturate outside the fitted interval.
#[inline(always)]
fn gelu_row(data: &mut [f32]) {
    #[inline(always)]
    fn polynomial<const N: usize>(x: f32, coefficients: [f32; N]) -> f32 {
        coefficients.into_iter().fold(0., |v, c| v * x + c)
    }
    for v in data {
        let z = 0.797_884_6 * (*v + 0.044715 * *v * *v * *v);
        let y = z.clamp(-8., 8.);
        let x = y * y;
        let p = polynomial(
            x,
            [
                2.466_526_7e-10,
                2.374_032_1e-7,
                5.811_630_4e-5,
                4.968_944e-3,
                1.449_275_3e-1,
                1.,
            ],
        );
        let q = polynomial(
            x,
            [
                3.162_214e-12,
                9.496_128e-9,
                4.273_257_7e-6,
                6.102_212e-4,
                3.105_59e-2,
                4.782_608_7e-1,
                1.,
            ],
        );
        let t = if z.abs() >= 8. {
            1f32.copysign(z)
        } else {
            y * p / q
        };
        *v *= 0.5 * (1. + t);
    }
}
#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
fn gelu_avx2(data: &mut [f32]) {
    gelu_row(data)
}
fn gelu(data: &mut [f32]) {
    #[cfg(target_arch = "x86_64")]
    if std::is_x86_feature_detected!("avx2") {
        // SAFETY: the OS and CPU support AVX2. No alignment is required.
        return unsafe { gelu_avx2(data) };
    }
    gelu_row(data);
}

struct Norm {
    scale: Vec<f32>,
    bias: Vec<f32>,
}
impl Norm {
    fn read(r: &mut &[u8], dim: usize) -> io::Result<Self> {
        Ok(Self {
            scale: floats(r, dim)?,
            bias: floats(r, dim)?,
        })
    }
    fn run<const D: usize>(&self, x: &[f32], y: &mut [f32]) {
        for (row, dst) in x.as_chunks::<D>().0.iter().zip(y.as_chunks_mut::<D>().0) {
            let mean = row.iter().sum::<f32>() / D as f32;
            let var = row.iter().map(|&v| (v - mean) * (v - mean)).sum::<f32>() / D as f32;
            let scale = (var + 1e-5).sqrt().recip();
            for i in 0..D {
                dst[i] = (row[i] - mean) * scale * self.scale[i] + self.bias[i];
            }
        }
    }
}

struct Layer {
    norm: Norm,
    ffnorm: Norm,
    qkv: Projection,
    out: Projection,
    up: Projection,
    down: Projection,
}

// PDK1 only augments PIN1 when a digit or a spelled syllable is present.
// Letter-only queries keep the original projections and activation order.
const RANK: usize = 32;
struct Residual {
    a: Projection,
    b: Projection,
}
impl Residual {
    fn read(r: &mut &[u8], input: usize, output: usize, compact: bool) -> io::Result<Self> {
        Ok(Self {
            a: Projection::read(r, RANK, input, false, compact)?,
            b: Projection::read(r, output, RANK, false, compact)?,
        })
    }

    fn add(&self, x: &[f32], out: &mut [f32], scratch: &mut [f32]) {
        let (low, rest) = scratch.split_at_mut(out.len() / self.b.size * RANK);
        let delta = &mut rest[..out.len()];
        self.a.run(x, low);
        self.b.run(low, delta);
        for (dst, &d) in out.iter_mut().zip(delta.iter()) {
            *dst += d;
        }
    }
}

pub(super) struct Adapter {
    pub(super) embedding: Quantized,
    layers: Vec<[Residual; 3]>,
}
impl Adapter {
    pub(super) fn read(r: &mut &[u8], keys: usize, compact: bool) -> io::Result<Self> {
        let embedding = Quantized::read(r, keys, DIM)?;
        let mut layers = Vec::new();
        for _ in 0..6 {
            layers.push([
                Residual::read(r, DIM, 3 * DIM, compact)?,
                Residual::read(r, DIM, DIM, compact)?,
                Residual::read(r, 3 * DIM, DIM, compact)?,
            ]);
        }
        Ok(Self { embedding, layers })
    }
}

pub(super) struct Transformer<const D: usize = DIM> {
    embedding: Quantized,
    bias: Vec<f32>,
    layers: Vec<Layer>,
    norm: Norm,
    cos: Vec<f32>,
    sin: Vec<f32>,
}

impl Transformer {
    pub(super) fn read(r: &[u8], vocab: usize, output: usize, depth: usize) -> io::Result<Self> {
        Self::read_tiled(r, vocab, output, depth, false)
    }

    pub(super) fn read_tiled(
        mut r: &[u8],
        vocab: usize,
        output: usize,
        depth: usize,
        compact: bool,
    ) -> io::Result<Self> {
        let mut model = Self::weights(&mut r, vocab, output, depth, compact)?;
        model.cos = floats(&mut r, (WINDOW + 1) * HEAD / 2)?;
        model.sin = floats(&mut r, (WINDOW + 1) * HEAD / 2)?;
        if !r.is_empty() {
            return Err(invalid("trailing network data"));
        }
        Ok(model)
    }
}

impl Transformer<128> {
    // PLQ1 puts the RoPE tables in the pinned graph, outside the weight slots.
    pub(super) fn english(r: &mut &[u8], keys: bool) -> io::Result<Self> {
        let (vocab, output, depth, positions, base): (_, _, _, _, f32) = if keys {
            (38, 0, 5, 24, 300.)
        } else {
            (12288, 12286, 4, 33, 1000.)
        };
        let mut model = Self::weights(r, vocab, output, depth, false)?;
        for i in 0..positions {
            for j in 0..HEAD / 2 {
                let angle = i as f32 * base.powf(-(2. * j as f32) / HEAD as f32);
                let (sin, cos) = angle.sin_cos();
                model.sin.push(sin);
                model.cos.push(cos);
            }
        }
        Ok(model)
    }

    pub(super) fn final_state(&self, ids: &[usize]) -> [f32; 128] {
        let mut x = vec![0.; 128 * ids.len()];
        for (&id, row) in ids.iter().zip(x.as_chunks_mut::<128>().0) {
            self.embedding(id, row);
            for v in row {
                *v *= 128_f32.sqrt();
            }
        }
        self.run(x, true, ids.len() - 1).try_into().unwrap()
    }

    pub(super) fn word_logits(&self, ids: &[usize]) -> Vec<f32> {
        // English PLQ1 uses FP32 activations in its tied output projection.
        let x = self.final_state(ids);
        self.embedding.rows.as_chunks::<128>().0[2..]
            .iter()
            .zip(&self.embedding.scales[2..])
            .zip(&self.bias)
            .map(|((row, &scale), &bias)| {
                let mut acc = [0.; 8];
                for k in 0..128 {
                    acc[k % 8] += row[k] as f32 * scale * x[k];
                }
                acc.iter().sum::<f32>() + bias
            })
            .collect()
    }
}

impl<const D: usize> Transformer<D> {
    fn weights(
        r: &mut &[u8],
        vocab: usize,
        output: usize,
        depth: usize,
        compact: bool,
    ) -> io::Result<Self> {
        let bias = floats(r, output)?;
        let embedding = Quantized::read(r, vocab, D)?;
        let mut layers = Vec::new();
        for _ in 0..depth {
            layers.push(Layer {
                norm: Norm::read(r, D)?,
                ffnorm: Norm::read(r, D)?,
                qkv: Projection::read(r, D * 3, D, false, compact)?,
                out: Projection::read(r, D, D, false, compact)?,
                up: Projection::read(r, D * 3, D, true, compact)?,
                down: Projection::read(r, D, D * 3, true, compact)?,
            });
        }
        let norm = Norm::read(r, D)?;
        Ok(Self {
            embedding,
            bias,
            layers,
            norm,
            cos: vec![],
            sin: vec![],
        })
    }

    pub(super) fn embedding(&self, id: usize, out: &mut [f32; D]) {
        self.embedding.row(id, out);
    }

    fn attend(&self, qkv: &mut [f32], out: &mut [f32], causal: bool) {
        const HALF: usize = HEAD / 2;
        for (i, row) in qkv.chunks_exact_mut(D * 3).enumerate() {
            for head in row[..2 * D].as_chunks_mut::<HEAD>().0.iter_mut() {
                for j in 0..HALF {
                    let (a, b) = (head[j], head[j + HALF]);
                    let idx = i * HALF + j;
                    head[j] = a * self.cos[idx] - b * self.sin[idx];
                    head[j + HALF] = a * self.sin[idx] + b * self.cos[idx];
                }
            }
        }
        out.fill(0.);
        for (pos, row) in out.as_chunks_mut::<D>().0.iter_mut().enumerate() {
            let length = if causal { pos + 1 } else { qkv.len() / (3 * D) };
            let branch = &qkv[..length * 3 * D];
            for start in (0..D).step_by(HEAD) {
                let q = &qkv[3 * D * pos + start..][..HEAD];
                let mut weights = [0.; WINDOW + 1];
                let mut max = f32::NEG_INFINITY;
                for (token, score) in branch.chunks_exact(D * 3).zip(&mut weights) {
                    let k = &token[D + start..][..HEAD];
                    *score =
                        q.iter().zip(k).map(|(q, k)| q * k).sum::<f32>() / (HEAD as f32).sqrt();
                    max = max.max(*score);
                }
                let mut sum = 0.;
                for s in &mut weights[..length] {
                    *s = (*s - max).exp();
                    sum += *s;
                }
                let target = &mut row[start..][..HEAD];
                for (token, weight) in branch.chunks_exact(D * 3).zip(weights) {
                    let v = &token[D * 2 + start..][..HEAD];
                    let p = weight / sum;
                    for j in 0..HEAD {
                        target[j] += p * v[j];
                    }
                }
            }
        }
    }

    // Use the last state for causal word prediction, or all key positions
    // after the leading context tokens for bidirectional spelling scores.
    pub(super) fn run(&self, x: Vec<f32>, causal: bool, start: usize) -> Vec<f32> {
        self.encode(x, causal, start, None, |wide| {
            for v in wide {
                let z = 0.797_884_6 * (*v + 0.044715 * *v * *v * *v);
                *v *= 0.5 * (1. + z.tanh());
            }
        })
    }

    // Only PIN1 uses the vector approximation. Preserve the original
    // output rounding of existing word, spelling and English models.
    pub(super) fn aligned(&self, x: Vec<f32>, start: usize, extra: Option<&Adapter>) -> Vec<f32> {
        self.encode(x, false, start, extra, gelu)
    }

    fn encode(
        &self,
        mut x: Vec<f32>,
        causal: bool,
        start: usize,
        extra: Option<&Adapter>,
        activate: fn(&mut [f32]),
    ) -> Vec<f32> {
        debug_assert!(x.len() <= (WINDOW + 1) * D && start * D < x.len());
        let mut a = vec![0.; x.len()];
        let mut b = vec![0.; x.len()];
        let mut wide = vec![0.; x.len() * 3];
        let mut scratch = vec![
            0.;
            if extra.is_some() {
                (D * 3 + RANK) * (x.len() / D)
            } else {
                0
            }
        ];
        for (i, layer) in self.layers.iter().enumerate() {
            let adapt = extra.map(|m| &m.layers[i]);
            layer.norm.run::<D>(&x, &mut a);
            layer.qkv.run(&a, &mut wide);
            if let Some(w) = adapt {
                w[0].add(&a, &mut wide, &mut scratch);
            }
            self.attend(&mut wide, &mut a, causal);
            layer.out.run(&a, &mut b);
            if let Some(w) = adapt {
                w[1].add(&a, &mut b, &mut scratch);
            }
            for (x, &delta) in x.iter_mut().zip(&b) {
                *x += delta;
            }
            layer.ffnorm.run::<D>(&x, &mut a);
            layer.up.run(&a, &mut wide);
            activate(&mut wide);
            layer.down.run(&wide, &mut b);
            if let Some(w) = adapt {
                w[2].add(&wide, &mut b, &mut scratch);
            }
            for (x, &delta) in x.iter_mut().zip(&b) {
                *x += delta;
            }
        }
        a.truncate(x.len() - start * D);
        self.norm.run::<D>(&x[start * D..], &mut a);
        a
    }

    pub(super) fn logits(&self, x: &[f32; D], skip: usize) -> impl Fn(usize) -> f32 + '_ {
        self.embedding.logits(x, skip, &self.bias)
    }
}

impl Quantized {
    pub(super) fn logits<'a, const D: usize>(
        &'a self,
        x: &[f32; D],
        skip: usize,
        bias: &'a [f32],
    ) -> impl Fn(usize) -> f32 + 'a {
        // 192 x 128 x 8192 fits in a signed i32 dot product on every target.
        let step = x.iter().fold(1e-8f32, |a, v| a.max(v.abs())) / 8192.;
        let digits = x.map(|v| (v / step).round_ties_even().clamp(-8192., 8192.) as i16);
        let rows = self.rows.as_chunks::<D>().0;
        move |i| {
            let dot = rows[skip + i]
                .iter()
                .zip(&digits)
                .map(|(&w, &d)| w as i32 * d as i32)
                .sum::<i32>();
            dot as f32 * step * self.scales[skip + i] + bias[i]
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gelu_matches_scalar_reference() {
        let mut input: Vec<_> = (-65536..=65536).map(|k| k as f32 / 4096.).collect();
        input.extend([1e6, -1e6]);
        let mut dispatched = input.clone();
        let mut scalar = input.clone();
        gelu(&mut dispatched);
        gelu_row(&mut scalar);
        assert_eq!(dispatched, scalar);
        for (x, actual) in input.into_iter().zip(dispatched) {
            let z = 0.797_884_6 * (x + 0.044715 * x * x * x);
            let expected = x * (0.5 * (1. + z.tanh()));
            assert!(
                (actual - expected).abs() < 2e-6,
                "GELU({x}): {actual} vs {expected}"
            );
        }
    }

    #[test]
    fn compact_and_expanded_projections_are_identical() {
        let (size, cols) = (3 * BLOCK, 35);
        let mut bytes: Vec<u8> = (0..size * cols).map(|i| (i * 31 + 23) as u8).collect();
        for i in 0..2 * size {
            bytes.extend(((i as f32 + 1.) / 2000.).to_le_bytes());
        }
        let read = |compact| {
            let mut data = &bytes[..];
            let result = Projection::read(&mut data, size, cols, true, compact).unwrap();
            assert!(data.is_empty());
            result
        };
        let expanded = read(false);
        let compact = read(true);
        for n in 1..=9 {
            let x: Vec<f32> = (0..cols * n).map(|i| ((i % 17) as f32 - 8.) / 7.).collect();
            let mut reference = vec![0.; size * n];
            for (row, input) in reference.chunks_exact_mut(size).zip(x.chunks_exact(cols)) {
                for (i, value) in row.iter_mut().enumerate() {
                    *value = expanded.bias[i];
                    for (k, &v) in input.iter().enumerate() {
                        let weight = bytes[i * cols + k] as i8 as f32 * ((i as f32 + 1.) / 2000.);
                        *value += weight * v;
                    }
                }
            }
            for net in [&expanded, &compact] {
                let mut actual = vec![0.; size * n];
                net.run(&x, &mut actual);
                assert_eq!(reference, actual);
            }
        }
    }

    #[test]
    fn dispatched_projection_preserves_results() {
        // Compare every tile width against an independent one-row dot
        // product. The projection also runs in the scalar fallback.
        let cols = 35;
        let size = 2 * BLOCK;
        let projection = Projection {
            size,
            weights: Tiles::Expanded(
                (0..cols * size)
                    .map(|i| ((i % 13) as f32 - 6.) / 19.)
                    .collect(),
            ),
            bias: (0..size).map(|i| i as f32 / 15.).collect(),
        };
        let Tiles::Expanded(weights) = &projection.weights else {
            unreachable!()
        };
        let x = (0..cols * 9)
            .map(|i| ((i % 23) as f32 - 11.) / 7.)
            .collect::<Vec<_>>();
        for n in 1..=9 {
            let x = &x[..n * cols];
            let mut reference = Vec::new();
            for row in x.chunks_exact(cols) {
                for j in 0..size {
                    let mut value = projection.bias[j];
                    for (k, v) in row.iter().enumerate() {
                        value += weights[(j / BLOCK * cols + k) * BLOCK + j % BLOCK] * v;
                    }
                    reference.push(value);
                }
            }
            let mut actual = vec![0.; n * size];
            projection.project(x, &mut actual);
            assert_eq!(reference, actual);
            projection.run(x, &mut actual);
            assert_eq!(reference, actual);
        }
    }
}
