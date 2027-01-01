//! Stateless calls only. Authorization and rollback remain with the owner of
//! the live profile. Only explicitly approved rows can reach examples().
use crate::{call, chars, string};
use jni::{
    objects::{JClass, JString},
    sys::{jboolean, jcharArray, jdouble, jlong},
    JNIEnv,
};
use shurufa_decoder::{
    learning::{self, Example},
    review,
};

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_check(
    env: JNIEnv,
    _: JClass,
    text: JString,
    phrase: jboolean,
) -> jboolean {
    call(env, |env| {
        let text = string(env, &text)?;
        Ok(if phrase != 0 {
            review::eligible(&text)
        } else {
            review::sensitive(&text)
        } as jboolean)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_decay(
    _: JNIEnv,
    _: JClass,
    count: jdouble,
    age: jlong,
    half: jdouble,
) -> jdouble {
    learning::decayed(count, age.max(0) as u64, half)
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_gain(
    _: JNIEnv,
    _: JClass,
    lm: jdouble,
    half: jdouble,
    u: jdouble,
    nu: jdouble,
    wu: jdouble,
    b: jdouble,
    nb: jdouble,
    wb: jdouble,
    s: jdouble,
    ns: jdouble,
    ws: jdouble,
    cap: jdouble,
    digit: jboolean,
    tail: jboolean,
) -> jdouble {
    learning::Selection {
        cap_per_use: cap,
        ambiguous_digit: digit != 0,
        unresolved_tail: tail != 0,
    }
    .gain(lm, [(u, nu), (b, nb), (s, ns)], [wu, wb, ws], half)
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_examples(
    env: JNIEnv,
    _: JClass,
    text: JString,
    reading: JString,
    at: jlong,
    preceding: JString,
    previous_at: jlong,
    now: jlong,
) -> jcharArray {
    call(env, |env| {
        let current = string(env, &text)?;
        let reading = string(env, &reading)?;
        let previous = if preceding.is_null() {
            None
        } else {
            Some(string(env, &preceding)?)
        };
        let mut data = Vec::new();
        learning::examples(
            &current,
            &reading,
            at.max(0) as u64,
            previous.as_deref().map(|s| (s, previous_at.max(0) as u64)),
            now.max(0) as u64,
            |event| {
                let (kind, left, right, count) = match event {
                    Example::Phrase(text, reading, count) => (0, text, reading, count),
                    Example::Next(context, word, count) => (1, context, word, count),
                };
                data.extend_from_slice(&[
                    kind,
                    count,
                    left.encode_utf16().count() as u16,
                    right.encode_utf16().count() as u16,
                ]);
                data.extend(left.encode_utf16());
                data.extend(right.encode_utf16());
            },
        );
        chars(env, &data)
    })
}
