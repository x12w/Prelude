//! C ABI。各平台前端（TSF/C++、IMK/Swift、fcitx5/C++、Android/Kotlin JNI、iOS 键盘扩展/Swift）
//! 只依赖这几个函数。正式版建议用 UniFFI 生成 Kotlin/Swift 绑定，原型先手写。
//!
//! 字符串均为 UTF-8；返回的字符串需用 `shurufa_free_string` 释放。
//! 候选结果格式：每行一个候选 "文本\t消耗输入字节数"。

use std::ffi::{c_char, c_int, CStr, CString};
use std::path::Path;

use crate::engine::{Candidate, Engine};

pub struct Handle {
    engine: Engine,
    last_input: String,
    last: Vec<Candidate>,
}

impl Handle {
    fn invalidate(&mut self) {
        self.last.clear();
        self.last_input.clear();
    }
}

unsafe fn cstr<'a>(p: *const c_char) -> &'a str {
    if p.is_null() {
        return "";
    }
    CStr::from_ptr(p).to_str().unwrap_or("")
}

fn out(s: String) -> *mut c_char {
    CString::new(s)
        .map(|c| c.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn fmt(c: &[Candidate]) -> String {
    c.iter()
        .map(|c| format!("{}\t{}", c.text, c.consumed))
        .collect::<Vec<_>>()
        .join("\n")
}

/// # Safety
/// `data_dir` 为合法 C 字符串
#[no_mangle]
pub unsafe extern "C" fn shurufa_open(data_dir: *const c_char) -> *mut Handle {
    match Engine::open(Path::new(cstr(data_dir))) {
        Ok(engine) => Box::into_raw(Box::new(Handle {
            engine,
            last_input: String::new(),
            last: vec![],
        })),
        Err(_) => std::ptr::null_mut(),
    }
}

/// # Safety
/// `h` 来自 `shurufa_open`
#[no_mangle]
pub unsafe extern "C" fn shurufa_close(h: *mut Handle) {
    if !h.is_null() {
        drop(Box::from_raw(h));
    }
}

/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_query(h: *mut Handle, input: *const c_char) -> *mut c_char {
    let h = &mut *h;
    h.last_input = cstr(input).to_string();
    h.last = h.engine.query(&h.last_input);
    out(fmt(&h.last))
}

/// 展开原查询的同音首字。结果与 shurufa_query 格式相同，按输入码消耗量区分切法。
/// # Safety
/// 指针合法，input 为以 NUL 结尾的 UTF-8 字符串。
#[no_mangle]
pub unsafe extern "C" fn shurufa_query_expanded(
    h: *mut Handle,
    input: *const c_char,
) -> *mut c_char {
    let h = &mut *h;
    h.last_input = cstr(input).to_string();
    h.last = h.engine.query_expanded(&h.last_input);
    out(fmt(&h.last))
}

/// 选中上次查询结果中的第 index 个候选。返回剩余输入码；整段完成时 *committed 指向上屏文本（需释放），否则为 NULL。
/// 约定：一次选择后上次的候选列表即失效（重复选择、越界返回原输入且 *committed 为 NULL）；部分上屏后请对返回的剩余输入码重新 query。
/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_select(
    h: *mut Handle,
    index: c_int,
    committed: *mut *mut c_char,
) -> *mut c_char {
    let h = &mut *h;
    // 先初始化输出：无效选择时调用方不会读到上一次的结果
    if !committed.is_null() {
        *committed = std::ptr::null_mut();
    }
    if index < 0 {
        return out(h.last_input.clone());
    }
    // 一次选择后候选列表失效：重复选择或越界都不提交、不学习；部分上屏后需对剩余输入码重新 query
    let Some(c) = h.last.get(index as usize).cloned() else {
        return out(h.last_input.clone());
    };
    h.last.clear();
    let input = h.last_input.clone();
    let r = h.engine.select(&input, &c);
    h.last_input = r.remaining.clone();
    if !committed.is_null() {
        *committed = r.commit.map(out).unwrap_or(std::ptr::null_mut());
    }
    out(r.remaining)
}

/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_predict(h: *mut Handle, k: c_int) -> *mut c_char {
    let h = &mut *h;
    h.last_input.clear();
    h.last = h.engine.predict_next(k.max(0) as usize);
    out(fmt(&h.last))
}

/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_set_context(h: *mut Handle, text: *const c_char) {
    (*h).invalidate();
    (*h).engine.set_context(cstr(text));
}

/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_set_scene(h: *mut Handle, scene: *const c_char) {
    (*h).invalidate();
    (*h).engine.set_scene(cstr(scene));
}

/// 隐私模式（密码框、无痕模式等前端应自动开启）
/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_set_privacy(h: *mut Handle, on: c_int) {
    (*h).invalidate();
    (*h).engine.set_privacy(on != 0);
}

/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_save_user(h: *mut Handle, path: *const c_char) -> c_int {
    (*h).engine.save_user(Path::new(cstr(path))).is_ok() as c_int
}

/// # Safety
/// 指针合法
#[no_mangle]
pub unsafe extern "C" fn shurufa_load_user(h: *mut Handle, path: *const c_char) -> c_int {
    (*h).invalidate();
    (*h).engine.load_user(Path::new(cstr(path))).is_ok() as c_int
}

/// # Safety
/// `s` 来自本库
#[no_mangle]
pub unsafe extern "C" fn shurufa_free_string(s: *mut c_char) {
    if !s.is_null() {
        drop(CString::from_raw(s));
    }
}
