//! Fixed Transformer operators for the desktop networks. No ONNX interpreter,
//! dynamic loading, worker threads or mutable state in the host application.
use super::data::invalid;
use std::io;
use std::sync::Arc;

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
    // For long sequences, decode one tile for all batches.
    #[inline(never)]
    fn tile(&self, index: usize, output: &mut [f32]) {
        #[cfg(target_arch = "x86_64")]
        if std::is_x86_feature_detected!("avx2") {
            // SAFETY: both the CPU and OS support AVX2.
            return unsafe { self.tile_avx2(index, output) };
        }
        self.unpack(index, output)
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx2")]
    fn tile_avx2(&self, index: usize, output: &mut [f32]) {
        self.unpack(index, output)
    }

    #[inline(always)]
    fn unpack(&self, index: usize, output: &mut [f32]) {
        let scales: &[f32; BLOCK] = self.scales[index * BLOCK..][..BLOCK].try_into().unwrap();
        let weights = &self.rows[index * output.len()..][..output.len()];
        for (dst, src) in output
            .as_chunks_mut::<BLOCK>()
            .0
            .iter_mut()
            .zip(weights.as_chunks::<BLOCK>().0)
        {
            *dst = Self::decode(src, scales);
        }
    }

    #[inline(always)]
    fn decode(src: &[i8; BLOCK], scales: &[f32; BLOCK]) -> [f32; BLOCK] {
        let mut weights = [0.; BLOCK];
        for j in 0..BLOCK {
            weights[j] = src[j] as f32 * scales[j];
        }
        weights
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
        if std::is_x86_feature_detected!("avx512f") {
            // SAFETY: the OS and CPU support AVX512F.
            return unsafe { self.widest(x, result) };
        }
        #[cfg(target_arch = "x86_64")]
        if std::is_x86_feature_detected!("avx2") {
            // SAFETY: the OS and CPU support AVX2.
            return unsafe { self.wide(x, result) };
        }
        self.project::<4>(x, result)
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx2")]
    fn wide(&self, x: &[f32], result: &mut [f32]) {
        self.project::<4>(x, result)
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx512f")]
    fn widest(&self, x: &[f32], result: &mut [f32]) {
        self.project::<8>(x, result)
    }

    #[inline(always)]
    fn project<const BATCH: usize>(&self, x: &[f32], result: &mut [f32]) {
        let cols = match &self.weights {
            Tiles::Expanded(w) => w.len(),
            Tiles::Compact(q) => q.rows.len(),
        } / self.size;
        debug_assert!(x.len().is_multiple_of(cols));
        debug_assert_eq!(x.len() / cols * self.size, result.len());

        // A short sequence can reuse each decoded vector in registers.
        // Only a longer one needs a scratch tile shared by several batches.
        let mut tile = if matches!(self.weights, Tiles::Compact(_)) && x.len() > BATCH * cols {
            vec![0.; BLOCK * cols]
        } else {
            Vec::new()
        };
        for i in 0..self.size / BLOCK {
            let offset = i * BLOCK;
            let start = offset * cols;
            let len = BLOCK * cols;
            let weights = match &self.weights {
                Tiles::Expanded(w) => &w[start..start + len],
                Tiles::Compact(q) if tile.is_empty() => {
                    let packed = &q.rows[start..start + len];
                    let scale: [f32; BLOCK] = q.scales[offset..offset + BLOCK].try_into().unwrap();
                    self.multiply::<BATCH, _>(offset, cols, x, result, packed, |line| {
                        Quantized::decode(line, &scale)
                    });
                    continue;
                }
                Tiles::Compact(q) => {
                    q.tile(i, &mut tile);
                    &tile[..]
                }
            };
            self.multiply::<BATCH, _>(offset, cols, x, result, weights, |line| *line);
        }
    }

    #[inline(always)]
    fn multiply<const BATCH: usize, T>(
        &self,
        offset: usize,
        cols: usize,
        x: &[f32],
        result: &mut [f32],
        weights: &[T],
        decode: impl Fn(&[T; BLOCK]) -> [f32; BLOCK],
    ) {
        let initial: [f32; BLOCK] = self.bias[offset..offset + BLOCK].try_into().unwrap();
        let ws = weights.as_chunks::<BLOCK>().0;
        for (input, out) in x
            .chunks(BATCH * cols)
            .zip(result.chunks_mut(BATCH * self.size))
        {
            let mut rows = input.chunks_exact(cols);
            let mut dst = out.chunks_exact_mut(self.size);
            // Load each vector once for up to four rows (eight with AVX-512).
            // Keep the column order and multiply/add rounding of the scalar path.
            macro_rules! accumulate {
                ($($x:ident $sum:ident),+) => {{
                    $(
                        let $x = rows.next().unwrap();
                        let mut $sum = initial;
                    )+
                    for (k, line) in ws.iter().enumerate() {
                        let line = decode(line);
                        $(let $x = $x[k];)+
                        $(
                            for j in 0..BLOCK {
                                $sum[j] += line[j] * $x;
                            }
                        )+
                    }
                    $(
                        dst.next().unwrap()[offset..offset + BLOCK].copy_from_slice(&$sum);
                    )+
                }};
            }
            match rows.len() {
                1 => {
                    let mut a = initial;
                    for (&v, row) in input.iter().zip(ws) {
                        let row = decode(row);
                        for j in 0..BLOCK {
                            a[j] += v * row[j];
                        }
                    }
                    out[offset..offset + BLOCK].copy_from_slice(&a);
                }
                2 => accumulate!(a sa, b sb),
                3 => accumulate!(a sa, b sb, c sc),
                4 => accumulate!(a sa, b sb, c sc, d sd),
                5 => accumulate!(a sa, b sb, c sc, d sd, e se),
                6 => accumulate!(a sa, b sb, c sc, d sd, e se, f sf),
                7 => accumulate!(a sa, b sb, c sc, d sd, e se, f sf, g sg),
                8 => accumulate!(a sa, b sb, c sc, d sd, e se, f sf, g sg, h sh),
                _ => unreachable!(),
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

/// The compiler does not find the pairwise multiply on its own.
#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
fn dot_avx2<const D: usize>(row: &[i8; D], x: &[i16; D]) -> i32 {
    use std::arch::x86_64::*;
    debug_assert!(row.len() == x.len() && row.len().is_multiple_of(16));
    let mut sum = _mm256_setzero_si256();
    for (a, b) in row.as_chunks::<16>().0.iter().zip(x.as_chunks::<16>().0) {
        // SAFETY: unaligned loads of exactly 16 and 32 bytes.
        let (a, b) = unsafe {
            (
                _mm_loadu_si128(a.as_ptr().cast()),
                _mm256_loadu_si256(b.as_ptr().cast()),
            )
        };
        sum = _mm256_add_epi32(sum, _mm256_madd_epi16(_mm256_cvtepi8_epi16(a), b));
    }
    let mut lanes = [0i32; 8];
    // SAFETY: the array holds exactly 32 bytes.
    unsafe { _mm256_storeu_si256(lanes.as_mut_ptr().cast(), sum) };
    lanes.iter().sum()
}

// The sparse projection visits only the characters allowed by the input.
// Its rows stay in dictionary order. Reuse the dense AVX2 operation with
// fixed array lengths so all inner vector loads can be unrolled.
fn sparse_product<const D: usize>() -> impl Fn(&[i8; D], &[i16; D]) -> i32 {
    #[cfg(target_arch = "x86_64")]
    let pairs = D.is_multiple_of(16) && std::is_x86_feature_detected!("avx2");
    move |weights, digits| {
        #[cfg(target_arch = "x86_64")]
        if pairs {
            // SAFETY: AVX2 was detected and both rows contain D elements.
            return unsafe { dot_avx2(weights, digits) };
        }
        weights
            .iter()
            .zip(digits)
            .map(|(&w, &d)| w as i32 * d as i32)
            .sum()
    }
}

// The vocabulary projection is exact integer arithmetic. VNNI accumulates
// pairs of signed products directly. Neither the partial sums nor the final
// sum can overflow (at most 192 * 128 * 8192).
#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx512bw,avx512vnni")]
fn dot_vnni(row: &[i8], x: &[i16]) -> i32 {
    use std::arch::x86_64::*;
    debug_assert!(row.len() == x.len() && row.len().is_multiple_of(32));
    let mut sum = _mm512_setzero_si512();
    for (a, b) in row.as_chunks::<32>().0.iter().zip(x.as_chunks::<32>().0) {
        // SAFETY: the chunks contain exactly 32 and 64 bytes respectively.
        let w = unsafe { _mm256_loadu_si256(a.as_ptr().cast()) };
        let v = unsafe { _mm512_loadu_si512(b.as_ptr().cast()) };
        sum = _mm512_dpwssd_epi32(sum, _mm512_cvtepi8_epi16(w), v);
    }
    _mm512_reduce_add_epi32(sum)
}

/// exp(x) for x <= 0 without a libm call. The relative error is below 1e-5.
#[inline(always)]
fn exp(x: f32) -> f32 {
    // Keep scalar and SIMD reductions identical. max/min also map a
    // non-finite input into the interval before the integer conversion.
    let bounded = if x > -80. { x.min(0.) } else { -80. };
    let t = bounded * std::f32::consts::LOG2_E;
    // SAFETY: t - 0.5 is finite and in [-116, -0.5], well inside i32.
    let whole = unsafe { (t - 0.5).to_int_unchecked::<i32>() };
    let z = (t - whole as f32) * std::f32::consts::LN_2;
    let p = 1. + z * (1. + z * (0.5 + z * (1. / 6. + z * (1. / 24. + z * (1. / 120. + z / 720.)))));
    p * f32::from_bits(((whole + 127) << 23) as u32)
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

/// Rotated keys and values for a single token, in layer order. Each branch
/// belongs to a complete causal prefix in the current session.
#[derive(Clone, Default)]
pub(super) struct Branch(Arc<Vec<f32>>);

struct Tree<'a> {
    // For every fresh token, indices from itself back to BOS. Cached
    // ancestors contribute keys and values but don't need new queries.
    paths: Vec<Vec<usize>>,
    branches: &'a mut [Branch],
}

enum Scope<'a> {
    All,
    Causal,
    Tree(Tree<'a>),
}

pub(super) struct Transformer<const D: usize = DIM> {
    embedding: Quantized,
    #[cfg(target_arch = "x86_64")]
    output_pairs: Vec<[i8; 32]>,
    bias: Vec<f32>,
    layers: Vec<Layer>,
    norm: Norm,
    cos: Vec<f32>,
    sin: Vec<f32>,
}

impl Transformer {
    // VNNI can evaluate 16 words at once. Pair adjacent coordinates
    // across those words instead of reducing 16 vectors to scalars.
    // Only the desktop word model pays for this extra int8 layout.
    #[cfg(target_arch = "x86_64")]
    fn pack_output(&mut self) {
        let words = &self.embedding.rows.as_chunks::<DIM>().0[2..];
        self.output_pairs.reserve(words.len() / 16 * (DIM / 2));
        for block in words.as_chunks::<16>().0 {
            for i in (0..DIM).step_by(2) {
                let mut pair = [0i8; 32];
                for (dst, word) in pair.as_chunks_mut::<2>().0.iter_mut().zip(block) {
                    *dst = [word[i], word[i + 1]];
                }
                self.output_pairs.push(pair);
            }
        }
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
        #[cfg(target_arch = "x86_64")]
        if !compact
            && vocab == output + 2
            && std::is_x86_feature_detected!("avx512bw")
            && std::is_x86_feature_detected!("avx512vnni")
        {
            model.pack_output();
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

/// Keep a distribution in input space rather than retaining all 16K logits.
/// The quantization must be identical to the dense normalizer, including ties.
pub(super) struct Distribution<const D: usize> {
    digits: [i16; D],
    step: f32,
    z: f32,
}

impl<const D: usize> Distribution<D> {
    fn quantize(x: &[f32; D]) -> ([i16; D], f32) {
        let step = x.iter().fold(1e-8f32, |a, v| a.max(v.abs())) / 8192.;
        (x.map(|v| (v / step + 8192.5) as i16 - 8192), step)
    }

    pub(super) fn new(state: &[f32; D], z: f32) -> Self {
        let (digits, step) = Self::quantize(state);
        Self { digits, step, z }
    }
}

impl<const D: usize> Transformer<D> {
    pub(super) fn log_probability(&self, row: &Distribution<D>, id: usize, skip: usize) -> f32 {
        let values = &self.embedding.rows.as_chunks::<D>().0[id];
        let dot: i32 = values
            .iter()
            .zip(&row.digits)
            .map(|(&w, &v)| w as i32 * v as i32)
            .sum();
        dot as f32 * row.step * self.embedding.scales[id] + self.bias[id - skip] - row.z
    }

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
            #[cfg(target_arch = "x86_64")]
            output_pairs: Vec::new(),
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

    /// Attention over a tree of continuations. Every token follows its
    /// parent, so a shared beginning is evaluated only once.
    fn attend_tree(&self, qkv: &mut [f32], out: &mut [f32], tree: &mut Tree, layer: usize) {
        const HALF: usize = HEAD / 2;
        for (path, row) in tree.paths.iter().zip(qkv.chunks_exact_mut(D * 3)) {
            for head in row[..2 * D].as_chunks_mut::<HEAD>().0.iter_mut() {
                for j in 0..HALF {
                    let (a, b) = (head[j], head[j + HALF]);
                    let idx = (path.len() - 1) * HALF + j;
                    head[j] = a * self.cos[idx] - b * self.sin[idx];
                    head[j + HALF] = a * self.sin[idx] + b * self.cos[idx];
                }
            }
            let kv = Arc::make_mut(&mut tree.branches[path[0]].0);
            debug_assert_eq!(kv.len(), layer * 2 * D);
            kv.extend_from_slice(&row[D..]);
        }
        out.fill(0.);
        for ((branch, query), row) in tree
            .paths
            .iter()
            .zip(qkv.chunks_exact(3 * D))
            .zip(out.as_chunks_mut::<D>().0)
        {
            for start in (0..D).step_by(HEAD) {
                let q: &[f32; HEAD] = query[start..][..HEAD].try_into().unwrap();
                let mut weights = [0.; WINDOW + 1];
                let mut max = f32::NEG_INFINITY;
                for (&i, score) in branch.iter().zip(&mut weights) {
                    let k = &tree.branches[i].0[layer * 2 * D + start..][..HEAD];
                    let mut lanes = [0.; 8];
                    for j in 0..HEAD {
                        lanes[j % 8] += q[j] * k[j];
                    }
                    *score = lanes.iter().sum::<f32>() / (HEAD as f32).sqrt();
                    max = max.max(*score);
                }
                let mut sum = 0.;
                for s in &mut weights[..branch.len()] {
                    *s = (*s - max).exp();
                    sum += *s;
                }
                let target = &mut row[start..][..HEAD];
                for (&i, weight) in branch.iter().zip(weights) {
                    let v = &tree.branches[i].0[(layer * 2 + 1) * D + start..][..HEAD];
                    let p = weight / sum;
                    for j in 0..HEAD {
                        target[j] += p * v[j];
                    }
                }
            }
        }
    }

    /// Only missing branches have embeddings in `x`. The first `start` of
    /// these are context tokens which do not need output distributions.
    pub(super) fn branches(
        &self,
        x: Vec<f32>,
        parents: &[usize],
        start: usize,
        branches: &mut [Branch],
    ) -> Vec<f32> {
        debug_assert!(parents.iter().enumerate().all(|(i, &p)| p < i.max(1)));
        let mut paths = Vec::with_capacity(x.len() / D);
        for (i, branch) in branches.iter_mut().enumerate() {
            if !branch.0.is_empty() {
                continue;
            }
            let mut path = vec![i];
            let mut at = i;
            while at > 0 {
                at = parents[at];
                path.push(at);
            }
            Arc::make_mut(&mut branch.0).reserve_exact(self.layers.len() * 2 * D);
            paths.push(path);
        }
        debug_assert_eq!(paths.len() * D, x.len());
        self.encode(x, Scope::Tree(Tree { paths, branches }), start, None, gelu)
    }

    // Use the last state for causal word prediction, or all key positions
    // after the leading context tokens for bidirectional spelling scores.
    pub(super) fn run(&self, x: Vec<f32>, causal: bool, start: usize) -> Vec<f32> {
        let scope = if causal { Scope::Causal } else { Scope::All };
        self.encode(x, scope, start, None, |wide| {
            for v in wide {
                let z = 0.797_884_6 * (*v + 0.044715 * *v * *v * *v);
                *v *= 0.5 * (1. + z.tanh());
            }
        })
    }

    // Only PIN1 uses the vector approximation. Preserve the original
    // output rounding of existing word, spelling and English models.
    pub(super) fn aligned(&self, x: Vec<f32>, start: usize, extra: Option<&Adapter>) -> Vec<f32> {
        self.encode(x, Scope::All, start, extra, gelu)
    }

    fn encode(
        &self,
        mut x: Vec<f32>,
        mut scope: Scope,
        start: usize,
        extra: Option<&Adapter>,
        activate: fn(&mut [f32]),
    ) -> Vec<f32> {
        debug_assert!(start * D < x.len());
        debug_assert!(matches!(scope, Scope::Tree(_)) || x.len() <= (WINDOW + 1) * D);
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
            match &mut scope {
                Scope::Tree(tree) => self.attend_tree(&mut wide, &mut a, tree, i),
                _ => self.attend(&mut wide, &mut a, matches!(scope, Scope::Causal)),
            }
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

    /// Keep the quantized input used by the dense softmax for subsequent
    /// sparse lookups. A tree only needs a handful of labels per row.
    pub(super) fn normalized(&self, states: &[f32], skip: usize) -> Vec<Distribution<D>> {
        #[cfg(target_arch = "x86_64")]
        if D.is_multiple_of(32)
            && std::is_x86_feature_detected!("avx512bw")
            && std::is_x86_feature_detected!("avx512vnni")
        {
            // SAFETY: both instructions and OS register support were checked.
            return unsafe { self.normalized_vnni(states, skip) };
        }
        #[cfg(target_arch = "x86_64")]
        if D.is_multiple_of(16) && std::is_x86_feature_detected!("avx2") {
            // SAFETY: the OS and CPU support AVX2. The arithmetic is identical.
            return unsafe { self.normalized_avx2(states, skip) };
        }
        #[cfg(target_arch = "aarch64")]
        if std::arch::is_aarch64_feature_detected!("dotprod") {
            // SAFETY: the hardware dot-product extension was checked above.
            return unsafe { self.normalized_bytes(states, skip) };
        }
        self.normalize(states, skip, |row, x| {
            row.iter().zip(x).map(|(&w, &v)| w as i32 * v as i32).sum()
        })
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx2")]
    fn normalized_avx2(&self, states: &[f32], skip: usize) -> Vec<Distribution<D>> {
        self.normalize(states, skip, |row, x| dot_avx2(row, x))
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx512bw,avx512vnni")]
    fn normalized_vnni(&self, states: &[f32], skip: usize) -> Vec<Distribution<D>> {
        if skip != 2 || self.output_pairs.is_empty() {
            return self.normalize(states, skip, |row, x| dot_vnni(row, x));
        }
        let mut inputs: Vec<_> = states
            .as_chunks::<D>()
            .0
            .iter()
            .map(|x| (Distribution::new(x, 0.), vec![0.; self.bias.len()]))
            .collect();
        let scales = &self.embedding.scales[skip..];
        let mut offset = 0;
        for block in self.output_pairs.chunks_exact(D / 2) {
            let (batches, rest) = inputs.as_chunks_mut::<4>();
            for batch in batches {
                Self::score_block(batch, block, offset, scales, &self.bias);
            }
            // Share each weight load for the short final batch as well.
            // Most keystrokes only introduce a few new prefix states.
            match rest {
                [] => {}
                [one] => {
                    Self::score_block(std::array::from_mut(one), block, offset, scales, &self.bias)
                }
                [_, _] => Self::score_block::<2>(
                    rest.try_into().unwrap(),
                    block,
                    offset,
                    scales,
                    &self.bias,
                ),
                _ => Self::score_block::<3>(
                    rest.try_into().unwrap(),
                    block,
                    offset,
                    scales,
                    &self.bias,
                ),
            }
            offset += 16;
        }
        let rows = self.embedding.rows.as_chunks::<D>().0;
        for (state, values) in &mut inputs {
            for j in offset..values.len() {
                values[j] =
                    dot_vnni(&rows[skip + j], &state.digits) as f32 * state.step * scales[j]
                        + self.bias[j];
            }
        }
        Self::finish(inputs)
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx512bw,avx512vnni")]
    #[inline]
    fn score_block<const K: usize>(
        batch: &mut [(Distribution<D>, Vec<f32>); K],
        weights: &[[i8; 32]],
        start: usize,
        scales: &[f32],
        bias: &[f32],
    ) {
        use std::arch::x86_64::*;
        let mut sums = [_mm512_setzero_si512(); K];
        for (i, pair) in weights.iter().enumerate() {
            // SAFETY: a packed pair consists of exactly 32 bytes.
            let w = _mm512_cvtepi8_epi16(unsafe { _mm256_loadu_si256(pair.as_ptr().cast()) });
            for (sum, (row, _)) in sums.iter_mut().zip(&*batch) {
                let [a, b] = row.digits.as_chunks::<2>().0[i];
                let v = i32::from(a as u16) | (i32::from(b) << 16);
                *sum = _mm512_dpwssd_epi32(*sum, w, _mm512_set1_epi32(v));
            }
        }
        // The sums fit in i32 (192 * 128 * 8192). Scale after
        // the integer dot product, in the same order as the scalar path.
        let s = &scales[start..start + 16];
        let b = &bias[start..start + 16];
        // SAFETY: these two slices and the destination are 16 floats each.
        let scales = unsafe { _mm512_loadu_ps(s.as_ptr()) };
        let bias = unsafe { _mm512_loadu_ps(b.as_ptr()) };
        for (sum, (row, out)) in sums.into_iter().zip(batch) {
            let target = &mut out[start..start + 16];
            let dot = _mm512_mul_ps(_mm512_cvtepi32_ps(sum), _mm512_set1_ps(row.step));
            let value = _mm512_add_ps(_mm512_mul_ps(dot, scales), bias);
            // SAFETY: target has 16 writable floats and does not need alignment.
            unsafe { _mm512_storeu_ps(target.as_mut_ptr(), value) };
        }
    }

    // Express each signed i16 as hi * 128 + lo, with 0 <= lo < 128.
    // The dense projection uses [-8192,8192], so both parts fit in i8.
    // Splitting once per block lets LLVM use two independent SDOTs with
    // the same weights. Recombine in i32 before applying any float scale.
    #[cfg(any(target_arch = "aarch64", test))]
    #[cfg_attr(target_arch = "aarch64", target_feature(enable = "dotprod"))]
    fn normalized_bytes(&self, states: &[f32], skip: usize) -> Vec<Distribution<D>> {
        self.normalize_prepared(
            states,
            skip,
            |x| (x.map(|v| (v >> 7) as i8), x.map(|v| (v & 127) as i8)),
            |weights, _, (hi, lo)| {
                let (mut a, mut b) = (0i32, 0i32);
                for i in 0..D {
                    a += i32::from(weights[i]) * i32::from(hi[i]);
                    b += i32::from(weights[i]) * i32::from(lo[i]);
                }
                a * 128 + b
            },
        )
    }

    #[inline(always)]
    fn normalize(
        &self,
        states: &[f32],
        skip: usize,
        dot: impl Fn(&[i8; D], &[i16; D]) -> i32,
    ) -> Vec<Distribution<D>> {
        self.normalize_prepared(states, skip, |_| (), |w, x, _| dot(w, x))
    }

    #[inline(always)]
    fn normalize_prepared<T>(
        &self,
        states: &[f32],
        skip: usize,
        prepare: impl Fn(&[i16; D]) -> T,
        dot: impl Fn(&[i8; D], &[i16; D], &T) -> i32,
    ) -> Vec<Distribution<D>> {
        let mut inputs: Vec<_> = states
            .as_chunks::<D>()
            .0
            .iter()
            .map(|x| (Distribution::new(x, 0.), vec![0.; self.bias.len()]))
            .collect();
        let rows = &self.embedding.rows.as_chunks::<D>().0[skip..];
        let scales = &self.embedding.scales[skip..];
        // Keep a block of the output matrix in the cache for all states.
        for (i, block) in rows.chunks(128).enumerate() {
            let start = i * 128;
            for (state, out) in &mut inputs {
                // Fixed length, no capacity checks on every vocabulary item.
                let prepared = prepare(&state.digits);
                let mut target = out[start..].iter_mut();
                for (j, row) in block.iter().enumerate() {
                    *target.next().unwrap() =
                        dot(row, &state.digits, &prepared) as f32 * state.step * scales[start + j]
                            + self.bias[start + j];
                }
            }
        }
        Self::finish(inputs)
    }

    #[inline(always)]
    fn finish(inputs: Vec<(Distribution<D>, Vec<f32>)>) -> Vec<Distribution<D>> {
        let mut result = Vec::with_capacity(inputs.len());
        for (mut state, out) in inputs {
            // Fixed-size chunks let the compiler vectorize the polynomial
            // without changing the original eight independent reductions.
            let (chunks, tail) = out.as_chunks::<8>();
            let mut maxima = [f32::NEG_INFINITY; 8];
            for chunk in chunks {
                for i in 0..8 {
                    if chunk[i] > maxima[i] {
                        maxima[i] = chunk[i];
                    }
                }
            }
            let peak = maxima
                .into_iter()
                .chain(tail.iter().copied())
                .fold(f32::NEG_INFINITY, f32::max);
            let mut lanes = [0f32; 8];
            for chunk in chunks {
                for i in 0..8 {
                    lanes[i] += exp(chunk[i] - peak);
                }
            }
            for (sum, v) in lanes.iter_mut().zip(tail) {
                *sum += exp(v - peak);
            }
            state.z = peak + lanes.iter().sum::<f32>().ln();
            result.push(state);
        }
        result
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
        // Decode these labels many times while scoring a beam of initials.
        // Select the integer dot product once per state, outside the hot loop.
        let product = sparse_product();
        let rows = self.rows.as_chunks::<D>().0;
        move |i| {
            let dot = product(&rows[skip + i], &digits);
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

    // One layer with arbitrary weights in the PLQ3 layout.
    fn network(compact: bool) -> Transformer {
        network_with_vocabulary(compact, 16)
    }

    fn network_with_vocabulary(compact: bool, vocab: usize) -> Transformer {
        let mut bytes = Vec::new();
        let mut seed = 7u32;
        let mut next = move || {
            seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12345);
            seed >> 16
        };
        let mut floats = |bytes: &mut Vec<u8>, n: usize, base: f32, scale: f32| {
            for _ in 0..n {
                let v = base + scale * (next() % 1000) as f32 / 1000.;
                bytes.extend(v.to_le_bytes());
            }
        };
        let matrix = |bytes: &mut Vec<u8>, rows: usize, cols: usize| {
            bytes.extend((0..rows * cols).map(|i| (i * 37 % 251) as u8));
            for _ in 0..rows {
                bytes.extend(0.0007f32.to_le_bytes());
            }
        };
        floats(&mut bytes, vocab - 2, 0., 1.);
        matrix(&mut bytes, vocab, DIM);
        for _ in 0..2 {
            floats(&mut bytes, DIM, 0.5, 1.);
            floats(&mut bytes, DIM, -0.5, 1.);
        }
        matrix(&mut bytes, 3 * DIM, DIM);
        matrix(&mut bytes, DIM, DIM);
        matrix(&mut bytes, 3 * DIM, DIM);
        floats(&mut bytes, 3 * DIM, 0., 0.1);
        matrix(&mut bytes, DIM, 3 * DIM);
        floats(&mut bytes, DIM, 0., 0.1);
        floats(&mut bytes, DIM, 0.5, 1.);
        floats(&mut bytes, DIM, -0.5, 1.);
        floats(&mut bytes, (WINDOW + 1) * HEAD, -1., 2.);
        Transformer::read_tiled(&bytes, vocab, vocab - 2, 1, compact).unwrap()
    }

    #[test]
    fn a_tree_scores_every_branch_like_its_own_sentence() {
        let net = network(true);
        let embed = |ids: &[usize]| {
            let mut x = vec![0.; ids.len() * DIM];
            for (&id, row) in ids.iter().zip(x.as_chunks_mut::<DIM>().0) {
                net.embedding(id, row);
            }
            x
        };
        // 0 3 4 is shared. It continues with 5 6 or with 7.
        let parents = [0, 0, 1, 2, 3, 2];
        let mut memory = vec![Branch::default(); 6];
        let tree = net.branches(embed(&[0, 3, 4, 5, 6, 7]), &parents, 0, &mut memory);
        let cached = memory[2].clone();
        for i in [3, 4, 5] {
            memory[i] = Branch::default();
        }
        let incremental = net.branches(embed(&[5, 6, 7]), &parents, 0, &mut memory);
        assert!(Arc::ptr_eq(&cached.0, &memory[2].0));
        assert_eq!(incremental, tree[3 * DIM..]);
        for (ids, at) in [
            (&[0, 3, 4, 5, 6][..], 4),
            (&[0, 3, 4, 7], 5),
            (&[0, 3, 4], 2),
        ] {
            let alone = net.run(embed(ids), true, ids.len() - 1);
            for (a, b) in alone.iter().zip(&tree[at * DIM..]) {
                assert!((a - b).abs() < 1e-3, "{ids:?}: {a} vs {b}");
            }
        }
    }

    #[test]
    fn normalizers_match_the_plain_definition() {
        // Exercise multiple packed blocks, an incomplete vocabulary
        // block and both full and partial batches of query rows.
        let net = network_with_vocabulary(false, 149);
        let states: Vec<f32> = (0..7 * DIM).map(|i| (i % 29) as f32 / 9. - 1.5).collect();
        let rows = net.normalized(&states, 2);
        assert_eq!(rows.len(), 7);
        let scalar = net.normalize(&states, 2, |w, x| {
            w.iter().zip(x).map(|(&a, &b)| a as i32 * b as i32).sum()
        });
        let check = |actual: &[Distribution<DIM>]| {
            for (a, b) in actual.iter().zip(&scalar) {
                assert_eq!(a.digits, b.digits);
                assert_eq!(a.step, b.step);
                assert_eq!(a.z, b.z);
            }
        };
        check(&rows);
        #[cfg(not(target_arch = "aarch64"))]
        check(&net.normalized_bytes(&states, 2));
        check(&network_with_vocabulary(true, 149).normalized(&states, 2));
        #[cfg(target_arch = "x86_64")]
        if std::is_x86_feature_detected!("avx2") {
            // SAFETY: supported by this CPU and OS, including on VNNI hosts.
            check(&unsafe { net.normalized_avx2(&states, 2) });
        }
        for (state, row) in states.as_chunks::<DIM>().0.iter().zip(rows) {
            // Original scalar softmax, including the reduction order for
            // a partial last block. A cached normalizer must be bit exact.
            let raw: Vec<_> = net.embedding.rows.as_chunks::<DIM>().0[2..]
                .iter()
                .enumerate()
                .map(|(i, weights)| {
                    let dot: i32 = weights
                        .iter()
                        .zip(&row.digits)
                        .map(|(&w, &x)| i32::from(w) * i32::from(x))
                        .sum();
                    dot as f32 * row.step * net.embedding.scales[i + 2] + net.bias[i]
                })
                .collect();
            let peak = raw.iter().copied().fold(f32::NEG_INFINITY, f32::max);
            let mut lanes = [0f32; 8];
            for chunk in raw.chunks(8) {
                for (sum, v) in lanes.iter_mut().zip(chunk) {
                    *sum += exp(v - peak);
                }
            }
            assert_eq!(
                row.z.to_bits(),
                (peak + lanes.iter().sum::<f32>().ln()).to_bits()
            );
            let logit = net.logits(state, 2);
            let mut sum = 0f64;
            for i in 0..net.bias.len() {
                let v = net.log_probability(&row, i + 2, 2) + row.z;
                assert!((v - logit(i)).abs() < 0.01, "{v} vs {}", logit(i));
                sum += (v as f64).exp();
            }
            assert!((row.z as f64 - sum.ln()).abs() < 1e-3);
        }
        for x in [0., -0.3, -1., -7.7, -40.] {
            assert!((exp(x) / x.exp() - 1.).abs() < 1e-4, "{x}");
        }
    }

    #[test]
    fn sparse_label_products_match_signed_scalar_sums() {
        fn check<const D: usize>() {
            let product = sparse_product::<D>();
            let mut digits = [-8192; D];
            assert_eq!(product(&[-128; D], &digits), 128 * 8192 * D as i32);
            for step in 0..17 {
                let weights = std::array::from_fn(|j| ((j * 101 + step * 17) % 256) as i8);
                for (j, d) in digits.iter_mut().enumerate() {
                    *d = ((j * 947 + step * 53) % 16385) as i16 - 8192;
                }
                let expected: i32 = weights
                    .iter()
                    .zip(digits)
                    .map(|(&w, d)| i32::from(w) * i32::from(d))
                    .sum();
                assert_eq!(product(&weights, &digits), expected);
            }
        }
        check::<35>();
        check::<96>();
        check::<128>();
        check::<192>();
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
        for n in 0..=17 {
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
                let mut actual = vec![f32::NAN; size * n];
                net.project::<4>(&x, &mut actual);
                assert_eq!(reference, actual);
                actual.fill(f32::NAN);
                net.project::<8>(&x, &mut actual);
                assert_eq!(reference, actual);
                actual.fill(f32::NAN);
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
            projection.project::<4>(x, &mut actual);
            assert_eq!(reference, actual);
            #[cfg(target_arch = "x86_64")]
            if std::is_x86_feature_detected!("avx2") {
                // Also exercise AVX2 on hosts where run selects AVX512F.
                actual.fill(f32::NAN);
                // SAFETY: guarded by the runtime feature test above.
                unsafe { projection.wide(x, &mut actual) };
                assert_eq!(reference, actual);
            }
            actual.fill(f32::NAN);
            projection.run(x, &mut actual);
            assert_eq!(reference, actual);
        }
    }
}
