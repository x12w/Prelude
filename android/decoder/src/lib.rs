//! Android adapter for the shared Rust decoder. No app paths, files,
//! sessions or Java references are retained here.
use jni::{
    objects::{JClass, JString},
    sys::{jcharArray, jint},
    JNIEnv,
};
use std::panic::{catch_unwind, AssertUnwindSafe};

mod learning;
mod words;

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;

// No unwinding across JNI. Preserve any pending VM exception (including
// OOM), and never use input or history text in exception messages.
fn call<'a, T: Default>(mut env: JNIEnv<'a>, f: impl FnOnce(&mut JNIEnv<'a>) -> Result<T>) -> T {
    if let Ok(Ok(value)) = catch_unwind(AssertUnwindSafe(|| f(&mut env))) {
        return value;
    }
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new(
            "java/lang/IllegalStateException",
            "Invalid decoder operation",
        );
    }
    T::default()
}

fn string(env: &mut JNIEnv, value: &JString) -> Result<String> {
    Ok(env.get_string(value)?.into())
}

// A single primitive array per batch. No JNI object construction per term,
// no modified-UTF-8 reinterpretation and no native memory owned by the VM.
fn chars(env: &JNIEnv, data: &[u16]) -> Result<jcharArray> {
    if data.is_empty() {
        return Ok(std::ptr::null_mut());
    }
    let output = env.new_char_array(data.len().try_into()?)?;
    env.set_char_array_region(&output, 0, data)?;
    Ok(output.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_version(_: JNIEnv, _: JClass) -> jint {
    4
}
