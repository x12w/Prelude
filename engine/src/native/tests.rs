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
        fs::write(path.join("pinyin.bin"), trie).unwrap();
        fs::write(path.join("sentence.bin"), Self::model('你', '好', 16)).unwrap();
        fs::write(path.join("links.tsv"), "*\t你好\t2\n你\t好\t1\n").unwrap();
        fs::write(
            path.join("wubi.tsv"),
            "vb\t好\t10\nwq\t你\t12\nwqvb\t你好\t15\n",
        )
        .unwrap();
        Self(path)
    }

    fn model(first: char, second: char, second_cost: u8) -> Vec<u8> {
        let mut model = b"WX01".to_vec();
        for n in [2u32, 1, 1] {
            model.extend(n.to_be_bytes());
        }
        for (id, children, cost) in [
            (first as u16, 1u16, 16),
            (second as u16, 0, second_cost),
            (2, 1, 16),
        ] {
            model.extend(id.to_be_bytes());
            model.push(cost);
            model.extend(children.to_be_bytes());
            model.push(0);
        }
        model.extend([0, 1, 16]);
        model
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
fn desktop_scores_the_typed_reading_not_just_the_character() {
    // 不 is much more frequent than 发 in this character model, but only
    // the bu reading is frequent. 否 is missing from the model entirely.
    let f = Fixture::new();
    let mut trie = b"PYP1".to_vec();
    let syllables = b"bu fa fou";
    trie.extend((syllables.len() as u32).to_le_bytes());
    trie.extend(4u32.to_le_bytes());
    trie.extend(syllables);
    for (id, child, offset) in [
        (0u16, 1u32, 0u32),
        (0, 4, 0),
        (1, 4, 8),
        (2, 4, 16),
        (0, 4, 32),
    ] {
        trie.extend(id.to_le_bytes());
        trie.extend(child.to_le_bytes());
        trie.extend(offset.to_le_bytes());
    }
    for (word, prior) in [("不", -3f32), ("发", -6.), ("否", -8.), ("不", -12.)] {
        trie.extend(prior.to_le_bytes());
        trie.push(word.len() as u8);
        trie.extend(word.as_bytes());
    }
    fs::write(f.0.join("pinyin.bin"), trie).unwrap();
    fs::write(f.0.join("sentence.bin"), Fixture::model('不', '发', 96)).unwrap();
    fs::write(f.0.join("links.tsv"), "从来\t不\t10000\n").unwrap();
    let data = Resources::load(&f.0).unwrap();
    let mut s = Session::new(data, false, false);
    for ctx in ["", "从来"] {
        s.reset();
        s.set_context(ctx);
        type_text(&mut s, "f");
        assert_eq!(s.page()[0].text, "发");
        type_text(&mut s, "ou");
        assert_eq!(s.page()[0].text, "否");
        let rare = s.page().iter().position(|c| c.text == "不").unwrap();
        assert!(s.choose(s.revision, rare));
        assert_eq!(s.commit, "不");
        assert!(!s.composing());
        type_text(&mut s, "bu");
        assert_eq!(s.page()[0].text, "不");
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
    let mut s = Session::new(fixture(), true, false);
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
fn long_prefixes_consume_the_selected_keys_only() {
    for (input, split, tail, touch, nine) in [
        ("nihaonihao", 5, "nihao", false, false),
        ("ni'hao'ni'hao", 7, "ni'hao", true, false),
        ("nhnh", 2, "nh", false, false),
        ("6442664426", 5, "64426", true, true),
        ("64'426'64'426", 7, "64'426", true, true),
    ] {
        let mut s = Session::new(fixture(), touch, touch);
        if nine {
            assert!(s.key(key::SET_T9, 0));
        }
        type_text(&mut s, input);
        assert_eq!(s.page()[0].text, "你好你好", "{input}");
        for (word, keys) in [
            ("你好", split),
            (
                "你",
                if input.starts_with("nh") {
                    1
                } else if input.contains('\'') {
                    3
                } else {
                    2
                },
            ),
        ] {
            let matches: Vec<_> = s.choices.iter().filter(|c| c.text == word).collect();
            assert_eq!(matches.len(), 1, "{input}");
            assert_eq!(matches[0].consumed, keys);
            assert!(matches[0].hint.is_empty());
        }
        let index = s.page().iter().position(|c| c.text == "你好").unwrap();
        let old = s.revision;
        assert!(s.choose(old, index));
        assert!(s.commit.is_empty());
        assert_eq!(s.preedit(), format!("你好{tail}"));
        assert_eq!(s.page()[0].text, "你好");
        assert!(s
            .page()
            .iter()
            .any(|c| c.text == "你" && c.consumed < tail.len()));
        assert!(!s.choose(old, index));
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), input);
        assert!(s.choose(s.revision, index));
        assert!(s.choose(s.revision, 0));
        assert_eq!(s.commit, "你好你好");
    }
}

#[test]
fn unpredicted_text_can_be_finished_piece_by_piece() {
    let f = Fixture::new();
    fs::write(
        f.0.join("rare.tsv"),
        "426\t郝\t0\n64\t妳\t0\nhao\t郝\t0\nhaoni\t郝妳\t8\nni\t妳\t0\nnihao\t妳好\t4\n",
    )
    .unwrap();
    let data = Resources::load(&f.0).unwrap();
    for (input, nine, pieces) in [
        ("nihaonihao", false, &["妳好", "妳", "郝"][..]),
        ("nihaonihao", false, &["妳", "郝妳", "郝"][..]),
        ("ni'hao'ni'hao", false, &["妳", "郝", "妳", "郝"][..]),
        ("nihaonihao", false, &["你好", "你", "郝"][..]),
        ("6442664426", true, &["妳", "郝", "妳", "郝"][..]),
        ("nhnihao", false, &["你", "好", "妳", "郝"][..]),
    ] {
        let mut s = Session::new(data.clone(), nine, nine);
        if nine {
            assert!(s.key(key::SET_T9, 0));
        }
        type_text(&mut s, input);
        for (at, piece) in pieces.iter().enumerate() {
            let mut seen = std::collections::HashSet::new();
            assert!(s.choices.iter().all(|c| seen.insert(c.text.clone())));
            assert!(s.commit.is_empty(), "{input} {piece}");
            for _ in 0..s.choices.len() {
                if s.page().iter().any(|c| c.text == *piece) {
                    break;
                }
                s.key(key::PAGE_DOWN, 0);
            }
            let page = s.page();
            let i = page.iter().position(|c| c.text == *piece);
            let i = i.unwrap_or_else(|| panic!("{input}: {piece} at {at}"));
            assert!(s.choose(s.revision, i));
        }
        assert_eq!(s.commit, pieces.concat(), "{input}");
    }
    // The whole prediction still comes first.
    assert_eq!(data.query("nihaonihao", "", false, 24)[0].text, "你好你好");
}

#[test]
fn numeric_remainder_can_be_resolved_one_initial_at_a_time() {
    // Only ni (64) and hao (426) exist in this tiny dictionary.
    let mut s = Session::new(fixture(), true, true);
    assert!(s.key(key::SET_T9, 0));
    type_text(&mut s, "64666");
    for rest in ["你666", "你你66", "你你你6"] {
        let i = s.page().iter().position(|c| c.text == "你").unwrap();
        assert!(s.choose(s.revision, i));
        assert_eq!(s.preedit(), rest);
        assert!(s.commit.is_empty());
    }
    assert!(s.choose(s.revision, 0));
    assert_eq!(s.commit, "你你你你");
}

#[test]
fn desktop_reserves_digits_for_selection_and_never_enters_the_touch_keypad() {
    let mut s = Session::new(fixture(), false, false);
    for code in [key::SET_T9, key::SET_MODE + Mode::T9 as u32, b'6' as u32] {
        assert!(!s.test(code, 0));
        assert!(!s.key(code, 0));
    }
    for _ in 0..6 {
        assert!(s.key(key::NEXT_MODE, 0));
        assert_ne!(s.mode, Mode::T9);
    }
    assert_eq!(s.mode, Mode::Pinyin);
    type_text(&mut s, "nihao");
    assert!(s.key(b'1' as u32, 0));
    assert_eq!(s.commit, "你好");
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
        assert!(words::Words::load(&path, false).is_err());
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

#[test]
fn desktop_suggestions_require_input() {
    let mut s = Session::new(fixture(), false, false);
    for private in [Privacy::Normal, Privacy::Private] {
        s.set_privacy(private);
        s.reset();
        s.set_context("你");
        assert!(!s.key(key::PREDICT, 0) && !s.key(b';' as u32, 2));
        assert!(s.choices.is_empty());
        type_text(&mut s, "ni");
        let revision = s.revision;
        assert!(!s.choices.is_empty());
        assert!(s.key(32, 0));
        assert_eq!(s.commit, "你");
        assert!(s.choices.is_empty() && !s.composing());
        assert!(!s.choose(revision, 0));
        assert!(!s.choose(s.revision, 0));
        for k in [
            b'1' as u32,
            32,
            key::TAB,
            key::UP,
            key::DOWN,
            key::RETURN,
            key::BACKSPACE,
            key::PAGE_DOWN,
            key::ESCAPE,
            45,
            61,
            key::PREDICT,
        ] {
            assert!(!s.test(k, 0));
        }
        assert!(!s.key(b';' as u32, 2));
        type_text(&mut s, "hao");
        assert!(s.composing());
        assert_eq!(s.preedit(), "hao");
        assert_eq!(s.page()[0].text, "好");
        assert!(s.choose(s.revision, 0));
        assert_eq!(s.commit, "好");
        assert!(s.page().is_empty());
    }
}

#[test]
fn touch_retains_idle_predictions() {
    let mut s = Session::new(fixture(), true, true);
    type_text(&mut s, "ni ");
    assert_eq!(s.commit, "你");
    assert!(!s.composing());
    assert_eq!(s.page()[0].text, "好");
    assert!(s.choose(s.revision, 0));
    assert_eq!(s.commit, "好");
}

#[test]
fn shortcuts_are_explicit_atomic_and_private() {
    let data = fixture();
    let mut s = Session::new(data.clone(), false, false);
    assert!(data.set_shortcuts("nh\t你好，闻弦\nni\t你"));
    for bad in ["\tx", "x\t", "A\t坏", "a\tx\tc", "a\tb\na\tc", "n\t\0"] {
        assert!(!data.set_shortcuts(bad));
    }
    type_text(&mut s, "ni");
    assert_eq!(s.choices.iter().filter(|c| c.text == "你").count(), 1);
    s.reset();
    type_text(&mut s, "nh ");
    assert_eq!(s.commit, "你好，闻弦");
    s.set_privacy(Privacy::Private);
    type_text(&mut s, "nh ");
    assert_eq!(s.commit, "你好");
    s.set_privacy(Privacy::Normal);
    assert!(data.set_shortcuts(""));
    type_text(&mut s, "nh ");
    assert_eq!(s.commit, "你好");
}

fn dialogue_fixture() -> Vec<u8> {
    let mut p = Vec::new();
    for (id, ch, py) in [(1u32, '你', "ni"), (0, '好', "hao")] {
        p.extend(id.to_be_bytes());
        p.extend((ch as u16).to_be_bytes());
        p.push(py.len() as u8);
        p.extend(py.as_bytes());
    }
    // 你好你好, with 你好 and 好 as possible endings.
    p.extend([0x34, 80, 150, 120, 170, 160, 0, 0]);
    for id in [0u16, 1, 0, 1] {
        p.extend(id.to_be_bytes());
    }
    let mut out = b"PDL1".to_vec();
    for n in [3u32, 2, 1, dialogue::crc32(&p)] {
        out.extend(n.to_be_bytes());
    }
    out.extend(p);
    out
}

fn field_fixture(kind: u8) -> Vec<u8> {
    let mut bytes = dialogue_fixture();
    bytes[..4].copy_from_slice(b"PFL1");
    // Two labels followed by one row for 你好你好. Only 你好 is a valid tail.
    bytes[39] = kind << 4 | 4;
    bytes[43] = 0;
    bytes.splice(47..47, [0u8; 4]);
    let crc = dialogue::crc32(&bytes[20..]);
    bytes[16..20].copy_from_slice(&crc.to_be_bytes());
    bytes
}

#[test]
fn field_adapter_obeys_context_and_reads_only_verified_syllables() {
    use dialogue::Reading::Unconfirmed;
    let f = Fixture::new();
    let path = f.0.join("fields-zh.bin");
    fs::write(&path, field_fixture(4)).unwrap();
    let data = Resources::load(&f.0).unwrap();
    let fields = data.fields.as_ref().unwrap();
    assert!(data.dialogue.is_none());
    for (code, nine) in [
        ("nihaonihao", false),
        ("nhnh", false),
        ("nihaonh", false),
        ("6442664426", true),
    ] {
        let mut out = Vec::new();
        fields.suggest(&data.trie, code, "", nine, Unconfirmed, &mut out);
        assert_eq!(out.len(), 1);
        assert_eq!((&*out[0].text, out[0].consumed), ("你好你好", code.len()));
    }
    for code in ["nhn", "nhnx", "nihaonihaox", "nh'nh", "6464"] {
        let mut out = Vec::new();
        fields.suggest(
            &data.trie,
            code,
            "",
            code.starts_with('6'),
            Unconfirmed,
            &mut out,
        );
        assert!(out.is_empty(), "{code}");
    }
    for code in ["", "nh", "nihao"] {
        let mut out = Vec::new();
        fields.suggest(&data.trie, code, "你好", false, Unconfirmed, &mut out);
        assert_eq!(out.len(), 1);
        assert_eq!((&*out[0].text, out[0].consumed), ("你好", code.len()));
    }
    let has_tail = |ctx: &str, chat| {
        data.predict_with_chat(ctx, chat)
            .iter()
            .any(|c| c.text == "你好")
    };
    assert!(has_tail("你好", true));
    assert!(!has_tail("你好", false));
    // 你好 is also a default greeting after punctuation.
    for ctx in ["你好。", "取件码你好"] {
        let list = |chat| {
            data.predict_with_chat(ctx, chat)
                .into_iter()
                .map(|c| c.text)
                .collect::<Vec<_>>()
        };
        assert_eq!(list(true), list(false), "{ctx}");
    }
    for kind in [0, 5] {
        fs::write(&path, field_fixture(kind)).unwrap();
        let r = Resources::load(&f.0).unwrap();
        let table = r.fields.as_ref().unwrap();
        let mut empty = Vec::new();
        table.suggest(&r.trie, "nihaonihao", "", false, Unconfirmed, &mut empty);
        assert!(empty.is_empty());
        if kind == 5 {
            table.suggest(&r.trie, "", "你好", false, Unconfirmed, &mut empty);
            assert!(empty.is_empty(), "weakly supported ending");
            table.suggest(&r.trie, "nihao", "你好", false, Unconfirmed, &mut empty);
            assert!(empty.is_empty());
        }
        let mut out = vec![Choice::new("你", 0)];
        table.suggest(&r.trie, "", "你好", false, Unconfirmed, &mut out);
        assert_eq!(out.len(), 2);
        assert_eq!(out[1].text, "你好");
    }
}

#[test]
fn damaged_field_adapter_is_optional() {
    let f = Fixture::new();
    let path = f.0.join("fields-zh.bin");
    let raw = field_fixture(1);
    let mut broken = vec![
        raw[..19].to_vec(),
        raw[..raw.len() - 1].to_vec(),
        dialogue_fixture(),
        field_fixture(6),
    ];
    for i in [0, 4, 8, 12, 16, 20, 25, 27, 39, 42, 46, 51, 57] {
        let mut changed = raw.clone();
        changed[i] = 0xff;
        if i >= 20 {
            let crc = dialogue::crc32(&changed[20..]);
            changed[16..20].copy_from_slice(&crc.to_be_bytes());
        }
        broken.push(changed);
    }
    for (i, bytes) in broken.iter().enumerate() {
        fs::write(&path, bytes).unwrap();
        let r = Resources::load(&f.0).unwrap();
        assert!(r.fields.is_none(), "damaged PFL1 accepted at {i}");
        assert_eq!(r.query("nihao", "", false, 6)[0].text, "你好");
    }
}

#[test]
fn dialogue_obeys_keys_context_and_privacy() {
    let f = Fixture::new();
    fs::write(f.0.join("dialogue-zh.bin"), dialogue_fixture()).unwrap();
    let data = Resources::load(&f.0).unwrap();
    let model = data.dialogue.as_ref().unwrap();
    for (code, nine) in [
        ("nihaonihao", false),
        ("nhnh", false),
        ("nhaonih", false),
        ("6442664426", true),
        ("6464", true),
    ] {
        let mut out = Vec::new();
        model.suggest(
            &data.trie,
            code,
            "",
            nine,
            dialogue::Reading::Unconfirmed,
            &mut out,
        );
        assert_eq!(out.len(), 1);
        assert_eq!(
            (&*out[0].text, out[0].consumed, &*out[0].hint),
            ("你好你好", code.len(), "")
        );
    }
    for bad in [
        "n'hnh",
        "nihaon",
        "nihaonihaox",
        "64426'64426",
        "64",
        "你好",
    ] {
        let mut out = Vec::new();
        model.suggest(
            &data.trie,
            bad,
            "",
            bad.starts_with('6'),
            dialogue::Reading::Unconfirmed,
            &mut out,
        );
        assert!(out.is_empty(), "{bad}");
    }
    let suffix = data.predict("你好");
    assert!(suffix.iter().any(|v| v.text == "你好" && v.consumed == 0));
    let mut after_punctuation = Vec::new();
    model.suggest(
        &data.trie,
        "",
        "你好。",
        false,
        dialogue::Reading::Unconfirmed,
        &mut after_punctuation,
    );
    assert!(after_punctuation.is_empty());
    for (code, nine, hint) in [("nihaoni", false, "hao"), ("644266", true, "426")] {
        let out = data.query(code, "", nine, 6);
        assert_eq!(out[0].text, "你好你");
        let c = out.iter().find(|c| c.text == "你好你好").unwrap();
        assert_eq!((&*c.hint, c.consumed), (hint, code.len()));
    }
    let mut s = Session::new(data, false, false);
    type_text(&mut s, "nihaoni");
    let i = s.page().iter().position(|c| c.text == "你好你好").unwrap();
    assert!(i > 0);
    assert!(s.choose(s.revision, i));
    assert_eq!(s.commit, "你好你好");
    type_text(&mut s, "nihaoni");
    let stale = s.revision;
    s.set_privacy(Privacy::Private);
    assert!(!s.choose(stale, i));
    type_text(&mut s, "nihaoni");
    assert!(s.page().iter().all(|c| c.hint.is_empty()));
    assert!(s.key(32, 0));
    assert_eq!(s.commit, "你好你");
}

#[test]
fn damaged_dialogue_assets_do_not_disable_the_keyboard() {
    let f = Fixture::new();
    let raw = dialogue_fixture();
    let path = f.0.join("dialogue-zh.bin");
    fs::write(f.0.join("dialogue-keys.bin"), b"PDK1").unwrap();
    fs::write(f.0.join("dialogue-next.bin"), b"PDC1").unwrap();
    let mut broken = vec![raw[..19].to_vec(), raw[..raw.len() - 1].to_vec()];
    for i in [0, 4, 8, 12, 16, 20, 25, 27, 39, 42, 46, 52] {
        let mut changed = raw.clone();
        changed[i] = 0xff;
        if i >= 20 {
            let crc = dialogue::crc32(&changed[20..]);
            changed[16..20].copy_from_slice(&crc.to_be_bytes());
        }
        broken.push(changed);
    }
    let mut longer = raw.clone();
    longer.push(0);
    let crc = dialogue::crc32(&longer[20..]);
    longer[16..20].copy_from_slice(&crc.to_be_bytes());
    broken.push(longer);
    for (i, bytes) in broken.iter().enumerate() {
        fs::write(&path, bytes).unwrap();
        let r = Resources::load(&f.0).unwrap();
        assert!(r.dialogue.is_none(), "damaged PDL1 accepted at {i}");
        assert_eq!(r.query("nihao", "", false, 6)[0].text, "你好");
    }
    fs::write(&path, raw).unwrap();
    let r = Resources::load(&f.0).unwrap();
    assert!(r.dialogue.is_some());
    assert_eq!(r.query("nihaoni", "", false, 6)[0].text, "你好你");
    assert!(r.continuations.next("你好").is_empty());
    assert!(r.predict("你好").iter().any(|v| v.text == "你好"));
}

#[test]
#[ignore = "requires staged resources from platforms/prepare.py"]
fn packaged_dialogue() {
    let dir = PathBuf::from(std::env::var_os("PRELUDE_MODEL_DIR").expect("set PRELUDE_MODEL_DIR"));
    let r = Resources::load(&dir).unwrap();
    assert!(r.dialogue.is_some());
    if let Some(words) = &r.words {
        // A repeated branch, a new sibling, a change of context, and a
        // return to the first input must agree with independent forward passes.
        let mut rows = Default::default();
        for (context, texts) in [
            ("", ["今天晚上", "今天下雨", "我们一起"]),
            ("", ["我们一起", "今天晚上", "今天下雨"]),
            ("", ["今天一起", "今天晚上吃", "明天早上"]),
            ("那就", ["今天一起", "今天晚上吃", "明天早上"]),
            ("那就", ["明天一起", "今天晚上吃", "今天吃饭"]),
            ("", ["今天晚上", "今天下雨", "我们一起"]),
            // Move a common prefix across the context / prediction boundary.
            // A cached KV row need not have an output distribution yet.
            ("今天晚上", ["一起吃饭", "一起去", "在家吃"]),
            ("今天", ["晚上一起吃", "晚上吃饭", "晚上一样"]),
            ("今天晚上", ["在家吃", "一起去", "一起吃饭"]),
            ("今天晚", ["上在家吃", "上一起去", "上一起吃饭"]),
        ] {
            let fresh = words.paths(context, &texts, 16, &mut Default::default());
            assert_eq!(fresh.len(), texts.len());
            assert_eq!(fresh, words.paths(context, &texts, 16, &mut rows));
        }
    }
    assert!(!r.continuations.next("今天晚上").is_empty());
    assert!(r.continuations.next("今天晚上。").is_empty());
    let mut mixed = Vec::new();
    r.keys
        .supplement(&r, "wzaidtshang", "", false, false, &mut mixed);
    assert!(!mixed.is_empty(), "missing or incompatible PDK1");
    let width = if r.has_word_model() { 24 } else { 6 };
    // The leading reading may be either xi + an or xian. A long list of
    // homophones for one must not bury common characters of the other.
    for code in ["xianhuochezhan", "xianrenzhang"] {
        let row = r.query(code, "", false, width);
        for (word, end) in [("西", 2), ("显", 4)] {
            assert!(
                row.iter()
                    .take(200)
                    .any(|c| c.text == word && c.consumed == end),
                "missing {word}/{end} for {code}"
            );
        }
    }
    if dir.join("fields-zh.bin").is_file() {
        assert!(r.fields.is_some(), "packaged PFL1 was not loaded");
        for (code, word, limit) in [
            ("chanpinluxiantu", "产品路线图", 1),
            ("cplxt", "产品路线图", 5),
            ("muluyema", "目录页码", 5),
        ] {
            assert!(r
                .query(code, "", false, width)
                .iter()
                .take(limit)
                .any(|c| c.text == word && c.consumed == code.len() && c.hint.is_empty()));
        }
        assert!(r
            .predict("目录页码")
            .iter()
            .take(5)
            .any(|c| c.text == "再对一遍" && c.consumed == 0));
        assert!(!r
            .predict_with_chat("目录页码", false)
            .iter()
            .any(|c| c.text == "再对一遍"));
    }
    if r.has_word_model() {
        // Check the actual keyboard paths, including the smaller mobile
        // search beam and repeated incremental queries in one session.
        for touch in [false, true] {
            let mut s = Session::new(r.clone(), touch, touch);
            type_text(&mut s, "f");
            assert_eq!(s.page()[0].text, "发");
            s.reset();
            type_text(&mut s, "jiagou");
            assert_eq!(s.page()[0].text, "架构");
            // Only one of each pair has a separate path in the small trie.
            // Preserve the model's correct reading and keep its alternative.
            for (input, first, other) in [
                ("wendingqi", "稳定期", "稳定器"),
                ("pingdengquanli", "平等权利", "平等权力"),
            ] {
                s.reset();
                type_text(&mut s, input);
                assert_eq!(s.page()[0].text, first);
                assert!(s
                    .page()
                    .iter()
                    .any(|c| c.text == other && c.consumed == input.len()));
            }
            s.reset();
            type_text(&mut s, "huafenchi");
            let index = s
                .page()
                .iter()
                .position(|c| c.text == "化粪池" && c.consumed == 9 && c.hint.is_empty())
                .expect("fully spelled dictionary term outside the first page");
            assert_eq!(index, 0);
            assert!(s.choose(s.revision, index));
            assert_eq!(s.commit, "化粪池");
        }
        let code = "gengnanbeijianshi";
        let ranked = r.query(code, "它们经过加密", false, width);
        assert!(ranked
            .iter()
            .take(5)
            .any(|c| c.text == "更难被监视" && c.consumed == code.len()));
        assert!(ranked
            .iter()
            .take(9)
            .any(|c| c.text == "更难" && c.consumed == 7));
        let out = r.query("wjdn", "", false, width);
        let partial = out
            .iter()
            .position(|c| c.text == "我觉得" && c.consumed == 3)
            .unwrap();
        assert!(partial < 9 && out[..partial].iter().all(|c| c.text != "我觉"));
    }
    if dir.join("nine-initials.bin").is_file() {
        // A second spelling hypothesis must not overwrite the shortlist
        // already produced by the dedicated long-initials encoder.
        let code = "589797236";
        let out = r.query(code, "", true, width);
        assert!(out.iter().take(5).any(|c| c.text == "今天晚上一起吃饭吗"
            && c.consumed == code.len()
            && c.hint.is_empty()));
        assert!(
            out.iter()
                .take(5)
                .filter(|c| c.text.chars().count() == code.len() && c.consumed == code.len())
                .count()
                >= 3
        );
        // A high-count repeated phrase must not push a confident four-key
        // sentence beneath the entire group of first-character suggestions.
        if r.has_word_model()
            && fs::read(dir.join("nine-order.bin")).is_ok_and(|orders| orders.starts_with(b"P9R3"))
        {
            let mut keys = Session::new(r.clone(), true, true);
            assert!(keys.key(key::SET_T9, 0));
            type_text(&mut keys, "9595");
            assert_eq!(keys.page()[0].text, "我记下了");
            for reply in ["我记下了", "辛苦辛苦"] {
                assert!(keys
                    .page()
                    .iter()
                    .take(5)
                    .any(|c| { c.text == reply && c.consumed == 4 && c.hint.is_empty() }));
            }
            assert!(keys.choose(keys.revision, 0));
            assert_eq!(keys.commit, "我记下了");
        }
        // 96 can be "wo" or the two initials "w m". Follow the
        // model's sentence and leave the second initial for the user.
        let mut s = Session::new(r.clone(), true, true);
        assert!(s.key(key::SET_T9, 0));
        type_text(&mut s, "96977232");
        let sentence = s
            .page()
            .iter()
            .find(|c| {
                c.consumed == 8 && c.text.starts_with("我们一起") && c.text.chars().count() == 8
            })
            .unwrap()
            .text
            .clone();
        for (word, suffix) in [("我", "6977232"), ("我们", "977232"), ("我们一起", "7232")] {
            let i = s.page().iter().position(|c| c.text == word).unwrap();
            assert!(s.choose(s.revision, i));
            assert_eq!(s.preedit(), format!("{word}{suffix}"));
            assert_eq!(s.page()[0].text, sentence.strip_prefix(word).unwrap());
            assert_eq!(s.page()[0].consumed, suffix.len());
            assert!(s.key(key::BACKSPACE, 0));
            assert_eq!(s.preedit(), "96977232");
        }
        for (word, suffix) in [("我们", "977232"), ("一起", "7232")] {
            let i = s.page().iter().position(|c| c.text == word).unwrap();
            assert!(s.choose(s.revision, i));
            assert!(s.commit.is_empty());
            assert!(s.preedit().ends_with(suffix));
        }
        let last = &sentence["我们一起".len()..];
        assert_eq!(s.page()[0].text, last);
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.page()[0].text, &sentence["我们".len()..]);
        let i = s.page().iter().position(|c| c.text == "一起").unwrap();
        assert!(s.choose(s.revision, i));
        let before_change = s.revision;
        type_text(&mut s, "8");
        assert!(!s.choose(before_change, 0));
        assert_ne!(s.page().first().map(|c| c.text.as_str()), Some(last));
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), "我们9772328");
        s.reset();
        type_text(&mut s, "96977232");
        for word in ["我们", "一起", last] {
            let i = s.page().iter().position(|c| c.text == word).unwrap();
            assert!(s.choose(s.revision, i));
        }
        assert_eq!(s.commit, sentence);
        assert!(!s.composing());
        // Choosing 也 (ye) consumes the same two digits as 我都 (w d).
        // Keep only the remaining syllables if there is no fresh path.
        s.reset();
        type_text(&mut s, "9359276593345");
        let i = s.page().iter().position(|c| c.text == "也").unwrap();
        let original = s.page()[0].text.clone();
        assert!(s.choose(s.revision, i));
        assert_eq!(s.preedit(), "也59276593345");
        assert_eq!(
            s.page()[0].text,
            original.chars().skip(2).collect::<String>()
        );
        let mixed = r.query("976347443532", "", true, width);
        assert!(mixed
            .iter()
            .take(10)
            .any(|c| c.text == "我是没事" && c.consumed == 8));
    }
    for (code, nine, word) in [
        ("shen", false, "深"),
        ("926", true, "完"),
        ("936", true, "文"),
        ("6426", true, "念"),
        ("43", true, "好的"),
    ] {
        let out = r.query(code, "", nine, width);
        assert!(
            out.iter()
                .take(5)
                .any(|c| c.text == word && c.consumed == code.len() && c.hint.is_empty()),
            "{code} {word}"
        );
    }
    for (code, nine, word) in [
        ("zhend", false, "真的"),
        ("wanl", false, "完了"),
        ("6664", true, "弄"),
        ("4242426", true, "改变"),
        ("744336", true, "十分"),
    ] {
        assert_eq!(r.query(code, "", nine, width)[0].text, word, "{code}");
    }
    for (py, expected) in [
        ("wzdts", "我在地铁上"),
        ("wzaidtshang", "我在地铁上"),
        ("ciyuan", "词元"),
        ("shoucuo", "手搓"),
        ("jintianwanshangchi", "今天晚上吃什么"),
    ] {
        let out = r.query(py, "", false, width);
        assert!(
            out.iter()
                .take(5)
                .any(|c| c.text == expected && c.consumed == py.len()),
            "{py} {out:?}"
        );
        assert!(out[0].hint.is_empty());
    }
}
