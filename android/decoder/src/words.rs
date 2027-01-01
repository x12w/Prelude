use crate::{call, chars, string, Result};
use jni::{
    objects::{JByteArray, JClass, JIntArray, JObject, JString, JValue},
    sys::{jboolean, jcharArray, jdouble, jint, jlong},
    JNIEnv,
};
use shurufa_decoder::terms::{Query, Term, TermIndex};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex, OnceLock},
};

// Opaque non-reused tokens, not foreign pointers. The registry lock is never
// held while scanning, ranking, calling the VM or destroying an index.
#[derive(Default)]
struct Registry {
    last: jlong,
    entries: HashMap<jlong, Arc<TermIndex>>,
}

fn registry() -> &'static Mutex<Registry> {
    static TABLES: OnceLock<Mutex<Registry>> = OnceLock::new();
    TABLES.get_or_init(Mutex::default)
}

fn acquire(id: jlong) -> Result<Arc<TermIndex>> {
    registry()
        .lock()?
        .entries
        .get(&id)
        .cloned()
        .ok_or_else(|| "retired index".into())
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_open(
    env: JNIEnv,
    _: JClass,
    bytes: JByteArray,
) -> jlong {
    call(env, |env| {
        if !(16..=12 << 20).contains(&env.get_array_length(&bytes)?) {
            return Ok(0);
        }
        let Ok(index) = TermIndex::parse(env.convert_byte_array(bytes)?) else {
            return Ok(0);
        };
        let mut store = registry().lock()?;
        let id = store.last.checked_add(1).ok_or("too many indices")?;
        store.last = id;
        store.entries.insert(id, Arc::new(index));
        Ok(id)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_release(env: JNIEnv, _: JClass, id: jlong) {
    call(env, |_| {
        let old = registry().lock()?.entries.remove(&id);
        drop(old);
        Ok(())
    })
}

// Layout mirrored by RustDecoder.unpack. Han terms and their readings are
// BMP-only. A 24-bit record id is sent back for optional deferred scoring.
fn pack(env: &JNIEnv, terms: Vec<Term>) -> Result<jcharArray> {
    let mut data = Vec::with_capacity(terms.len() * 32);
    for term in terms {
        data.extend_from_slice(&[
            term.text.len() as u16 / 3,
            term.reading.len() as u16,
            term.weight as u16,
            term.flags,
            u16::from(term.omitted),
            term.id as u16,
            (term.id >> 16) as u16,
            u16::from(term.base_score),
            u16::from(term.term_score),
            u16::from(term.initial_score),
        ]);
        data.extend(term.text.encode_utf16());
        data.extend(term.reading.encode_utf16());
    }
    chars(env, &data)
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_find(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    kind: jint,
    input: JString,
    nine: jboolean,
    arg: jint,
    prefix: JString,
    widths: JByteArray,
) -> jcharArray {
    call(env, |env| {
        let index = acquire(id)?;
        let code = string(env, &input)?;
        let (allowed, previous);
        let query = match kind {
            0 => Query::Spelling,
            1 => Query::Initials {
                first: arg.try_into()?,
            },
            2 => Query::FieldInitials,
            3 => Query::VowelInitials,
            4 => {
                if env.get_array_length(&widths)? > 24 {
                    return Err("bad lattice".into());
                }
                allowed = env.convert_byte_array(widths)?;
                Query::Mixed(&allowed)
            }
            5 => {
                previous = string(env, &prefix)?;
                Query::Picked(&previous)
            }
            6 => Query::Openings {
                limit: arg.try_into()?,
            },
            7 => Query::ShortTerms,
            _ => return Err("unknown search".into()),
        };
        pack(env, index.search(&code, nine != 0, query))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_join(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    input: JString,
    nine: jboolean,
    starts: jlong,
    head: JString,
    suppressed: JString,
) -> jcharArray {
    call(env, |env| {
        let index = acquire(id)?;
        let code = string(env, &input)?;
        let word = string(env, &head)?;
        let blocked = if suppressed.is_null() {
            String::new()
        } else {
            string(env, &suppressed)?
        };
        let excluded: std::collections::HashSet<_> = blocked.lines().collect();
        let terms = index.compounds(&code, nine != 0, starts as u64, &word, |s| {
            excluded.contains(s)
        });
        pack(env, terms)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_splice(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    text: JString,
    input: JString,
    starts: jlong,
    widths: JByteArray,
    scorer: JObject,
) -> jcharArray {
    call(env, |env| {
        let index = acquire(id)?;
        if env.get_array_length(&widths)? > 15 {
            return Ok(std::ptr::null_mut());
        }
        let word = string(env, &text)?;
        let code = string(env, &input)?;
        let edges = env.convert_byte_array(&widths)?;
        // Only verified homophones reach the sentence model. No registry lock
        // or retained Java reference across this synchronous call. A pending
        // exception aborts search and is rethrown unchanged by call().
        let term = index.embedded(&word, &code, starts as u64, &edges, |joined, i, j| {
            let candidate = env.auto_local(env.new_string(joined)?);
            env.call_method(
                &scorer,
                "delta",
                "(Ljava/lang/String;II)D",
                &[
                    JValue::Object(&candidate),
                    JValue::Int(i as jint),
                    JValue::Int(j as jint),
                ],
            )?
            .d()
        })?;
        pack(env, term.into_iter().collect())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_rank(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    keys: JIntArray,
    text: JString,
    initials: jboolean,
    short: jboolean,
) -> jcharArray {
    call(env, |env| {
        let index = acquire(id)?;
        let n = env.get_array_length(&keys)? as usize;
        if n > 32 {
            return Err("too many terms".into());
        }
        let mut input = [0; 32];
        env.get_int_array_region(&keys, 0, &mut input[..n])?;
        let ids = input.map(|v| v as u32);
        let context = string(env, &text)?;
        let Some(result) = index.rank(&ids[..n], &context, initials != 0, short != 0) else {
            return Ok(std::ptr::null_mut());
        };
        let mut data = vec![result.lead as u16];
        for (at, fit) in result.order {
            data.extend_from_slice(&[at as u16, fit as u16]);
        }
        chars(env, &data)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_prefer(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    keys: JIntArray,
    text: JString,
    length: jint,
    nine: jboolean,
    aligned: jboolean,
    score: jdouble,
    assembled: jboolean,
    compound: jboolean,
    specialist: jboolean,
) -> jboolean {
    use shurufa_decoder::exact::{Fluency, Head};
    call(env, |env| {
        let index = acquire(id)?;
        let n = env.get_array_length(&keys)? as usize;
        if n > TermIndex::MAX_HITS {
            return Err("too many terms".into());
        }
        let mut input = vec![0; n];
        env.get_int_array_region(&keys, 0, &mut input)?;
        let ids: Vec<_> = input.into_iter().map(|v| v as u32).collect();
        let text = string(env, &text)?;
        let head = Head {
            text: &text,
            keys: length.try_into()?,
            nine: nine != 0,
            aligned: aligned != 0,
            fluency: Fluency::Full(score),
            assembled: assembled != 0,
            known_compound: compound != 0,
            allow_specialist: specialist != 0,
            allow_realign: true,
        };
        Ok(index.prefer_term(&ids, head) as jboolean)
    })
}

// Wire ordinals match ExactWords.{Mode,Order,Reply}. One decision for
// the entire shortlist. Only the first two records determine the margin.
#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_initial(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    first: jint,
    second: jint,
    text: JString,
    keys: jint,
    kind: jint,
    cost: jdouble,
    corrected: jboolean,
    on_page: jboolean,
) -> jint {
    use shurufa_decoder::exact::{
        initial::{InitialHead, InitialMode, InitialOrder},
        Fluency,
    };
    call(env, |env| {
        let index = acquire(id)?;
        let text = string(env, &text)?;
        let mode = match kind {
            0 | 1 => InitialMode::Letters {
                ranked_reply: kind == 1,
            },
            2 | 3 => InitialMode::Digits { shorter: kind == 3 },
            4 | 5 => InitialMode::Mixed {
                all_initials: kind == 5,
            },
            _ => return Err("invalid initial mode".into()),
        };
        let head = InitialHead {
            text: &text,
            keys: keys.try_into()?,
            mode,
            cost: Fluency::Full(cost),
            corrected: corrected != 0,
            on_page: on_page != 0,
        };
        let order = index.initial_order(first as u32, (second != 0).then_some(second as u32), head);
        Ok(match order {
            Some(InitialOrder::Lead) => 1,
            Some(InitialOrder::CheckDigits) => 2,
            Some(InitialOrder::CheckMixed) => 3,
            Some(InitialOrder::Keep) | None => 0,
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_reply(
    env: JNIEnv,
    _: JObject,
    text: JString,
    other: JString,
) -> jint {
    use shurufa_decoder::exact::initial::{short_reply, Reply};
    call(env, |env| {
        let text = string(env, &text)?;
        let other = (!other.is_null())
            .then(|| string(env, &other))
            .transpose()?;
        Ok(match short_reply(&text, other.as_deref()) {
            Reply::None => 0,
            Reply::Quantity => 1,
            Reply::CheckStem => 2,
            Reply::CheckModifier => 3,
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_classify(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    kind: jint,
    first: JString,
    second: JString,
) -> jboolean {
    call(env, |env| {
        let index = acquire(id)?;
        let text = string(env, &first)?;
        let result = match kind {
            0 => index.specialist(&text),
            1 => index.field_context(&text),
            2 | 3 => index.technical_pair(&text, &string(env, &second)?, kind == 3),
            _ => return Err("unknown classification".into()),
        };
        Ok(result as jboolean)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_path(
    env: JNIEnv,
    _: JClass,
    code: JString,
    reading: JString,
    from: jint,
    nine: jboolean,
    tail: jboolean,
    prefix: jboolean,
    ends: JIntArray,
) -> jint {
    call(env, |env| {
        let input = string(env, &code)?;
        let reading = string(env, &reading)?;
        let parts: Vec<_> = reading.split(' ').skip(from.try_into()?).collect();
        let mut cuts = [0i32; 160];
        if parts.len() > cuts.len() {
            return Ok(-1);
        }
        let output = (!ends.is_null()).then_some(&mut cuts[..parts.len()]);
        let count = shurufa_decoder::spelling::dictionary_path(
            &input,
            &parts,
            nine != 0,
            tail != 0,
            prefix != 0,
            output,
        );
        if let Some(omitted) = count {
            if !ends.is_null() {
                env.set_int_array_region(&ends, 0, &cuts[..parts.len()])?;
            }
            return Ok(omitted as jint);
        }
        Ok(-1)
    })
}

// Newlines preserve row positions (including the final empty reading).
// As with path(), the spelling rules and minimum-cost traversal live in
// shurufa-decoder. The bridge only maps rows to primitive return values.
#[no_mangle]
pub extern "system" fn Java_com_shurufa_ime_RustDecoder_abbreviations(
    env: JNIEnv,
    _: JClass,
    code: JString,
    readings: JString,
) -> jcharArray {
    call(env, |env| {
        let code = string(env, &code)?;
        let rows = string(env, &readings)?;
        let mut parts = Vec::new();
        let mut output = Vec::new();
        for row in rows.split('\n') {
            let count = if row.is_empty() {
                0
            } else {
                parts.clear();
                parts.extend(row.split(' '));
                shurufa_decoder::spelling::dictionary_path(&code, &parts, false, false, false, None)
                    .unwrap_or(0)
            };
            output.push(count as u16);
        }
        chars(env, &output)
    })
}
