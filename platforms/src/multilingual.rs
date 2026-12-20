//! Inference for the three fixed PLP1 formats. Dimensions and tensors mirror
//! LanguageNetwork, DailyCompact and RecurrentNetwork on Android. No executable
//! graph, plugin, dynamic shape or host callback is loaded from a pack.
use crate::catalog::invalid;
use std::io;
type Floats = Vec<f32>;

struct Input<'a>(&'a [u8]);
impl Input<'_> {
    fn take(&mut self, n: usize) -> io::Result<&[u8]> {
        let (s, rest) = self
            .0
            .split_at_checked(n)
            .ok_or_else(|| invalid("truncated tensor"))?;
        self.0 = rest;
        Ok(s)
    }
    fn n(&mut self) -> io::Result<usize> {
        Ok(u32::from_be_bytes(self.take(4)?.try_into().unwrap()) as usize)
    }
    fn vector(&mut self, n: usize) -> io::Result<Floats> {
        self.take(n * 4)?
            .as_chunks::<4>()
            .0
            .iter()
            .map(|&v| {
                let x = f32::from_be_bytes(v);
                if x.abs() < 64. {
                    Ok(x)
                } else {
                    Err(invalid("model parameter"))
                }
            })
            .collect()
    }
    fn matrix(&mut self, rows: usize, d: usize) -> io::Result<Floats> {
        let scales = self.vector(rows)?;
        let mut out = Vec::with_capacity(rows * d);
        for scale in scales {
            if !(scale > 0. && scale < 0.25) {
                return Err(invalid("quantization scale"));
            }
            out.extend(self.take(d)?.iter().map(|&x| (x as i8 as f32) * scale));
        }
        Ok(out)
    }
    fn tensor(&mut self, n: usize) -> io::Result<Floats> {
        let scale = self.vector(1)?[0];
        if !(scale > 0. && scale < 0.002) {
            return Err(invalid("legacy quantization scale"));
        }
        Ok(self
            .take(n * 2)?
            .as_chunks::<2>()
            .0
            .iter()
            .map(|&v| i16::from_be_bytes(v) as f32 * scale)
            .collect())
    }
    fn layer(&mut self, d: usize, out: usize) -> io::Result<Layer> {
        Ok(Layer {
            w: self.tensor(d * out)?,
            b: self.tensor(out)?,
        })
    }
}

fn row(a: &[f32], id: usize, d: usize) -> &[f32] {
    let i = if id < a.len() / d { id } else { 1 };
    &a[i * d..i * d + d]
}
fn dot(a: &[f32], b: &[f32]) -> f32 {
    debug_assert_eq!(a.len(), b.len());
    let mut sums = [0.; 4];
    for (x, w) in a.as_chunks::<4>().0.iter().zip(b.as_chunks::<4>().0) {
        for j in 0..4 {
            sums[j] += x[j] * w[j];
        }
    }
    (sums[0] + sums[1]) + (sums[2] + sums[3])
}
fn project(x: &[f32], weights: &[f32], bias: &[f32]) -> Floats {
    weights
        .chunks_exact(x.len())
        .zip(bias)
        .map(|(w, b)| dot(x, w) + b)
        .collect()
}
fn softmax(logits: &mut [f32]) {
    let peak = logits.iter().copied().fold(f32::NEG_INFINITY, f32::max);
    let mut total = 0.;
    for v in logits.iter_mut() {
        *v = (*v - peak).exp();
        total += *v as f64;
    }
    for v in logits {
        *v = (*v as f64 / total) as f32;
    }
}
fn add(x: &mut [f32], v: &[f32]) {
    for (i, j) in x.iter_mut().zip(v) {
        *i += *j;
    }
}
fn norm(x: &mut [f32], scale: &[f32], shift: &[f32]) {
    let mu = x.iter().map(|&v| v as f64).sum::<f64>() / x.len() as f64;
    let var = x.iter().map(|&v| (v as f64 - mu).powi(2)).sum::<f64>() / x.len() as f64;
    let inv = (var + 1e-5).sqrt().recip();
    for (i, a) in x.iter_mut().enumerate() {
        *a = ((*a as f64 - mu) * inv * scale[i] as f64 + shift[i] as f64) as f32;
    }
}
fn window(ids: &[usize], limit: usize) -> &[usize] {
    let a = &ids[ids.len().saturating_sub(limit)..];
    &a[a.iter().rposition(|&x| x == 0).map_or(0, |i| i + 1)..]
}
fn attention(q: &[f32], keys: &[&[f32]], values: &[&[f32]]) -> Floats {
    let d = q.len() / 4;
    let mut out = vec![0.; q.len()];
    let mut weights = vec![0.; keys.len()];
    for h in (0..q.len()).step_by(d) {
        for (i, k) in keys.iter().enumerate() {
            weights[i] = dot(&q[h..h + d], &k[h..h + d]) / (d as f32).sqrt();
        }
        softmax(&mut weights);
        for (v, &w) in values.iter().zip(&weights) {
            for j in h..h + d {
                out[j] += w * v[j];
            }
        }
    }
    out
}

