//! shurufa-engine：跨平台输入法候选词预测引擎（原型）
//!
//! 模块划分：
//! - `pinyin`  输入码切分（全拼；九键/双拼/五笔可替换此层）
//! - `lexicon` 词典与简拼索引
//! - `lm`      系统 n-gram
//! - `user`    本地用户模型（衰减计数、场景、造词、历史）
//! - `neural`  小型 Transformer 重排接口与 tract 实现
//! - `cloud`   联网预测预留接口
//! - `engine`  融合解码与上屏流程
//! - `ffi`     C ABI，供 Windows/macOS/Linux/Android/iOS 前端调用

pub mod cloud;
pub mod engine;
pub mod ffi;
pub mod lexicon;
pub mod lm;
pub mod neural;
pub mod pinyin;
pub mod user;

pub use engine::{Candidate, Config, Engine, SelectResult, Source};
