//! Tiny on-disk fixture. No training corpus or generated assets are needed to
//! run these tests with cargo test --no-default-features.
use super::*;
use std::fs;
use std::path::PathBuf;
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    Arc,
};

struct Fixture(PathBuf);
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
impl Fixture {
    fn new() -> Self {
        static ID: AtomicUsize = AtomicUsize::new(0);
        let path = std::env::temp_dir().join(format!(
            "prelude-test-{}-{}",
            std::process::id(),
            ID.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&path).unwrap();
        let mut trie = b"PYP1".to_vec();
        trie.extend(6u32.to_le_bytes());
        trie.extend(4u32.to_le_bytes());
        trie.extend(b"hao ni");
        for (id, child, offset) in [
            (0u16, 1u32, 0u32),
            (0, 3, 0),
            (1, 3, 8),
            (0, 4, 16),
            (0, 4, 27),
        ] {
            trie.extend(id.to_le_bytes());
            trie.extend(child.to_le_bytes());
            trie.extend(offset.to_le_bytes());
        }
        for word in ["好", "你", "你好"] {
            trie.extend((-5f32).to_le_bytes());
            trie.push(word.len() as u8);
            trie.extend(word.as_bytes());
        }
        let mut model = b"WX01".to_vec();
        for n in [2u32, 1, 1] {
            model.extend(n.to_be_bytes());
        }
        for (id, children) in [('你' as u16, 1u16), ('好' as u16, 0), (2, 1)] {
            model.extend(id.to_be_bytes());
            model.push(16);
            model.extend(children.to_be_bytes());
            model.push(0);
        }
        model.extend([0, 1, 16]);
        fs::write(path.join("pinyin.bin"), trie).unwrap();
        fs::write(path.join("sentence.bin"), model).unwrap();
        fs::write(path.join("links.tsv"), "*\t你好\t2\n你\t好\t1\n").unwrap();
        fs::write(
            path.join("wubi.tsv"),
            "vb\t好\t10\nwq\t你\t12\nwqvb\t你好\t15\n",
        )
        .unwrap();
        Self(path)
    }
}
fn fixture() -> Arc<Resources> {
    let f = Fixture::new();
    Resources::load(&f.0).unwrap()
}
fn type_text(s: &mut Session, text: &str) {
    for c in text.chars() {
        let rev = s.revision;
        assert!(s.test(c as u32, 0));
        assert_eq!(s.revision, rev);
        assert!(s.key(c as u32, 0));
    }
}

#[test]
fn optional_nine_model_is_lazy_and_fails_closed() {
    let base = fixture();
    let f = Fixture::new();
    fs::write(f.0.join("nine-initials.bin"), b"P9N1").unwrap();
    fs::write(f.0.join("nine-order.bin"), b"P9R2").unwrap();
    let data = Resources::load(&f.0).unwrap();
    let query = |r: &Resources, keys: &str, ctx: &str, nine: bool| {
        r.query(keys, ctx, nine, 6)
            .into_iter()
            .map(|c| (c.text, c.consumed, c.hint))
            .collect::<Vec<_>>()
    };
    for (keys, ctx, nine) in [
        ("nihao", "", false),
        ("64426", "", true),
        ("646", "你", true),
        ("646'4", "", true),
        ("666", "", true),
    ] {
        assert_eq!(query(&data, keys, ctx, nine), query(&base, keys, ctx, nine));
        assert!(!data.nine.attempted());
    }
    for keys in ["646", "6464", "646"] {
        let expected = query(&base, keys, "", true);
        assert!(!expected.is_empty());
        assert_eq!(query(&data, keys, "", true), expected);
        assert!(data.nine.attempted());
    }
}

#[test]
fn exact_initial_mixed_and_t9() {
    let data = fixture();
    for (keys, t9) in [
        ("nihao", false),
        ("nh", false),
        ("ni'hao", false),
        ("nhao", false),
        ("64426", true),
    ] {
        let result = data.query(keys, "", t9, 6);
        assert_eq!((&*result[0].text, result[0].consumed), ("你好", keys.len()));
        assert!(result
            .iter()
            .all(|c| c.consumed > 0 && c.consumed <= keys.len()));
    }
    for bad in ["", "ni''hao", "'n", "你好", "ni1", &"n".repeat(65)] {
        assert!(data.query(bad, "", false, 24).is_empty());
    }
    assert_eq!(data.wubi("wq")[0].text, "你");
    assert_eq!(data.wubi("wq")[1].hint, "vb");
    assert_eq!(data.predict("你")[0].text, "好");
}

#[test]
fn supplementary_words_require_exact_spelling_and_boundaries() {
    let f = Fixture::new();
    fs::write(
        f.0.join("rare.tsv"),
        "64\t妳\t0\nni\t妳\t0\nnihao\t妳好\t4\n",
    )
    .unwrap();
    let data = Resources::load(&f.0).unwrap();
    for keys in ["nihao", "ni'hao", "ni'hao'"] {
        let choices = data.query(keys, "", false, 24);
        assert_eq!(choices[0].text, "你好");
        assert!(choices
            .iter()
            .any(|c| c.text == "妳好" && c.consumed == keys.len()));
    }
    for keys in ["nh", "niha", "n'ihao", "niha'o"] {
        assert!(!data
            .query(keys, "", false, 24)
            .iter()
            .any(|c| c.text == "妳好"));
    }
    assert!(data.query("64", "", true, 6).iter().any(|c| c.text == "妳"));
}

#[test]
fn stale_events_and_private_context() {
    let mut s = Session::new(fixture(), false, false);
    s.set_context("你");
    assert!(s.key(key::PREDICT, 0));
    let stale = s.revision;
    s.set_privacy(Privacy::Secure);
    assert!(!s.choose(stale, 0));
    assert!(!s.test(b'n' as u32, 0));
    assert!(!s.key(key::TOGGLE, 0));
    s.set_privacy(Privacy::Private);
    s.set_context("你");
    assert!(!s.key(key::PREDICT, 0));
    type_text(&mut s, "nh");
    assert!(s.key(32, 0));
    assert_eq!(s.commit, "你好");
    s.set_privacy(Privacy::Normal);
    assert!(s.commit.is_empty());
    assert!(s.key(key::PREDICT, 0));
    assert_eq!(s.page()[0].text, "你好"); // sentence start, no earlier client
}

#[test]
fn switch_and_close_preserve_selected_segments() {
    for (policy, expected) in [
        (ExitAction::First, "你好"),
        (ExitAction::Raw, "你hao"),
        (ExitAction::Discard, "你"),
    ] {
        for hide in [false, true] {
            let data = fixture();
            assert!(data
                .exits
                .set(Box::new(move |closing| {
                    assert_eq!(closing, hide);
                    policy
                }))
                .is_ok());
            let mut s = Session::new(data, true, true);
            type_text(&mut s, "nihao");
            let first = s.page().iter().position(|c| c.text == "你").unwrap();
            assert!(s.choose(s.revision, first));
            assert_eq!(s.preedit(), "你hao");
            assert!(s.key(key::SET_PINYIN, 0));
            assert_eq!(s.preedit(), "你hao");
            assert!(s.key(if hide { key::CLOSE } else { key::TOGGLE }, 0));
            assert_eq!(s.commit, expected);
            assert!(!s.composing());
            if !hide {
                assert!(s.key(key::TOGGLE, 0));
            }
            type_text(&mut s, "nihao");
            s.set_privacy(Privacy::Secure);
            assert!(s.commit.is_empty() && !s.composing());
            assert!(!s.key(key::CLOSE, 0));
        }
    }
}

#[test]
fn backspace_restores_only_the_last_partial_choice() {
    for touch in [false, true] {
        let data = fixture();
        let mut s = Session::new(data, touch, true);
        type_text(&mut s, "ni'hao'ni");
        for word in ["你", "好"] {
            let index = s.page().iter().position(|c| c.text == word).unwrap();
            assert!(s.choose(s.revision, index));
            assert!(s.commit.is_empty());
        }
        type_text(&mut s, "hao");
        assert_eq!(s.preedit(), "你好nihao");
        let previous = s.revision;
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), "你hao'nihao");
        assert_eq!(s.caret(), s.preedit().chars().count());
        assert!(!s.choose(previous, 0));
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), "ni'hao'nihao");
        assert!(s.commit.is_empty());
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), "ni'hao'niha");
        s.reset();
        type_text(&mut s, "nihao");
        let first = s.page().iter().position(|c| c.text == "你").unwrap();
        assert!(s.choose(s.revision, first));
        s.set_privacy(Privacy::Private);
        assert!(!s.key(key::BACKSPACE, 0));
        assert!(s.preedit().is_empty());
    }
}