struct Layer {
    w: Floats,
    b: Floats,
}
impl Layer {
    fn run(&self, x: &[f32]) -> Floats {
        project(x, &self.w, &self.b)
    }
    fn normalize(&self, x: &mut [f32]) {
        norm(x, &self.w, &self.b);
    }
}
struct Legacy {
    d: usize,
    n: usize,
    embed: Floats,
    position: Floats,
    q: Layer,
    k: Layer,
    v: Layer,
    o: Layer,
    norm: Layer,
    up: Layer,
    down: Layer,
    last: Layer,
    head: Layer,
}
impl Legacy {
    fn read(r: &mut Input, classes: usize, keys: bool) -> io::Result<Self> {
        let (size, d, n) = (r.n()?, r.n()?, r.n()?);
        if size < 4
            || r.n()? != 4
            || if keys {
                size != classes + 2 || d != 32 || n != 16
            } else {
                size > 4096 || size > classes + 2 || d != 48 || n != 8
            }
        {
            return Err(invalid("PLT1 dimensions"));
        }
        Ok(Self {
            d,
            n,
            embed: r.tensor(size * d)?,
            position: r.tensor(n * d)?,
            q: r.layer(d, d)?,
            k: r.layer(d, d)?,
            v: r.layer(d, d)?,
            o: r.layer(d, d)?,
            norm: r.layer(1, d)?,
            up: r.layer(d, 2 * d)?,
            down: r.layer(2 * d, d)?,
            last: r.layer(1, d)?,
            head: r.layer(d, size - 2)?,
        })
    }
    fn next(&self, ids: &[usize]) -> Floats {
        let mut keys = Vec::with_capacity(self.n);
        let mut values = Vec::with_capacity(self.n);
        let mut x = vec![];
        for t in 0..self.n {
            let id = (ids.len() + t).checked_sub(self.n).map_or(0, |i| ids[i]);
            x = row(&self.embed, id, self.d).to_vec();
            add(&mut x, row(&self.position, t, self.d));
            keys.push(self.k.run(&x));
            values.push(self.v.run(&x));
        }
        fn kv(v: &[Floats]) -> Vec<&[f32]> {
            v.iter().map(Vec::as_slice).collect()
        }
        let att = attention(&self.q.run(&x), &kv(&keys), &kv(&values));
        add(&mut x, &self.o.run(&att));
        self.norm.normalize(&mut x);
        let mut ff = self.up.run(&x);
        for f in &mut ff {
            *f = f.max(0.);
        }
        add(&mut x, &self.down.run(&ff));
        self.last.normalize(&mut x);
        self.head.run(&x)
    }
}

struct Gru {
    d: usize,
    h: usize,
    n: usize,
    embed: Floats,
    input: Layer,
    state: Layer,
    proj: Layer,
    scale: Floats,
    shift: Floats,
    bias: Floats,
}
impl Gru {
    fn read(r: &mut Input, classes: usize, keys: bool) -> io::Result<Self> {
        let (size, d, h, n) = (r.n()?, r.n()?, r.n()?, r.n()?);
        if r.n()? != keys as usize
            || if keys {
                (size, d, h, n) != (classes + 2, 32, 112, 24)
            } else {
                classes < 8190 || (size, d, h, n) != (8192, 96, 160, 16)
            }
        {
            return Err(invalid("PLG1 dimensions"));
        }
        let k = 3 * h;
        let outputs = if keys { classes } else { d };
        let embed = r.matrix(size, d)?;
        let iw = r.matrix(k, d)?;
        let sw = r.matrix(k, h)?;
        Ok(Self {
            d,
            h,
            n,
            embed,
            input: Layer {
                w: iw,
                b: r.vector(k)?,
            },
            state: Layer {
                w: sw,
                b: r.vector(k)?,
            },
            proj: Layer {
                w: r.matrix(outputs, h)?,
                b: r.vector(outputs)?,
            },
            scale: r.vector(if keys { 0 } else { d })?,
            shift: r.vector(if keys { 0 } else { d })?,
            bias: r.vector(if keys { 0 } else { size - 2 })?,
        })
    }
    fn next(&self, ids: &[usize]) -> Floats {
        let mut h = vec![0.; self.h];
        for id in std::iter::once(0).chain(window(ids, self.n).iter().copied()) {
            let x = self.input.run(row(&self.embed, id, self.d));
            let s = self.state.run(&h);
            for i in 0..self.h {
                let gate = |j: usize| 1. / (1. + (-x[j] - s[j]).exp());
                let (r, z) = (gate(i), gate(i + self.h));
                let j = i + 2 * self.h;
                let candidate = (x[j] + r * s[j]).tanh();
                h[i] = candidate + z * (h[i] - candidate);
            }
        }
        let mut proj = self.proj.run(&h);
        if self.bias.is_empty() {
            return proj;
        }
        norm(&mut proj, &self.scale, &self.shift);
        project(&proj, &self.embed[2 * self.d..], &self.bias)
    }
}