#[test]
fn backspace_uses_original_t9_keys_and_respects_opt_out() {
    for enabled in [true, false] {
        let data = fixture();
        assert!(data.undo_pick.set(Box::new(move || enabled)).is_ok());
        let mut s = Session::new(data, true, true);
        assert!(s.key(key::SET_T9, 0));
        type_text(&mut s, "641426");
        let index = s.page().iter().position(|c| c.text == "你").unwrap();
        assert!(s.choose(s.revision, index));
        assert_eq!(s.preedit(), "你426");
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), if enabled { "64'426" } else { "你42" });
        assert!(s.commit.is_empty());
    }
}

#[test]
fn editing_undo_and_touch() {
    let mut s = Session::new(fixture(), true, true);
    type_text(&mut s, "nihao");
    let first = s.page().iter().position(|c| c.text == "你").unwrap();
    assert!(s.choose(s.revision, first));
    assert_eq!(s.preedit(), "你hao");
    assert!(s.key(key::HOME, 0));
    assert_eq!(s.caret(), 1);
    assert!(s.key(key::BACKSPACE, 0));
    assert_eq!(s.preedit(), "nihao");
    assert_eq!(s.caret(), 2);
    assert!(s.key(key::RETURN, 0));
    assert_eq!(s.commit, "nihao");
    assert!(s.key(key::SET_T9, 0));
    type_text(&mut s, "64426");
    assert!(s.choose(s.revision, 0));
    assert_eq!(s.commit, "你好");
    assert!(!s.key(32, 0)); // a continuation must not eat a literal space
    assert!(s.key(key::SET_WUBI, 0));
    type_text(&mut s, "wqvb");
    assert_eq!(s.commit, "你好");
    assert!(!s.composing());
}