const D: usize = 80;
struct Block {
    a: Floats,
    b: Floats,
    qkv: Layer,
    out: Layer,
    up: Layer,
    down: Layer,
}
struct Compact {
    embed: Floats,
    bias: Floats,
    layers: Vec<Block>,
    last: Floats,
}
impl Compact {
    fn read(r: &mut Input, classes: usize) -> io::Result<Self> {
        if classes < 8190 || r.take(8)? != [32, 0, 0, 80, 0, 16, 0, 4] {
            return Err(invalid("PLT2 dimensions"));
        }
        let bias = r.vector(8190)?;
        let embed = r.matrix(8192, D)?;
        let mut layers = vec![];
        for _ in 0..4 {
            layers.push(Block {
                a: r.vector(2 * D)?,
                b: r.vector(2 * D)?,
                qkv: Layer {
                    w: r.matrix(3 * D, D)?,
                    b: vec![0.; 3 * D],
                },
                out: Layer {
                    w: r.matrix(D, D)?,
                    b: vec![0.; D],
                },
                up: Layer {
                    w: r.matrix(3 * D, D)?,
                    b: r.vector(3 * D)?,
                },
                down: Layer {
                    w: r.matrix(D, 3 * D)?,
                    b: r.vector(D)?,
                },
            });
        }
        Ok(Self {
            embed,
            bias,
            layers,
            last: r.vector(2 * D)?,
        })
    }
    fn next(&self, ids: &[usize]) -> Floats {
        let mut xs: Vec<Floats> = std::iter::once(0)
            .chain(window(ids, 16).iter().copied())
            .map(|id| {
                row(&self.embed, id, D)
                    .iter()
                    .map(|v| v * (D as f32).sqrt())
                    .collect()
            })
            .collect();
        let last = xs.len() - 1;
        for (index, layer) in self.layers.iter().enumerate() {
            let qkv: Vec<_> = xs
                .iter()
                .enumerate()
                .map(|(i, x)| {
                    let mut t = x.clone();
                    norm(&mut t, &layer.a, &layer.a[D..]);
                    let mut a = layer.qkv.run(&t);
                    for k in 0..10 {
                        let angle = i as f64 * 1000f64.powf(-(k as f64) / 10.);
                        let (s, c) = (angle.sin() as f32, angle.cos() as f32);
                        for p in (k..2 * D).step_by(20) {
                            let (x, y) = (a[p], a[p + 10]);
                            a[p] = x * c - y * s;
                            a[p + 10] = x * s + y * c;
                        }
                    }
                    a
                })
                .collect();
            let keys: Vec<_> = qkv.iter().map(|a| &a[D..2 * D]).collect();
            let values: Vec<_> = qkv.iter().map(|a| &a[2 * D..]).collect();
            for i in (if index == 3 { last } else { 0 })..=last {
                let att = attention(&qkv[i][..D], &keys[..=i], &values[..=i]);
                let x = &mut xs[i];
                add(x, &layer.out.run(&att));
                let mut t = x.clone();
                norm(&mut t, &layer.b, &layer.b[D..]);
                let mut ff = layer.up.run(&t);
                for v in &mut ff {
                    let u = *v;
                    *v = 0.5 * u * (1. + (0.7978846 * (u + 0.044715 * u * u * u)).tanh());
                }
                add(x, &layer.down.run(&ff));
            }
        }
        norm(&mut xs[last], &self.last, &self.last[D..]);
        project(&xs[last], &self.embed[2 * D..], &self.bias)
    }
}
enum Network {
    Legacy(Box<Legacy>),
    Compact(Box<Compact>),
    Gru(Box<Gru>),
}
pub struct Model(Network);
impl Model {
    pub fn parse(bytes: &[u8], classes: usize, keys: bool) -> io::Result<Self> {
        if keys && !(2..=64).contains(&classes) || classes > 100000 {
            return Err(invalid("model label count"));
        }
        let mut r = Input(bytes);
        let model = match r.take(4)? {
            b"PLT1" => Network::Legacy(Box::new(Legacy::read(&mut r, classes, keys)?)),
            b"PLG1" => Network::Gru(Box::new(Gru::read(&mut r, classes, keys)?)),
            b"PLT2" if !keys => Network::Compact(Box::new(Compact::read(&mut r, classes)?)),
            _ => return Err(invalid("unknown language network")),
        };
        if !r.0.is_empty() {
            return Err(invalid("trailing model data"));
        }
        Ok(Self(model))
    }
    pub fn next(&self, ids: &[usize]) -> Floats {
        let mut p = match &self.0 {
            Network::Legacy(m) => m.next(ids),
            Network::Gru(m) => m.next(ids),
            Network::Compact(m) => m.next(ids),
        };
        softmax(&mut p);
        p
    }
}