#[test]
fn editing_syllable_boundaries() {
    let mut s = Session::new(fixture(), false, false);
    type_text(&mut s, "n'i'hao");
    s.key(key::HOME, 0);
    s.key(key::RIGHT, 0);
    s.key(key::RIGHT, 0);
    s.key(key::DELETE, 0);
    assert_eq!(s.preedit(), "n'hao");
    assert_eq!(s.page()[0].text, "你好");
    s.key(key::HOME, 0);
    s.key(key::RIGHT, 0);
    s.key(key::BACKSPACE, 0);
    assert_eq!((s.preedit(), s.caret()), ("hao".to_owned(), 0));
    assert_eq!(s.page()[0].text, "好");
    s.reset();
    type_text(&mut s, &"i".repeat(64));
    type_text(&mut s, "'");
    assert_eq!(s.preedit(), "i".repeat(64));
    assert!(s.commit.is_empty());
}

#[test]
fn chat_frequency_is_optional_and_keeps_dictionary_order() {
    let f = Fixture::new();
    let path = f.0.join("pinyin.bin");
    let mut bytes = fs::read(&path).unwrap();
    // The last record has a second, more frequent reading in the chat
    // table. Both use the same syllables, never both in a single list.
    let last = bytes.len() - 11;
    bytes[..4].copy_from_slice(b"PYP2");
    bytes[last - 4 - 16..last - 16].copy_from_slice(&38u32.to_le_bytes());
    bytes[last + 4] |= 64;
    bytes.extend((-2f32).to_le_bytes());
    bytes.push(128 | 6);
    bytes.extend("你好".as_bytes());
    fs::write(&path, &bytes).unwrap();
    let data = Resources::load(&f.0).unwrap();
    assert_eq!(
        data.trie.readings(3, false).collect::<Vec<_>>(),
        [("你好", -5.)]
    );
    assert_eq!(
        data.trie.readings(3, true).collect::<Vec<_>>(),
        [("你好", -2.)]
    );
    assert_eq!(
        data.trie.readings(2, false).collect::<Vec<_>>(),
        data.trie.words(2).collect::<Vec<_>>()
    );
    // A high chat count should not change the normal lookup or enable
    // general fuzzy edits on an otherwise rare dictionary entry.
    bytes[last..last + 4].copy_from_slice(&(-15f32).to_le_bytes());
    fs::write(&path, &bytes).unwrap();
    let data = Resources::load(&f.0).unwrap();
    assert!(!data.repairs.contains(b"nihao"));
    let mut found = Vec::new();
    data.repairs
        .visit(b"nihaao", |node, _, chat| found.push((node, chat)));
    assert_eq!(found, [(3, true)]);
    for clean in [b"nihao".as_slice(), b"nihaom", b"nihap", b"nih"] {
        data.repairs
            .visit(clean, |_, _, _| panic!("unexpected edit for {clean:?}"));
    }
    assert_eq!(data.query("nihaao", "", false, 24)[0].text, "你好");
    for bad in [64, 128, 192 | 6, 128 | 63] {
        bytes[last + 4] = bad;
        fs::write(&path, &bytes).unwrap();
        assert!(Resources::load(&f.0).is_err());
    }
}

#[test]
fn reject_invalid_indexes_and_truncated_data() {
    let f = Fixture::new();
    for name in ["pinyin.bin", "sentence.bin", "links.tsv", "wubi.tsv"] {
        let path = f.0.join(name);
        let bytes = fs::read(&path).unwrap();
        for bad in [&bytes[..0], &bytes[..3], &[0xff; 12][..]] {
            fs::write(&path, bad).unwrap();
            assert!(Resources::load(&f.0).is_err());
        }
        fs::write(&path, &bytes).unwrap();
    }
    let path = f.0.join("pinyin.bin");
    let mut bytes = fs::read(&path).unwrap();
    bytes[20..24].copy_from_slice(&u32::MAX.to_le_bytes());
    fs::write(path, bytes).unwrap();
    assert!(Resources::load(&f.0).is_err());
    for bytes in [
        b"".as_slice(),
        b"PWW1",
        b"PWW1\xff\xff\xff\xff",
        &[0xff; 256],
    ] {
        let path = f.0.join("words.bin");
        fs::write(&path, bytes).unwrap();
        assert!(words::Words::load(&path).is_err());
    }
    // An otherwise valid 5-gram model must still reject corrupt optional
    // networks rather than using memory outside the provided asset.
    let mut wx05 = b"WX05".to_vec();
    for _ in 0..5 {
        wx05.extend(1u32.to_be_bytes());
    }
    for level in 0..5 {
        let id = if level == 0 { '你' as u16 } else { 1 };
        wx05.extend(id.to_be_bytes());
        wx05.push(8);
        if level < 4 {
            wx05.extend([0, 1, 0]);
        }
    }
    let f = Fixture::new();
    fs::write(f.0.join("sentence.bin"), wx05).unwrap();
    let data = Resources::load(&f.0).unwrap();
    assert_eq!(data.order(), 5);
    assert!(!data.has_word_model() && !data.has_spelling_model());
    fs::write(f.0.join("spelling.bin"), b"PSP1").unwrap();
    assert!(Resources::load(&f.0).is_err());
}

#[test]
fn event_sequences_preserve_session_bounds() {
    let mut s = Session::new(fixture(), false, true);
    let mut seed = 37u32;
    let events = [
        110,
        105,
        104,
        97,
        111,
        39,
        32,
        49,
        57,
        46,
        key::LEFT,
        key::RIGHT,
        key::HOME,
        key::END,
        key::PAGE_DOWN,
        key::PAGE_UP,
        key::UP,
        key::DOWN,
        key::BACKSPACE,
        key::DELETE,
        key::ESCAPE,
        key::PREDICT,
        key::TOGGLE,
        key::SCHEME,
        key::FINISH,
    ];
    for _ in 0..4096 {
        seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
        let k = events[seed as usize % events.len()];
        let mods = (seed >> 30) & 1;
        let test = s.test(k, mods);
        let old = s.revision;
        assert_eq!(s.key(k, mods), test);
        assert_eq!(s.revision != old, test);
        assert!(s.caret() <= s.preedit().chars().count());
        assert!(s.page().len() <= PAGE);
        assert!(s.selected == 0 || s.selected < s.choices.len());
        assert!(!s.choose(old, PAGE));
    }
}
