//! Tiny on-disk fixture. No training corpus or generated assets are needed to
//! run these tests with cargo test --no-default-features.
use super::*;
use std::fs;
use std::path::PathBuf;
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    Arc,
};

#[path = "runtime_tests.rs"]
mod runtime_tests;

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
pub(super) fn fixture() -> Arc<Resources> {
    let f = Fixture::new();
    Resources::load(&f.0).unwrap()
}
fn type_text(s: &mut Session, text: &str) {
    for c in text.chars() {
        let rev = s.revision;
        assert!(
            s.test(c as u32, 0),
            "rejected {c:?} after {:?} ({:?}, {} choices)",
            s.preedit(),
            s.mode,
            s.choices.len()
        );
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
    for bad in [
        "",
        "ni''hao",
        "'n",
        "你好",
        "ni1",
        &"n".repeat(decode::COMPOSE_LIMIT + 1),
    ] {
        assert!(data.query(bad, "", false, 24).is_empty());
    }
    assert_eq!(data.wubi("wq")[0].text, "你");
    assert_eq!(data.wubi("wq")[1].hint, "vb");
    assert_eq!(data.predict("你")[0].text, "好");
}

#[test]
fn single_edit_respects_the_original_syllable_offsets() {
    let data = fixture();
    for (raw, cut) in [
        ("nihapni", 5),  // adjacent key
        ("niahoni", 5),  // transposition
        ("nihoni", 4),   // missing vowel
        ("nihaaoni", 6), // repeated key
    ] {
        let row = data.query(raw, "", false, 6);
        assert_eq!(row[0].text, "你好你", "{raw}");
        assert_eq!(row[0].consumed, raw.len());
        assert!(
            row.iter().any(|c| c.text == "你好" && c.consumed == cut),
            "incorrect prefix after repairing {raw}"
        );
        let mut s = Session::new(data.clone(), false, true);
        type_text(&mut s, raw);
        let index = s.page().iter().position(|c| c.text == "你好").unwrap();
        assert!(s.choose(s.revision, index));
        assert_eq!(s.preedit(), "你好ni");
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), raw);
    }
    for raw in ["ni'hap'ni", "nihaphap", "nhnhnh"] {
        assert!(!data
            .query(raw, "", false, 6)
            .iter()
            .any(|c| c.consumed == raw.len() && (c.text == "你好你" || c.text == "你好好")));
    }
    assert!(data.repairs.lattice(&data.trie, b"nihaphap").is_none());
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
fn supplementary_openings_honor_each_separator_and_rare_only_syllables() {
    let f = Fixture::new();
    fs::write(
        f.0.join("rare.tsv"),
        "336\t扽\t0\na\t啊\t0\nden\t扽\t0\nnihao\t妳好\t4\nnihao\t泥郝\t2\n\
         nihaoni\t妳好妳\t36\nnihaoni\t泥好泥\t20\n",
    )
    .unwrap();
    let r = Resources::load(&f.0).unwrap();
    let row = r.query("ni'hao'ni'hao", "", false, 6);
    for (word, end) in [("妳好", 7), ("妳好妳", 10)] {
        assert!(row.iter().any(|c| c.text == word && c.consumed == end));
    }
    assert!(!row
        .iter()
        .any(|c| matches!(c.text.as_str(), "泥郝" | "泥好泥")));
    for (keys, word, end) in [
        ("ani", "啊", 1),
        ("denni", "扽", 3),
        ("den'ni", "扽", 4),
        ("33664", "扽", 3),
    ] {
        let nine = keys.as_bytes()[0].is_ascii_digit();
        let mut s = Session::new(r.clone(), nine, nine);
        if nine {
            assert!(s.key(key::SET_T9, 0));
        }
        type_text(&mut s, keys);
        let i = s
            .page()
            .iter()
            .position(|c| c.text == word && c.consumed == end);
        assert!(s.choose(s.revision, i.unwrap_or_else(|| panic!("{keys}"))));
        assert_eq!(s.preedit(), format!("{word}{}", &keys[end..]));
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), keys);
    }
}

#[test]
fn one_digit_alternative_shows_its_cut_and_restores_the_exact_keys() {
    // 64 can be ni or n + h. Both readings start with the same glyph.
    let mut s = Session::new(fixture(), true, true);
    assert!(s.key(key::SET_T9, 0));
    type_text(&mut s, "64");
    let row = s.page();
    assert!(row
        .iter()
        .any(|c| c.text == "你" && c.consumed == 2 && c.hint.is_empty()));
    let i = row
        .iter()
        .position(|c| c.text == "你" && c.consumed == 1)
        .unwrap();
    assert_eq!(row[i].hint, "6'");
    let revision = s.revision;
    assert!(s.choose(revision, i));
    assert_eq!(s.preedit(), "你4");
    assert!(!s.choose(revision, i));
    assert!(s.key(key::BACKSPACE, 0));
    assert_eq!(s.preedit(), "64");
    assert!(s.choose(s.revision, i));
    assert!(s.choose(s.revision, 0));
    assert_eq!(s.commit, "你好");
}

#[test]
fn unique_supplement_follows_the_same_cuts_and_never_takes_the_default() {
    let f = Fixture::new();
    let keys = "nihaonihao";
    // ni / hao / ni / hao begins at keys 0, 2, 5 and 7. Bit zero
    // is implicit in the on-disk supplementary table.
    let base = Resources::load(&f.0).unwrap().query(keys, "", false, 24);
    for (rows, eligible) in [
        ("nihaonihao\t妳好妳好\t164\n", true),
        ("nihaonihao\t妳好妳好\t162\n", false),
        (
            "nihaonihao\t妳好妳好\t164\nnihaonihao\t泥好泥好\t164\n",
            false,
        ),
    ] {
        fs::write(f.0.join("rare.tsv"), rows).unwrap();
        let r = Resources::load(&f.0).unwrap();
        let row = r.query(keys, "", false, 24);
        assert_eq!(row[0].text, base[0].text);
        let at = row.iter().position(|c| c.text == "妳好妳好").unwrap();
        assert_eq!(row[at].consumed, keys.len());
        assert_eq!(at < 3, eligible);
        assert!(!r
            .query("nihaonhao", "", false, 24)
            .iter()
            .any(|c| c.text == "妳好妳好"));
    }
}

#[test]
fn shared_seat_follows_switches_without_copying_editor_state() {
    let data = fixture();
    let seat = Arc::new(InputSeat::default());
    let editor = || {
        let mut s = Session::new(data.clone(), false, false);
        s.attach_seat(seat.clone());
        s
    };
    let mut a = editor();
    let mut b = editor();
    type_text(&mut a, "nihao");
    let revision = a.revision;
    assert!(b.preedit().is_empty() && b.choices.is_empty());
    assert!(b.key(key::TOGGLE, 0));
    assert_eq!(b.mode, Mode::English);
    a.sync();
    assert_eq!((a.mode, a.revision), (Mode::Pinyin, revision));
    assert_eq!(a.preedit(), "nihao");
    assert!(a.choose(revision, 0));
    assert_eq!(a.commit, "你好");
    let mut c = editor();
    assert_eq!(c.mode, Mode::English);
    assert!(c.commit.is_empty() && c.preedit().is_empty());
    a.sync();
    assert_eq!(a.mode, Mode::English);
    assert!(a.commit.is_empty());
    assert!(c.key(key::TOGGLE, 0));
    assert!(c.key(key::PUNCTUATION, 0));
    assert!(c.key(key::SET_WUBI, 0));
    b.sync();
    assert_eq!(b.mode, Mode::Wubi);
    assert!(!b.snapshot().punctuation);

    // Password, standalone and touch contexts cannot publish a switch.
    a.set_privacy(Privacy::Secure);
    assert!(!a.key(key::TOGGLE, 0));
    assert_eq!(editor().mode, Mode::Wubi);
    assert_eq!(Session::new(data.clone(), false, false).mode, Mode::Pinyin);
    let mut touch = Session::new(data, true, false);
    touch.attach_seat(seat);
    assert_eq!(touch.mode, Mode::Pinyin);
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
                .services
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
fn offered_endings_require_compatible_raw_keys() {
    let r = fixture();
    for code in ["nihao", "nh", "nih", "nhao"] {
        assert!(r.trie.aligns("你好", code, false), "{code}");
    }
    for code in [
        "", "h", "nha", "nhi", "n'ihao", "nihaof", "nihao1", "你", "444",
    ] {
        assert!(!r.trie.aligns("你好", code, false), "{code}");
        assert!(!r.trie.aligns("你好", code, true), "{code}");
    }
    for code in ["nihoa", "nihaao", "niho", "nihso"] {
        assert!(!r.trie.aligns("你好", code, false), "{code}");
        assert!(r.trie.aligns("你好", code, true), "{code}");
    }
    for code in ["niha", "nihaof", "ihao", "ntheo", "nihpo", "nihao"] {
        assert!(!correction::one_edit(code.as_bytes(), b"nihao"), "{code}");
    }
    assert!(!r.trie.aligns("你好", &"n".repeat(64), true));
    assert!(!r.trie.aligns("你们", "nimen", true));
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
fn touch_digits_start_a_new_word_while_suggestions_are_visible() {
    let mut s = Session::new(fixture(), true, true);
    assert!(s.key(key::SET_T9, 0));
    type_text(&mut s, "64");
    assert!(s.choose(s.revision, 0));
    assert_eq!(s.commit, "你");
    let previous = s.revision;
    let next = s
        .page()
        .iter()
        .position(|c| c.text == "好")
        .expect("touch continuation");
    assert!(!s.key(32, 0));
    type_text(&mut s, "6");
    assert_eq!(s.preedit(), "6");
    assert!(s.commit.is_empty());
    assert!(!s.choose(previous, next));
    type_text(&mut s, "4");
    assert!(s.choose(s.revision, 0));
    let i = s.page().iter().position(|c| c.text == "好").unwrap();
    assert!(s.choose(s.revision, i));
    assert_eq!(s.commit, "好");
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
        assert!(data.services.undo_pick.set(Box::new(move || enabled)).is_ok());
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
    type_text(&mut s, &"i".repeat(decode::COMPOSE_LIMIT));
    type_text(&mut s, "'");
    assert_eq!(s.preedit(), "i".repeat(decode::COMPOSE_LIMIT));
    assert!(s.commit.is_empty());
}

#[test]
fn long_drafts_preserve_unknown_characters_and_the_exact_key_tail() {
    let f = Fixture::new();
    fs::write(
        f.0.join("rare.tsv"),
        "426\t郝\t0\n64\t妳\t0\nhao\t郝\t0\nni\t妳\t0\n",
    )
    .unwrap();
    let data = Resources::load(&f.0).unwrap();
    for (code, nine, touch) in [
        ("nihao", false, false),
        ("nihao", false, true),
        ("64426", true, true),
    ] {
        for separated in [false, true] {
            let sep = if separated { "'" } else { "" };
            let keys = vec![code; 20].join(sep);
            let typed = if nine {
                keys.replace('\'', "1")
            } else {
                keys.clone()
            };
            let mut s = Session::new(data.clone(), touch, touch);
            if nine {
                assert!(s.key(key::SET_T9, 0));
            }
            type_text(&mut s, &typed);
            assert_eq!(s.preedit(), keys);
            assert_eq!(s.caret(), keys.len());
            assert!(s.commit.is_empty());
            let pick = |s: &mut Session, word: &str, count: usize| {
                let i = s
                    .choices
                    .iter()
                    .position(|c| {
                        c.text == word
                            && (c.consumed == count || (separated && c.consumed == count + 1))
                    })
                    .unwrap_or_else(|| panic!("missing {word} in {}", s.preedit()));
                for _ in 0..i / PAGE {
                    assert!(s.key(key::PAGE_DOWN, 0));
                }
                assert!(s.choose(s.revision, i % PAGE));
            };
            assert!(s
                .choices
                .iter()
                .all(|c| c.consumed > 0 && c.consumed < decode::LIMIT));
            let old = s.revision;
            pick(&mut s, "妳", 2);
            assert_eq!(s.preedit(), format!("妳{}", &keys[2..]));
            assert!(s.commit.is_empty());
            assert!(!s.choose(old, 0));
            assert!(s.key(key::BACKSPACE, 0));
            assert_eq!(s.preedit(), keys);
            assert_eq!(s.caret(), keys.len());
            pick(&mut s, "妳", 2);
            pick(&mut s, "郝", 3);
            assert_eq!(s.preedit(), format!("妳郝{}", &keys[5 + sep.len()..]));
            for _ in 0..19 {
                pick(&mut s, "你好", 5);
            }
            assert_eq!(s.commit, format!("妳郝{}", "你好".repeat(19)));
            assert!(!s.composing());
            type_text(&mut s, &typed);
            assert!(s.key(key::HOME, 0));
            assert!(s.key(key::DELETE, 0));
            assert_eq!(s.preedit(), &keys[1..]);
            type_text(&mut s, &typed[..1]);
            assert_eq!(s.caret(), 1);
            assert!(s.key(key::END, 0));
            assert!(s.key(key::BACKSPACE, 0));
            assert_eq!(s.preedit(), &keys[..keys.len() - 1]);
            assert!(s.key(key::RETURN, 0));
            assert_eq!(s.commit, &keys[..keys.len() - 1]);
        }
    }
}

#[test]
fn long_windows_do_not_treat_incomplete_last_syllables_as_complete() {
    let data = fixture();
    for (code, nine) in [("nihao", false), ("64426", true)] {
        let keys = code.repeat(20); // Window ends in ha, not hao.
        let row = data.query(&keys, "", nine, 8);
        assert!(row.iter().any(|c| c.text == "你" && c.consumed == 2));
        assert!(row.iter().all(|c| c.consumed < decode::LIMIT));
        // A separator exactly after the window authorizes the whole prefix.
        let first = code[..2].repeat(decode::LIMIT / 2);
        let separated = format!("{first}'{code}");
        let row = data.query(&separated, "", nine, 8);
        assert!(row.iter().any(|c| c.consumed == decode::LIMIT));
        for bad in [
            format!("{keys}A"),
            format!("{keys}''"),
            format!("{keys}叁"),
            code.repeat(60),
        ] {
            assert!(data.query(&bad, "", nine, 8).is_empty());
        }
    }
}

#[test]
fn typing_past_the_key_limit_commits_only_the_oldest_confirmed_piece() {
    for (code, touch, nine) in [
        ("ni", false, false),
        ("ni", true, false),
        ("64", true, true),
    ] {
        let count = decode::COMPOSE_LIMIT / code.len();
        let keys = code.repeat(count);
        for private in [false, true] {
            let mut s = Session::new(fixture(), touch, touch);
            if private {
                s.set_privacy(Privacy::Private);
            }
            if nine {
                assert!(s.key(key::SET_T9, 0));
            }
            type_text(&mut s, &keys);
            assert!(s.commit.is_empty());
            for _ in 0..2 {
                let i = s
                    .page()
                    .iter()
                    .position(|c| c.text == "你" && c.consumed == code.len())
                    .unwrap();
                assert!(s.choose(s.revision, i));
                assert!(s.commit.is_empty());
            }
            let previous = s.revision;
            type_text(&mut s, &code[..1]);
            assert_eq!(s.commit, "你");
            assert!(!s.acknowledge(s.revision));
            assert_eq!(
                s.preedit(),
                format!("你{}{}", code.repeat(count - 2), &code[..1])
            );
            assert!(!s.choose(previous, 0));
            assert!(s.key(key::BACKSPACE, 0));
            let remaining = format!("{}{}", code.repeat(count - 1), &code[..1]);
            assert_eq!(s.preedit(), remaining);
            assert!(s.commit.is_empty());
            assert!(s.key(key::RETURN, 0));
            assert_eq!(s.commit, remaining);
        }
        // With no selection the previous full-width boundary still applies.
        let mut s = Session::new(fixture(), touch, touch);
        if nine {
            assert!(s.key(key::SET_T9, 0));
        }
        type_text(&mut s, &keys);
        type_text(&mut s, if nine { "1" } else { "'" });
        assert_eq!(s.preedit(), keys);
        type_text(&mut s, &code[..1]);
        assert_eq!(s.commit, "你".repeat(count));
        assert_eq!(s.preedit(), &code[..1]);
    }
}

#[test]
fn automatic_split_skips_learning_until_a_new_composition() {
    struct Learner;
    impl desktop::Desktop for Learner {
        fn options(&self) -> desktop::Settings {
            desktop::Settings {
                learn: true,
                ..Default::default()
            }
        }
        fn confirmed(&self, _: &desktop::Selection, _: Option<&desktop::Selection>) -> bool {
            true
        }
    }
    let data = fixture();
    assert!(data.services.desktop.set(Box::new(Learner)).is_ok());
    let mut s = Session::new(data, false, false);
    // Alternate characters so the repetitive-text privacy filter cannot
    // mask a learning event from the automatic boundary.
    let count = decode::COMPOSE_LIMIT / 5;
    let keys = "nihao".repeat(count + 1);
    type_text(&mut s, &keys[..decode::COMPOSE_LIMIT]);
    let i = s
        .page()
        .iter()
        .position(|c| c.text == "你好" && c.consumed == 5)
        .unwrap();
    assert!(s.choose(s.revision, i));
    type_text(&mut s, &keys[decode::COMPOSE_LIMIT..=decode::COMPOSE_LIMIT]);
    assert_eq!(s.commit, "你好");
    assert!(!s.acknowledge(s.revision));
    type_text(&mut s, &keys[decode::COMPOSE_LIMIT + 1..]);
    for _ in 0..count {
        if !s.composing() {
            break;
        }
        assert!(s.choose(s.revision, 0));
    }
    assert_eq!(s.commit, "你好".repeat(count));
    assert!(!s.acknowledge(s.revision));
    type_text(&mut s, "ni");
    assert!(s.choose(s.revision, 0));
    assert!(s.acknowledge(s.revision));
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

/// Check the loaded tables independently of the decoder's candidate limits.
/// A word containing a character, or that character with the wrong cut,
/// cannot substitute for a selectable first character.
#[test]
#[ignore = "requires staged resources from platforms/prepare.py"]
fn packaged_opening_inventory() {
    use std::collections::{BTreeMap, BTreeSet};

    let dir = PathBuf::from(std::env::var_os("PRELUDE_MODEL_DIR").expect("set PRELUDE_MODEL_DIR"));
    let r = Resources::load(&dir).unwrap();
    let mobile = dir.join("nine-order.bin").is_file();
    let mut readings = BTreeMap::<&str, BTreeSet<&str>>::new();
    for (node, id) in r.trie.children(0) {
        let code = &r.trie.syllables[id as usize];
        for (word, _) in r.trie.readings(node, false) {
            if word.chars().count() == 1 {
                readings.entry(code).or_default().insert(word);
            }
        }
    }
    if let Some(rare) = &r.rare {
        for (code, word, _) in rare.lookup("", true) {
            if word.chars().count() == 1 && code.bytes().all(|b| b.is_ascii_lowercase()) {
                readings.entry(code).or_default().insert(word);
            }
        }
    }
    assert!(!readings.is_empty());
    for nine in [false, true] {
        if nine && !mobile {
            continue;
        }
        let encode = |s: &str| if nine { data::t9(s) } else { s.to_owned() };
        let mut groups = BTreeMap::<String, BTreeSet<&str>>::new();
        for (py, words) in &readings {
            groups.entry(encode(py)).or_default().extend(words);
        }
        // Bare syllables (e.g. 94364 for 征) must not be lost to a
        // shorter reading when whole sentence paths are deferred.
        for suffix in ["", "yige", "'yige"] {
            let separator = usize::from(suffix.starts_with('\''));
            let tail = encode(&suffix[separator..]);
            let mut total = 0;
            let mut early = 0;
            let mut session = Session::new(r.clone(), mobile, mobile);
            if nine {
                assert!(session.key(key::SET_T9, 0));
            }
            for (code, expected) in &groups {
                session.reset();
                let keys = format!("{code}{}{tail}", &suffix[..separator]);
                let cut = code.len() + separator;
                type_text(&mut session, &keys);
                let mut missing = expected.clone();
                for (i, c) in session.choices.iter().enumerate() {
                    if c.consumed == cut && missing.remove(c.text.as_str()) && i < 200 {
                        early += 1;
                    }
                }
                assert!(missing.is_empty(), "{keys}/{cut} missing {missing:?}");
                total += expected.len();
            }
            println!(
                "nine={nine} suffix={suffix:?} codes={} readings={total} first200={early}",
                groups.len()
            );
        }
    }
}

#[test]
#[ignore = "requires staged resources from platforms/prepare.py"]
fn packaged_dialogue() {
    let dir = PathBuf::from(std::env::var_os("PRELUDE_MODEL_DIR").expect("set PRELUDE_MODEL_DIR"));
    let r = Resources::load(&dir).unwrap();
    assert!(r.dialogue.is_some());
    if dir.join("classics.bin").is_file() {
        assert!(r.classics.is_some(), "packaged PCL1 was not loaded");
        let mut s = Session::new(r.clone(), false, false);
        s.set_context("疑是地上霜，");
        assert!(s.page().is_empty());
        type_text(&mut s, "jtwmy");
        assert_eq!(s.page()[0].text, "举头望明月");
        assert!(s
            .page()
            .iter()
            .any(|c| c.consumed < 5 && "举头望明月".starts_with(&c.text)));
        let slot = s
            .choices
            .iter()
            .position(|c| c.text == "举头" || c.text == "举")
            .unwrap();
        for _ in 0..slot / s.page_size() {
            assert!(s.key(key::PAGE_DOWN, 0));
        }
        let local = slot % s.page_size();
        let pick = s.page()[local].clone();
        assert_eq!(pick.consumed, pick.text.chars().count());
        assert!(s.choose(s.revision, local));
        assert_eq!(
            s.preedit(),
            format!("{}{}", pick.text, &"jtwmy"[pick.consumed..])
        );
        assert_eq!(format!("{}{}", pick.text, s.page()[0].text), "举头望明月");
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), "jtwmy");
        assert!(s.key(key::RETURN, 0));
        assert_eq!(s.commit, "jtwmy");
        s.reset();
        type_text(&mut s, "yysb");
        assert_eq!(s.page()[0].text, "语音识别");
        s.reset();
        s.set_context("杲杲出日，");
        type_text(&mut s, "yysb");
        assert_eq!(s.page()[0].text, "愿言思伯");
        s.reset();
        s.set_privacy(Privacy::Private);
        s.set_context("杲杲出日，");
        type_text(&mut s, "yysb");
        assert!(s.page().iter().all(|c| c.text != "愿言思伯"));
        for (raw, ctx, word) in [
            ("ditousgx", "举头望明月。", "低头思故乡"),
            ("chuangqianmingyueguang", "", "床前明月光"),
            ("xinxiangshicheng", "", "心想事成"),
        ] {
            let row = r.query(raw, ctx, false, 24);
            assert_eq!(row[0].text, word, "{raw}");
            assert_eq!(row[0].consumed, raw.len());
            assert_eq!(row.iter().filter(|c| c.text == word).count(), 1);
        }
        for (code, context, expected) in [
            ("smcg", "", "什么餐馆"),
            ("dwjg", "", "多玩几个"),
            ("bmzz", "", "拔苗助长"),
        ] {
            let list = r.query(code, context, false, 24);
            assert_eq!(list[0].text, expected, "{code}");
        }
        let mut mobile = Session::new(r.clone(), true, true);
        assert!(mobile.key(key::SET_T9, 0));
        mobile.set_context("洪都新府，");
        type_text(&mut mobile, "9399");
        assert_eq!(mobile.page()[0].text, "星分翼轸");
        mobile.reset();
        mobile.set_context("今天辛苦了，今晚");
        type_text(&mut mobile, "9399");
        assert_ne!(mobile.page()[0].text, "星分翼轸");
    }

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
    r.keys.supplement(
        &r,
        "wzaidtshang",
        "",
        segments::Input::Letters,
        false,
        &mut mixed,
    );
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
    for (code, word) in [
        ("qingwenditiezanzenmezou", "请问地铁站怎么走"),
        ("woimngtianshangban", "我明天上班"),
        ("womasangjiudao", "我马上就到"),
        ("fenbushixitong", "分布式系统"),
        ("bianyiqi", "编译器"),
        ("qingqingdetuikaimen", "轻轻地推开门"),
        ("chidehenbao", "吃得很饱"),
        ("mamadeshengri", "妈妈的生日"),
    ] {
        let row = r.query(code, "", false, width);
        assert_eq!(
            (&*row[0].text, row[0].consumed),
            (word, code.len()),
            "{code}"
        );
    }
    if r.rare.is_some() {
        let code = "jianshufenlie";
        let row = r.query(code, "", false, width);
        assert!(row
            .iter()
            .take(9)
            .any(|c| c.text == "减数分裂" && c.consumed == code.len()));
    }
    let mobile = dir.join("nine-order.bin").is_file();
    // Process the raw suffix in an actual session. A click on the
    // alternative must not commit prematurely or consume a later initial.
    let choose = |s: &mut Session, head: &str, cut: usize| {
        let at = s
            .choices
            .iter()
            .take(200)
            .position(|c| c.text == head && c.consumed == cut)
            .unwrap_or_else(|| panic!("{}: missing {head}/{cut}", s.preedit()));
        for _ in 0..at / s.page_size() {
            assert!(s.key(key::PAGE_DOWN, 0));
        }
        let old = s.revision;
        assert!(s.choose(old, at % s.page_size()));
        assert!(!s.choose(old, 0));
    };
    let check_cut = |keys: &str, head: &str, cut: usize, next: &str, next_cut: usize| {
        let mut s = Session::new(r.clone(), mobile, mobile);
        if keys.as_bytes()[0].is_ascii_digit() {
            assert!(s.key(key::SET_T9, 0));
        }
        type_text(&mut s, keys);
        choose(&mut s, head, cut);
        assert!(s.commit.is_empty());
        assert_eq!(s.preedit(), format!("{head}{}", &keys[cut..]));
        assert!(
            s.page()
                .iter()
                .any(|c| c.text == next && c.consumed == next_cut),
            "{keys}: missing continuation {next}/{next_cut}"
        );
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), keys);
    };
    if r.exact.is_some() {
        // A repaired reading can differ from a character's most common
        // sound (地 = di / de). Preserve literal words and trailing initials.
        for (raw, target) in [
            ("ddifang", "地方"),
            ("disgang", "地上"),
            ("qihuaan", "企划案"),
            ("nihaom", "你好吗"),
            ("banjdxx", "半监督学习"),
            ("jixgmzhz", "急性冠脉综合征"),
            ("yonghgs", "用户故事"),
            ("tongjzq", "统计周期"),
        ] {
            let row = r.query(raw, "", false, width);
            assert_eq!(row[0].text, target, "{raw}");
            assert_eq!(row[0].consumed, raw.len());
        }
        // Keep the prefix even if it is already part of the leading
        // sentence. Selecting it must leave the original keys editable.
        check_cut("juyixibaoxianmo", "聚乙烯", 6, "保鲜膜", 9);
        check_cut("ningmengsuannayongwanle", "柠檬酸钠", 14, "用完了", 9);
        check_cut("yibudiaoyongshibai", "异步调用", 12, "失败", 6);
    }
    check_cut("xian", "汐", 2, "安", 2);
    check_cut("shxin", "是", 1, "核心", 4);
    check_cut("konghyinyue", "箜", 4, "篌", 1);
    // In a run of initials m + a and the syllable ma may yield the same
    // character. The first cut must remain selectable, with a visible
    // distinction whenever both alternatives are present.
    let row = r.query("masxfhhzl", "", false, width);
    for end in [1, 2] {
        assert!(row
            .iter()
            .any(|c| c.text == "码" && c.consumed == end && c.is_opening("masxfhhzl")));
    }
    if mobile {
        check_cut("542", "就", 1, "很", 1);
        check_cut("54437944492", "箜", 1, "篌", 1);
    }
    for (keys, word, cut) in [
        ("xiandagedianhua", "汐", 2),
        ("zming", "罪名", 5),
        ("khyinyue", "箜篌", 2),
    ] {
        assert!(
            r.query(keys, "", false, width)
                .iter()
                .take(200)
                .any(|c| c.text == word && c.consumed == cut),
            "missing {word}/{cut} for {keys}"
        );
    }
    let mut mixed = Session::new(r.clone(), mobile, mobile);
    type_text(&mut mixed, "zychuliqi");
    assert_eq!(mixed.page()[0].text, "中央处理器");
    assert_eq!(mixed.page()[0].consumed, 9);
    mixed.reset();
    type_text(&mut mixed, "jutizuofs");
    assert!(mixed
        .page()
        .iter()
        .any(|c| c.text == "具体做法是" && c.consumed == 9));
    if !mobile && r.has_word_model() && r.exact.is_some() {
        // The literal 美国在线 creates several new segmentations. Keep
        // both 于 and 与 in the first page of this long mixed spelling.
        let keys = "ymguozaixiandkehshubxiangshangx";
        let row = r.query(keys, "", false, width);
        for word in ["与美国在线的客户数不相上下", "于美国在线的客户数不相上下"]
        {
            assert!(
                row.iter()
                    .take(9)
                    .any(|c| c.text == word && c.consumed == keys.len()),
                "{word}"
            );
        }
    }
    if !mobile {
        for (code, word) in [
            ("jutizuofs", "具体做法是"),
            ("woyiweijgleaq", "我以为嫁给了爱情"),
        ] {
            let row = r.query(code, "", false, width);
            assert_eq!(
                (&*row[0].text, row[0].consumed),
                (word, code.len()),
                "{code}"
            );
        }
    }
    if r.exact.is_some() {
        // Promote otherwise unreachable pairs without sacrificing the
        // opening of an attested word missing from the short trie.
        for (keys, word, count) in [
            ("zd", "账单", 2),
            ("xz", "巷子", 2),
            ("hp", "混", 1),
            ("zx", "证", 1),
        ] {
            let row = r.query(keys, "", false, width);
            assert!(
                row.iter()
                    .take(200)
                    .any(|c| c.text == word && c.consumed == count),
                "missing {word}/{count} on {keys}"
            );
        }
    }
    if r.has_word_model() {
        let mut s = Session::new(r.clone(), mobile, mobile);
        if let Some(table) = r.exact.as_ref() {
            // Conversational and technical readings of the same keys
            // stay adjacent. Check the actual selection, not just the text.
            for (keys, reply, term) in [
                ("jghx", "价格还行", "结构化学"),
                ("fstj", "放三天假", "发散透镜"),
                ("dcdya", "多才多艺啊", "电池电压"),
            ] {
                for (index, word) in [reply, term].into_iter().enumerate() {
                    let mut one = Session::new(r.clone(), mobile, mobile);
                    type_text(&mut one, keys);
                    assert_eq!(one.choices[index].text, word, "{keys}");
                    assert_eq!(one.choices[index].consumed, keys.len());
                    assert!(one.choose(one.revision, index));
                    assert_eq!(one.commit, word);
                }
            }
            if r.fields.is_some() {
                for (keys, term) in [
                    ("yhlc", "用户旅程"),
                    ("yxps", "原型评审"),
                    ("swgl", "事务隔离"),
                ] {
                    let mut one = Session::new(r.clone(), mobile, mobile);
                    type_text(&mut one, keys);
                    assert!(
                        one.choices
                            .iter()
                            .take(5)
                            .any(|c| c.text == term && c.consumed == keys.len()),
                        "{term}"
                    );
                    choose(&mut one, term, keys.len());
                    assert_eq!(one.commit, term);
                }
            }
            // Preserve both readings of a short code, including after
            // decoration by the desktop punctuation and emoji lists.
            for (keys, word, page) in [
                ("jie", "节", 9),
                ("jie", "饥饿", if mobile { 9 } else { 18 }),
                ("shu", "束", 18),
            ] {
                let mut one = Session::new(r.clone(), mobile, mobile);
                type_text(&mut one, keys);
                assert!(
                    one.choices
                        .iter()
                        .take(page)
                        .any(|c| c.text == word && c.hint.is_empty()),
                    "{keys} {word}"
                );
                choose(&mut one, word, keys.len());
                assert_eq!(one.commit, word);
            }
            // A frequent tap-only completion should coexist with a
            // rarer two-syllable reading in the first two pages.
            for (keys, completion, split) in [("jian", "简单", "吉安"), ("yuan", "原因", "预案")]
            {
                let mut one = Session::new(r.clone(), mobile, mobile);
                type_text(&mut one, keys);
                assert!(one.choices.iter().take(9).any(|c| {
                    c.text == completion && !c.hint.is_empty() && c.consumed == keys.len()
                }));
                assert!(one
                    .choices
                    .iter()
                    .take(18)
                    .any(|c| { c.text == split && c.hint.is_empty() && c.consumed == keys.len() }));
                choose(&mut one, completion, keys.len());
                assert_eq!(one.commit, completion);
            }
            // Two plausible words can produce a nonsensical combination.
            // Keep familiar phrases when a technical homophone also fits.
            for (keys, word) in [
                ("wutangkafei", "无糖咖啡"),
                ("kangyanghuachengfen", "抗氧化成分"),
                ("anjisuanhanliang", "氨基酸含量"),
                ("yufangaizibing", "预防艾滋病"),
                ("mianyiyinzi", "免疫因子"),
                ("zhibeibianhua", "植被变化"),
                ("shiyanfanshi", "实验范式"),
                ("sulianmoshi", "苏联模式"),
                ("goujianliushuixian", "构建流水线"),
                ("bufapeijian", "补发配件"),
            ] {
                let mut one = Session::new(r.clone(), mobile, mobile);
                type_text(&mut one, keys);
                assert_eq!(one.choices[0].text, word, "{keys}");
                choose(&mut one, word, keys.len());
                assert_eq!(one.commit, word);
            }
            for (keys, alternate) in [
                ("kangyanghuachengfen", "抗氧化成份"),
                ("yufangaizibing", "预防爱滋病"),
            ] {
                let mut one = Session::new(r.clone(), mobile, mobile);
                type_text(&mut one, keys);
                assert!(one
                    .choices
                    .iter()
                    .take(9)
                    .any(|c| c.text == alternate && c.consumed == keys.len()));
                choose(&mut one, alternate, keys.len());
                assert_eq!(one.commit, alternate);
            }
            let mut chat = Session::new(r.clone(), mobile, mobile);
            type_text(&mut chat, "nishangjixiao");
            assert!(chat.choices.iter().take(9).any(|c| c.text == "你上技校"));
            choose(&mut chat, "你上技校", 13);
            assert_eq!(chat.commit, "你上技校");
            assert!(table.picked_terms("", "sls", false).is_empty());
            assert!(table.picked_terms("水", "sl!", false).is_empty());
            assert!(table
                .picked_terms("水", "sls", false)
                .iter()
                .any(|h| h.text == "水铝石"));
            assert!(table
                .picked_terms("谁", "sls", false)
                .iter()
                .all(|h| h.text.starts_with('谁')));
            if mobile {
                assert!(table
                    .picked_terms("天", "89", true)
                    .iter()
                    .any(|h| h.text == "天线"));
                assert!(table.picked_terms("天", "80", true).is_empty());
                let mut nine = Session::new(r.clone(), true, true);
                assert!(nine.key(key::SET_T9, 0));
                for (keys, word) in [
                    ("926", "玩"),
                    ("5464", "另"),
                    ("5464", "厘米"),
                    ("94826", "主播"),
                    // Abbreviations with two full syllables on the same keys.
                    ("5348", "客户"),
                    ("5348", "劳动合同"),
                    ("9332", "微分方程"),
                    ("9332", "无法反驳"),
                    ("2353", "不定积分"),
                    ("9674", "我没去过"),
                    ("6222", "你吃不吃"),
                    // Keep a complete spoken reading between speculative
                    // compounds without crowding out established terms.
                    ("6474494862", "你是猪吗"),
                    ("5853225426", "绿了芭蕉"),
                    ("548342694862", "酒店住吗"),
                    ("2269426326", "保险单"),
                    ("92645863683664", "网络抖动"),
                    ("92645863683664", "网络不动"),
                ] {
                    type_text(&mut nine, keys);
                    assert!(
                        nine.choices
                            .iter()
                            .take(9)
                            .any(|c| c.text == word && c.hint.is_empty()),
                        "{keys} {word}"
                    );
                    choose(&mut nine, word, keys.len());
                    assert_eq!(nine.commit, word);
                    nine.reset();
                }
                // Exact domain readings beat unsupported assemblies, not
                // ordinary words or conversational readings of the same digits.
                for (keys, word) in [
                    ("646454267426438", "凝胶强度"),
                    ("9442342426482", "植被变化"),
                    ("248636434269426", "储能电站"),
                    ("52454265426926", "来料检验"),
                    ("2426226748", "超参数"),
                    ("2269426326", "报销单"),
                    ("284267484", "不敢说"),
                ] {
                    type_text(&mut nine, keys);
                    assert_eq!(nine.choices[0].text, word, "{keys}");
                    choose(&mut nine, word, keys.len());
                    assert_eq!(nine.commit, word);
                    nine.reset();
                }
                // A distant T9 reading of both halves must not jump
                // ahead of 清单加上 even when its domain score is high.
                type_text(&mut nine, "746432654274264");
                assert!(nine.choices.iter().take(3).any(|c| c.text == "清单加上"));
                choose(&mut nine, "清单加上", 15);
                assert_eq!(nine.commit, "清单加上");
                nine.reset();
                type_text(&mut nine, "96932");
                assert!(nine
                    .choices
                    .iter()
                    .take(9)
                    .any(|c| c.text == "我" && c.consumed == 2 && c.hint.is_empty()));
                assert!(nine.choices.iter().take(180).any(|c| {
                    c.text == "我" && c.consumed == 1 && c.hint == "9'" && c.is_opening("96932")
                }));
                choose(&mut nine, "我", 1);
                assert_eq!(nine.preedit(), "我6932");
                assert!(nine.key(key::BACKSPACE, 0));
                assert_eq!(nine.preedit(), "96932");
                choose(&mut nine, "我", 2);
                assert_eq!(nine.preedit(), "我932");
                nine.reset();
                // The four-character opening 聚乙烯醇 (5992) shares its
                // last digit with 保. Picking the shorter indexed noun must
                // leave all three digits of 保鲜膜 available.
                assert!(table.indexed_opening("599", "聚乙烯"));
                type_text(&mut nine, "599296");
                choose(&mut nine, "聚乙烯", 3);
                assert_eq!(nine.preedit(), "聚乙烯296");
                assert!(nine.key(key::BACKSPACE, 0));
                assert_eq!(nine.preedit(), "599296");
                choose(&mut nine, "聚乙烯", 3);
                choose(&mut nine, "保鲜膜", 3);
                assert_eq!(nine.commit, "聚乙烯保鲜膜");
                nine.reset();
                type_text(&mut nine, "8995");
                choose(&mut nine, "天", 1);
                choose(&mut nine, "线", 1);
                assert_eq!(nine.preedit(), "天线95");
                assert!(nine
                    .choices
                    .iter()
                    .take(18)
                    .any(|c| c.text == "阵列" && c.consumed == 2));
                assert!(nine.key(key::BACKSPACE, 0));
                assert_eq!(nine.preedit(), "天995");
                choose(&mut nine, "线", 1);
                choose(&mut nine, "阵列", 2);
                assert_eq!(nine.commit, "天线阵列");
                if let Some(fields) = r.fields.as_ref() {
                    for (code, term) in [("96534", "智能快递柜"), ("96522", "项目里程碑")]
                    {
                        assert!(fields
                            .field_initials(&r.trie, code, true)
                            .iter()
                            .any(|(_, w)| *w == term));
                        nine.reset();
                        type_text(&mut nine, code);
                        assert!(nine
                            .choices
                            .iter()
                            .take(18)
                            .any(|c| c.text == term && c.consumed == 5 && c.hint.is_empty()));
                        choose(&mut nine, term, 5);
                        assert_eq!(nine.commit, term);
                    }
                    for code in ["9", "7777", "96034", "96'34", "96534x"] {
                        assert!(fields.field_initials(&r.trie, code, true).is_empty());
                    }
                    assert!(fields
                        .field_initials(&r.trie, "96535", true)
                        .iter()
                        .all(|(_, w)| *w != "智能快递柜"));
                    nine.reset();
                    nine.set_privacy(Privacy::Private);
                    type_text(&mut nine, "96534");
                    assert!(nine.choices.iter().all(|c| c.text != "智能快递柜"));
                    nine.reset();
                    nine.set_privacy(Privacy::Normal);
                    type_text(&mut nine, "3595");
                    assert!(nine
                        .choices
                        .iter()
                        .take(180)
                        .any(|c| c.text == "都记下了" && c.consumed == 4));
                    let mut hits = Vec::new();
                    fields.picked_terms(&r.trie, "需求", "97", "77", true, &mut hits);
                    assert!(hits.iter().any(|(_, text)| text == "评审"));
                    hits.clear();
                    fields.picked_terms(&r.trie, "需求", "87", "77", true, &mut hits);
                    fields.picked_terms(&r.trie, "需求", "97", "78", true, &mut hits);
                    fields.picked_terms(&r.trie, "需求", "xq", "pp", false, &mut hits);
                    assert!(hits.iter().all(|(_, text)| text != "评审"));
                    fields.picked_terms(&r.trie, "需求", "xq", "ps", false, &mut hits);
                    assert!(hits.iter().any(|(_, text)| text == "评审"));
                    nine.reset();
                    type_text(&mut nine, "9777");
                    choose(&mut nine, "需", 1);
                    choose(&mut nine, "求", 1);
                    assert_eq!(nine.preedit(), "需求77");
                    assert!(nine
                        .choices
                        .iter()
                        .take(18)
                        .any(|c| c.text == "评审" && c.consumed == 2));
                    assert!(nine.key(key::BACKSPACE, 0));
                    assert_eq!(nine.preedit(), "需777");
                    choose(&mut nine, "求", 1);
                    choose(&mut nine, "评审", 2);
                    assert_eq!(nine.commit, "需求评审");
                    nine.reset();
                    type_text(&mut nine, "993");
                    assert!(nine
                        .choices
                        .iter()
                        .take(200)
                        .any(|c| c.text == "装" && c.consumed == 1));
                    choose(&mut nine, "装", 1);
                    choose(&mut nine, "箱单", 2);
                    assert_eq!(nine.commit, "装箱单");
                }
                for (keys, word) in [("752", "数据表"), ("5739", "机器翻译")] {
                    nine.reset();
                    type_text(&mut nine, keys);
                    choose(&mut nine, word, keys.len());
                    assert_eq!(nine.commit, word);
                }
            }

            type_text(&mut s, "nibsls");
            choose(&mut s, "拟", 2);
            choose(&mut s, "薄", 1);
            choose(&mut s, "水", 1);
            assert_eq!(s.preedit(), "拟薄水ls");
            assert!(s
                .choices
                .iter()
                .take(18)
                .any(|c| c.text == "铝石" && c.consumed == 2));
            choose(&mut s, "铝石", 2);
            assert_eq!(s.commit, "拟薄水铝石");
            s.reset();
        }
        type_text(&mut s, "nzy");
        choose(&mut s, "内", 1);
        choose(&mut s, "诸", 1);
        assert_eq!(s.preedit(), "内诸y");

        s.reset();
        type_text(&mut s, "wops");
        choose(&mut s, "我", 2);
        choose(&mut s, "怕", 1);
        assert_eq!(s.preedit(), "我怕s");
        assert!(s.key(key::BACKSPACE, 0));
        assert_eq!(s.preedit(), "我ps");
        choose(&mut s, "怕", 2);
        assert_eq!(s.commit, "我怕");
    }
    // A slip after a manual pick can be read as a bare initial or as
    // the intended full syllable. Both choices have different remainders.
    for (prefix, input, word, cut) in [
        ("单糖", "leowuzhi", "类", 3),
        ("水发海参", "drgexiangzhigoucanshujian", "的", 2),
    ] {
        let (row, _) = r.decode(
            input,
            prefix,
            decode::Keyboard::Desktop,
            width,
            &mut decode::Predictions::new(&r, prefix),
            decode::Source::Partial {
                suffix: None,
                digits: None,
                selected: prefix,
                spelled_prefix: true,
            },
        );
        for end in [1, cut] {
            assert!(
                row.iter()
                    .take(200)
                    .any(|c| c.text == word && c.consumed == end && c.is_opening(input)),
                "missing {word}/{end} after {prefix}"
            );
        }
    }
    let row = r.query("woimngtianshangban", "", false, width);
    assert!(row
        .iter()
        .take(9)
        .any(|c| c.text == "我明" && c.consumed == 6));
    // A prefix cannot take the l from liang, stranding iang. Conversely,
    // a real transposition xi -> ix must still work across a selection.
    let bridge = r.query("zuheliangqiao", "", false, width);
    assert!(bridge.iter().any(|c| c.text == "组合" && c.consumed == 4));
    assert!(!bridge.iter().any(|c| c.consumed == 5));
    // Keep shui together when the main path can also start with s + hui.
    // Without the literal alternative a perfectly valid pick can leave
    // hui before the following syllable. Undo must restore all keys.
    let mut digraph = Session::new(r.clone(), false, false);
    type_text(&mut digraph, "qiciweishuihuibi");
    for (text, consumed) in [("其次为", 7), ("水", 4)] {
        let idx = digraph
            .page()
            .iter()
            .position(|c| c.text == text && c.consumed == consumed)
            .unwrap_or_else(|| panic!("missing {text}/{consumed} for {}", digraph.preedit()));
        assert!(digraph.choose(digraph.revision, idx));
    }
    assert_eq!(digraph.preedit(), "其次为水huibi");
    assert!(digraph.key(key::BACKSPACE, 0));
    assert_eq!(digraph.preedit(), "其次为shuihuibi");
    for (keys, head, length) in [
        ("shuiziyuanchengzainengli", "水", 4),
        ("zhuananxiaozu", "专", 5),
    ] {
        let list = r.query(keys, "", false, width);
        assert!(
            list.iter()
                .take(9)
                .any(|c| c.text == head && c.consumed == length),
            "{keys}"
        );
        assert!(
            list.iter().all(|c| c.text != head || c.consumed == length),
            "{keys}"
        );
    }
    // With an explicit separator the initial is intentional.
    let explicit = r.query("s'hui", "", false, width);
    assert!(explicit.iter().any(|c| c.text == "社会" && c.consumed == 5));
    assert!(explicit.iter().any(|c| c.text == "是" && c.consumed == 2));
    // The simultaneous spelling and sentence repairs must agree about
    // word boundaries and leave a clean spelling untouched.
    for (code, goal) in [
        ("shemne", "什么"),
        ("shemneyang", "什么样"),
        ("gajnue", "感觉"),
        ("chluai", "出来"),
        ("shenme", "什么"),
        ("shemen", "射门"),
        ("dianziyojuian", "电子邮件"),
        // An arbitrary prefix plus a word is weaker than a real compound.
        ("bangeyuejiiu", "半个月就"),
        ("chuanyanwweifu", "穿燕尾服"),
    ] {
        let list = r.query(code, "", false, width);
        assert_eq!(
            (list[0].text.as_str(), list[0].consumed),
            (goal, code.len()),
            "{code}"
        );
        assert_eq!(list.iter().filter(|c| c.text == goal).count(), 1);
    }
    let mut mail = Session::new(r.clone(), width == 6, width == 6);
    type_text(&mut mail, "dianziyojuian");
    let first = mail
        .page()
        .iter()
        .position(|c| c.text == "电子" && c.consumed == 6)
        .unwrap();
    assert!(mail.choose(mail.revision, first));
    assert_eq!(mail.preedit(), "电子yojuian");
    assert_eq!(mail.page()[0].text, "邮件");
    assert!(mail.choose(mail.revision, 0));
    assert_eq!(mail.commit, "电子邮件");
    let swapped = r.query("woixan", "", false, width);
    assert!(swapped.iter().any(|c| c.text == "我" && c.consumed == 2));
    assert!(r
        .query("ixan", "", false, width)
        .iter()
        .any(|c| c.text == "先" && c.consumed == 4));
    for code in ["gi", "fi", "ki", "bv"] {
        assert!(
            r.query(code, "", false, width)
                .iter()
                .all(|c| c.consumed == 2),
            "{code}"
        );
    }
    for (alias, standard) in [
        ("jvli", "juli"),
        ("qv", "qu"),
        ("xvyao", "xuyao"),
        ("yv", "yu"),
        ("jve", "jue"),
        ("jvan", "juan"),
        ("jvn", "jun"),
        ("niqvnalvyou", "niqunalvyou"),
    ] {
        let a = r.query(alias, "", false, width);
        let b = r.query(standard, "", false, width);
        assert_eq!(
            (&a[0].text, a[0].consumed),
            (&b[0].text, standard.len()),
            "{alias}"
        );
    }
    for code in ["huafc", "hfc"] {
        let mut partial = Session::new(r.clone(), false, false);
        type_text(&mut partial, code);
        assert!(partial.choices.iter().take(36).any(|c| c.text == "化粪池"));
        let select_head = |s: &mut Session| {
            let position = s
                .choices
                .iter()
                .position(|c| c.text == "化" && c.consumed == code.len() - 2)
                .unwrap();
            for _ in 0..position / s.page_size() {
                assert!(s.key(key::PAGE_DOWN, 0));
            }
            assert!(s.choose(s.revision, position % s.page_size()));
            assert_eq!(s.preedit(), "化fc");
        };
        select_head(&mut partial);
        let p = partial
            .page()
            .iter()
            .position(|c| c.text == "粪池" && c.consumed == 2)
            .unwrap();
        assert_eq!(
            partial.choices.iter().filter(|c| c.text == "粪池").count(),
            1
        );
        let old = partial.revision;
        assert!(partial.key(key::BACKSPACE, 0));
        assert_eq!(partial.preedit(), code);
        assert!(!partial.choose(old, p));
        select_head(&mut partial);
        type_text(&mut partial, "a");
        assert_eq!(partial.preedit(), "化fca");
        assert!(!partial
            .choices
            .iter()
            .any(|c| c.text == "粪池" && c.consumed == 3));
        partial.reset();
        type_text(&mut partial, code);
        select_head(&mut partial);
        assert!(partial.choose(partial.revision, p));
        assert_eq!(partial.commit, "化粪池");
    }
    let mut alias = Session::new(r.clone(), false, false);
    type_text(&mut alias, "niqv");
    let first = alias
        .page()
        .iter()
        .position(|c| c.text == "你" && c.consumed == 2)
        .unwrap();
    assert!(alias.choose(alias.revision, first));
    assert_eq!(alias.preedit(), "你qv");
    assert_eq!(alias.page()[0].text, "去");
    assert!(alias.key(key::BACKSPACE, 0));
    assert_eq!(alias.preedit(), "niqv");
    assert!(alias.key(key::RETURN, 0));
    assert_eq!(alias.commit, "niqv");
    if dir.join("fields-zh.bin").is_file() {
        assert_eq!(
            r.query("sjk", "请先备份服务器上的", false, width)[0].text,
            "数据库"
        );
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
                ("zhengxing", "整形", "证型"),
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
        for (code, word) in [
            ("gongbaojiding", "宫保鸡丁"),
            ("yddy", "移动电源"),
            ("kfpm", "开发票吗"),
        ] {
            let top = &r.query(code, "", false, width)[0];
            assert_eq!((&*top.text, top.consumed), (word, code.len()), "{code}");
            assert!(top.hint.is_empty());
        }
        for (code, word) in [
            ("womenjiaman", "我们加满"),
            ("tadehuanjie", "它的环节"),
            ("gandongdaoye", "感动到耶"),
        ] {
            let row = r.query(code, "", false, width);
            assert!(
                row.iter()
                    .take(9)
                    .any(|c| c.text == word && c.consumed == code.len() && c.hint.is_empty()),
                "cold full spelling {word}"
            );
        }
        // A short code must not lose an existing industry term
        // when another dictionary suggests a homophone.
        for (code, word) in [("dtzt", "动态字体"), ("rzjs", "日志检索")] {
            assert!(
                r.query(code, "", false, width)
                    .iter()
                    .take(9)
                    .any(|c| c.text == word && c.consumed == code.len() && c.hint.is_empty()),
                "missing domain reading {code}"
            );
        }
        // A close repair belongs in the first five. The literal
        // homophone must remain directly selectable on the same page.
        for (code, correction, literal) in [
            ("cangyan", "餐馆", "苍颜"),
            ("shanke", "上课", "山科"),
            ("shesi", "设施", "射死"),
        ] {
            let row = r.query(code, "", false, width);
            for (word, depth) in [(correction, 5), (literal, 9)] {
                assert!(
                    row.iter()
                        .take(depth)
                        .any(|c| c.text == word && c.consumed == code.len() && c.hint.is_empty()),
                    "missing repair or literal {code} / {word}"
                );
            }
        }
        // Two terms can both fit the preceding text. Keep a second
        // technical interpretation available without changing the lead.
        let ordinary = r.query("dds", "", false, width);
        let contextual = r.query("dds", "电磁感应现象与感应", false, width);
        assert!(contextual
            .iter()
            .take(9)
            .any(|c| c.text == "电动势" && c.consumed == 3 && c.hint.is_empty()));
        let again = r.query("dds", "", false, width);
        assert!(ordinary
            .iter()
            .map(|c| (&c.text, c.consumed))
            .eq(again.iter().map(|c| (&c.text, c.consumed))));
        for (input, expected) in [
            ("weiguanzuzhi", "微观组织"),
            ("shenglitiaojian", "胜利条件"),
        ] {
            let first = &r.query(input, "", false, width)[0];
            assert_eq!((&*first.text, first.consumed), (expected, input.len()));
        }
        // The same two-letter initial bucket also has unrelated readings.
        // A partial final must still consume exactly the typed keys.
        for (code, primary, alternative) in [
            ("guip", "鬼片", "硅片"),
            ("hunp", "魂魄", "混拼"),
            ("daik", "贷款", "带宽"),
            ("kuc", "哭出", "裤长"),
            ("ann", "按钮", "按钮"),
        ] {
            let row = r.query(code, "", false, width);
            assert_eq!(row[0].text, primary, "{code}");
            assert!(
                row.iter().take(9).any(|c| c.text == alternative
                    && c.consumed == code.len()
                    && c.hint.is_empty()),
                "{code} {alternative}"
            );
            assert_eq!(row.iter().filter(|c| c.text == alternative).count(), 1);
        }
        // A vowel may either begin a syllable or extend a preceding
        // initial. Keep both readings selectable without losing the lead.
        for (code, primary, alternative) in [
            ("tsejz", "特色建筑", "碳酸二甲酯"),
            ("tansejz", "碳酸二甲酯", "碳酸二甲酯"),
            ("huanccl", "缓存策略", "缓存策略"),
            ("lengqd", "冷启动", "冷启动"),
            ("medf", "马尔代夫", "马尔代夫"),
            ("xtxel", "先天性耳聋", "先天性耳聋"),
            ("szyda", "是这样的啊", "三重一大"),
        ] {
            let row = r.query(code, "", false, width);
            assert_eq!(row[0].text, primary, "{code}");
            assert!(row
                .iter()
                .take(9)
                .any(|c| c.text == alternative && c.consumed == code.len() && c.hint.is_empty()));
        }
        let crowded = r.query("zhengxing", "", false, width);
        for (word, end) in [("整性", 9), ("正", 5)] {
            assert!(crowded
                .iter()
                .take(18)
                .any(|c| c.text == word && c.consumed == end));
        }
        // Keep a common correction as well as colliding field terms.
        for (code, words) in [
            ("gesn", ["个案", "铬酸钠"]),
            ("tiaoys", ["调音师", "调饮师"]),
            ("jzzt", ["就在昨天", "加载状态"]),
            ("pengp", ["棚拍", "澎湃"]),
        ] {
            let row = r.query(code, "", false, width);
            for word in words {
                assert!(
                    row.iter()
                        .take(9)
                        .any(|c| c.text == word && c.consumed == code.len() && c.hint.is_empty()),
                    "{code}: {word}"
                );
            }
        }
        // A word missed by the lexical beam can resolve an embedded
        // technical expression, but must still consume the whole code.
        let full = "fuhekongzhihedongtaikongzhi";
        for (code, nine) in [(full.to_owned(), false), (data::t9(full), true)] {
            let row = r.query(&code, "", nine, width);
            assert_eq!(row[0].text, "复合控制和动态控制", "{code}");
            assert_eq!(row[0].consumed, code.len());
            assert!(row[0].hint.is_empty());
        }
        // A long homophone can combine two related terms. Preserve an
        // attested reading and the boundary of a common function word.
        for (full, target) in [
            ("weiliangliangrefa", "微量量热法"),
            ("bilizaibaoxian", "比例再保险"),
            ("yizhongweishengwu", "一种微生物"),
        ] {
            for (code, nine) in [(full.to_owned(), false), (data::t9(full), true)] {
                let row = r.query(&code, "", nine, width);
                assert_eq!(row[0].text, target, "{code}");
                assert_eq!(row[0].consumed, code.len());
                assert!(row[0].hint.is_empty());
            }
        }
        assert_eq!(
            r.query("weixireguocheng", "", false, width)[0].text,
            "为吸热过程"
        );
        // The clipped window must still leave the opening and the
        // literal two-syllable alternative selectable. Undo restores
        // both syllables and the complete, unscored tail.
        let keys = data::t9(
            "taoxundeshengyintingqilaiyoudiandichenwoxiangbatafangzaizheduanyinyuedekaitou",
        );
        assert!(keys.len() > decode::LIMIT);
        let mut long = Session::new(r.clone(), true, true);
        assert!(long.key(key::SET_T9, 0));
        type_text(&mut long, &keys);
        let prefix = long
            .choices
            .iter()
            .take(27)
            .position(|c| c.text == "陶埙" && c.consumed == 6 && c.hint.is_empty())
            .expect("alternative noun in a long full spelling");
        assert!(long
            .choices
            .iter()
            .take(90)
            .any(|c| c.text == "陶" && c.consumed == 3));
        let page = long.page().len();
        for _ in 0..prefix / page {
            assert!(long.key(key::PAGE_DOWN, 0));
        }
        assert!(long.choose(long.revision, prefix % page));
        assert_eq!(long.preedit(), format!("陶埙{}", &keys[6..]));
        assert!(long.key(key::BACKSPACE, 0));
        assert_eq!(long.preedit(), keys);
        // The initial syllables form a genuine word even if none of
        // the highest scoring sentences use that segmentation.
        let mut s = Session::new(r.clone(), false, false);
        type_text(&mut s, "kaochuangzuowei");
        let cut = s
            .page()
            .iter()
            .position(|c| c.text == "靠窗" && c.consumed == 9)
            .expect("missing intact prefix");
        assert!(s.choose(s.revision, cut));
        assert_eq!(s.preedit(), "靠窗zuowei");
        let end = s
            .page()
            .iter()
            .position(|c| c.text == "座位" && c.consumed == 6)
            .unwrap();
        assert!(s.choose(s.revision, end));
        assert_eq!(s.commit, "靠窗座位");
        assert_eq!(
            r.query("wozaizhelizsidengyihui", "", false, width)[0].text,
            "我在这里再等一会",
        );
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
        for (digits, word) in [
            ("4664226543464", "宫保鸡丁"),
            ("8243364585464", "台风路径"),
            ("33628744948664", "分布式系统"),
            ("9464264426494264", "银行行长"),
            ("94645424269466453", "行李超重了"),
            ("4849488424432694298", "会议推迟到下午"),
            ("326542944684349632433426482", "到家以后给我打个电话"),
        ] {
            let first = &r.query(digits, "", true, width)[0];
            assert_eq!(
                (&*first.text, first.consumed),
                (word, digits.len()),
                "{digits}"
            );
        }
        if dir.join("nine-phrases.bin").is_file() && dir.join("nine-short.bin").is_file() {
            let term = r.query("4734", "蒸馏法是利用海水进行盐分分离的一种", true, width);
            assert!(term
                .iter()
                .take(9)
                .any(|c| c.text == "海水淡化" && c.consumed == 4));
            for (context, digits, term) in [
                ("温病的辨证方法包括卫气营血辨证和", "7529", "三焦辨证"),
                ("核桃加工工艺采用冷压榨法提取", "489", "核桃油"),
                ("地球磁层的变化和行星际空间的", "893", "太阳风"),
            ] {
                let plain = r.query(digits, "", true, width);
                let row = r.query(digits, context, true, width);
                assert!(
                    row.iter()
                        .take(9)
                        .any(|c| c.text == term && c.consumed == digits.len() && c.hint.is_empty()),
                    "{term}"
                );
                let after = r.query(digits, "", true, width);
                assert_eq!(plain.len(), after.len());
                for (a, b) in plain.iter().zip(after) {
                    assert_eq!(
                        (&a.text, a.consumed, &a.hint),
                        (&b.text, b.consumed, &b.hint)
                    );
                }
            }
            assert_eq!(r.query("3275", "", true, width)[0].text, "多长时间");
            for (digits, term) in [("252", "触控板"), ("2422", "采购成本")] {
                let row = r.query(digits, "", true, width);
                assert!(
                    row.iter().take(180).skip(18).any(|c| {
                        c.text == term && c.consumed == digits.len() && c.hint.is_empty()
                    }),
                    "late initialism {term}"
                );
            }
            assert!(r
                .query("2264", "", true, width)
                .iter()
                .take(36)
                .any(|c| { c.text == "八米" && c.consumed == 4 && c.hint.is_empty() }));
            for (digits, word, limit) in [
                ("94926", "一碗", 9),
                ("94944", "一支", 9),
                ("42698", "汉语", 9),
                ("945426", "一间", 18),
                ("256", "不理你", 9),
                ("7373", "屈服强度", 9),
                ("32743", "分布式光伏", 9),
                ("92273", "我吃不胖的", 9),
                ("66963", "你们住哪儿", 9),
                ("6252", "麻辣", 9),
                ("6252", "目标检测", 18),
                ("2298", "八月", 9),
                ("2298", "背包问题", 18),
                ("74478", "食谱", 9),
                ("54894", "留意", 9),
                ("92638468736", "造福后人", 18),
                ("9426424949486", "小孩一桌", 18),
                ("45685373", "感觉你挺接地气的", 9),
                ("349795936", "蛋糕也是自己做的吗", 1),
                ("98762576", "我突然明白了什么", 1),
                ("6694776432", "你们这个是什么活动吧", 9),
            ] {
                let row = r.query(digits, "", true, width);
                assert!(
                    row.iter().take(limit).any(|c| {
                        c.text == word && c.consumed == digits.len() && c.hint.is_empty()
                    }),
                    "complete choice {word} for {digits}"
                );
                assert_eq!(row.iter().filter(|c| c.text == word).count(), 1);
            }
            let pair = r.query("74478", "", true, width);
            assert_eq!(pair[0].text, "失去");
            assert!(pair[..9]
                .iter()
                .any(|c| c.text == "失去了" && !c.hint.is_empty()));
            let sentence = r.query("92638468736", "", true, width);
            assert!(sentence[..9]
                .iter()
                .any(|c| c.consumed < 11 && c.text.len() == 3));
            assert!(sentence[..9]
                .iter()
                .any(|c| c.consumed < 11 && c.text.len() > 3));
            let row = r.query("3752545", "", true, width);
            let mut found = row
                .iter()
                .enumerate()
                .filter(|(_, c)| c.text == "多试几次就好了");
            let (at, choice) = found.next().expect("attested clause fallback");
            assert!((5..9).contains(&at) && choice.hint.is_empty() && choice.consumed == 7);
            assert!(found.next().is_none());
            for (digits, word) in [
                ("62739", "买不起房子"),
                ("469675", "感冒最难受了"),
                ("696459", "你在哪个驾校"),
            ] {
                let row = r.query(digits, "", true, width);
                let mut found = row.iter().enumerate().filter(|(_, c)| c.text == word);
                let (at, choice) = found.next().expect("short clause fallback");
                assert!(
                    (5..9).contains(&at)
                        && choice.hint.is_empty()
                        && choice.consumed == digits.len()
                );
                assert!(found.next().is_none());
            }
            for (digits, word) in [("536", "就服你"), ("962", "在哪啊"), ("5252", "来啊来啊")]
            {
                assert!(
                    r.query(digits, "", true, width)
                        .iter()
                        .take(9)
                        .any(|c| c.text == word && c.consumed == digits.len() && c.hint.is_empty()),
                    "short reply {digits}"
                );
            }
        }
        for (digits, word) in [("998", "武则天"), ("5954", "教育机构")] {
            let row = r.query(digits, "", true, width);
            assert!(
                row.iter()
                    .take(60)
                    .any(|c| c.text == word && c.consumed == digits.len() && c.hint.is_empty()),
                "{digits}"
            );
        }
        // Preserve the key after a single-initial pick, even if no
        // sentence was committed. Undo invalidates the old suffix page.
        let mut pending = Session::new(r.clone(), true, true);
        assert!(pending.key(key::SET_T9, 0));
        assert!(!r.trie.digit_cut("啊", "2"));
        assert!(!r.trie.digit_cut("我", "96"));
        assert!(r.trie.digit_cut("我", "9"));
        // The chosen prefix also starts a non-leading, aligned sentence.
        // Its suffix should still be available without replacing the head.
        let mut alternate = Session::new(r.clone(), true, true);
        assert!(alternate.key(key::SET_T9, 0));
        type_text(&mut alternate, "5594");
        assert!(alternate
            .choices
            .iter()
            .take(36)
            .any(|c| c.text == "看了一会"));
        let prefix = alternate
            .page()
            .iter()
            .position(|c| c.text == "看了" && c.consumed == 2)
            .unwrap();
        assert!(alternate.choose(alternate.revision, prefix));
        assert_eq!(alternate.preedit(), "看了94");
        let ending = alternate
            .page()
            .iter()
            .position(|c| c.text == "一会" && c.consumed == 2)
            .unwrap();
        let stale = alternate.revision;
        type_text(&mut alternate, "8");
        assert!(!alternate.choose(stale, ending));
        assert_eq!(alternate.preedit(), "看了948");
        assert!(!alternate
            .page()
            .iter()
            .any(|c| c.text == "一会" && c.consumed == 3));
        assert!(alternate.key(key::BACKSPACE, 0));
        // Undo restores the selected digits without removing later typing.
        assert_eq!(alternate.preedit(), "55948");
        assert!(alternate.key(key::BACKSPACE, 0));
        assert_eq!(alternate.preedit(), "5594");
        assert_eq!(alternate.page()[prefix].text, "看了");
        assert!(alternate.choose(alternate.revision, prefix));
        assert_eq!(alternate.preedit(), "看了94");
        let ending = alternate
            .page()
            .iter()
            .position(|c| c.text == "一会" && c.consumed == 2)
            .unwrap();
        assert!(alternate.choose(alternate.revision, ending));
        assert_eq!(alternate.commit, "看了一会");
        type_text(&mut pending, "96753");
        assert_eq!(pending.page()[0].text, "我马上就到");
        let i = pending
            .page()
            .iter()
            .position(|c| c.text == "我" && c.consumed == 1)
            .unwrap();
        assert!(pending.choose(pending.revision, i));
        assert_eq!(pending.preedit(), "我6753");
        let old = pending.revision;
        let i = pending
            .page()
            .iter()
            .position(|c| c.text == "马上" && c.consumed == 2)
            .unwrap();
        assert!(pending.key(key::BACKSPACE, 0));
        assert_eq!(pending.preedit(), "96753");
        assert!(!pending.choose(old, i));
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
            if dir.join("nine-short.bin").is_file() && r.exact.is_some() {
                for (digits, word, lead) in [
                    ("974", "早上好", true),
                    ("996", "谢谢你", true),
                    ("9246", "我不怪你", false),
                    ("2458", "不会聊天", false),
                    ("35974", "大家晚上好", true),
                    ("59396", "可以带我吗", true),
                    ("28735", "白天睡多了", false),
                    ("772998", "实时操作系统", true),
                ] {
                    let mut typing = Session::new(r.clone(), true, true);
                    assert!(typing.key(key::SET_T9, 0));
                    type_text(&mut typing, digits);
                    let at = typing
                        .page()
                        .iter()
                        .take(9)
                        .position(|c| {
                            c.text == word && c.consumed == digits.len() && c.hint.is_empty()
                        })
                        .unwrap_or_else(|| panic!("missing {digits}: {word}"));
                    if lead {
                        assert_eq!(at, 0, "{digits}");
                    }
                    assert!(typing.choose(typing.revision, at));
                    assert_eq!(typing.commit, word);
                    assert!(typing.preedit().is_empty());
                }
            }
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
        // Numeric full spellings can tie with partial paths. Keep
        // unfinished tails and known compounds when the evidence is weak.
        for (keys, reading) in [
            ("32694224784", "到一百岁"),
            ("88454262242", "推荐菜啊"),
            ("6294354643426", "哪些景点"),
            ("968726548", "有三里屯"),
            ("968742664267443", "有少年时代"),
            ("824224336", "钛白粉"),
            ("566494432", "控制阀"),
        ] {
            let mut typing = Session::new(r.clone(), true, true);
            assert!(typing.key(key::SET_T9, 0));
            type_text(&mut typing, keys);
            assert_eq!(typing.page()[0].text, reading, "{keys}");
            assert_eq!(typing.page()[0].consumed, keys.len());
            assert!(typing.choose(typing.revision, 0));
            assert_eq!(typing.commit, reading);
            assert!(typing.preedit().is_empty());
        }
        // A shorter cut can share page one with the leading phrase
        // without taking the place of a competing complete conversion.
        for (keys, reading) in [
            ("499735782", "和我一起锻炼身体吧"),
            ("96649454368486", "综艺节目火"),
            ("2482626624269464", "船舶耐波性"),
            ("49577", "工业机器人"),
            ("77798", "嵌入式系统"),
        ] {
            let mut keys_in = Session::new(r.clone(), true, true);
            assert!(keys_in.key(key::SET_T9, 0));
            type_text(&mut keys_in, keys);
            assert!(
                keys_in
                    .page()
                    .iter()
                    .any(|c| c.text == reading && c.consumed == keys.len() && c.hint.is_empty()),
                "{keys} {reading}"
            );
            choose(&mut keys_in, reading, keys.len());
            assert_eq!(keys_in.commit, reading);
        }
        for (keys, head, cut, used) in [
            ("4449795", "哈哈哈笑死我了", "哈哈", 2),
            ("24826742645374858", "穿上了秋裤", "穿上", 10),
        ] {
            let mut keys_in = Session::new(r.clone(), true, true);
            assert!(keys_in.key(key::SET_T9, 0));
            type_text(&mut keys_in, keys);
            assert_eq!(keys_in.page()[0].text, head);
            assert!(keys_in
                .page()
                .iter()
                .any(|c| c.text == cut && c.consumed == used && c.hint.is_empty()));
            choose(&mut keys_in, cut, used);
            assert_eq!(keys_in.preedit(), format!("{cut}{}", &keys[used..]));
            assert!(keys_in.key(key::BACKSPACE, 0));
            assert_eq!(keys_in.preedit(), keys);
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
        // A character outside the old sentence beam still conditions
        // the entire remaining code. Paging must not drop that evidence.
        if fs::read(dir.join("nine-order.bin")).is_ok_and(|orders| orders.starts_with(b"P9R3")) {
            s.reset();
            type_text(&mut s, "46767445");
            let pos = s
                .choices
                .iter()
                .position(|c| c.text == "嗨" && c.consumed == 1)
                .unwrap();
            for _ in 0..pos / s.page_size() {
                assert!(s.key(key::PAGE_DOWN, 0));
            }
            assert!(s.choose(s.revision, pos % s.page_size()));
            assert_eq!(s.preedit(), "嗨6767445");
            let tail = s
                .page()
                .iter()
                .position(|c| c.text == "你什么时候回来" && c.consumed == 7)
                .unwrap();
            let selected = s.revision;
            assert!(s.key(key::BACKSPACE, 0));
            assert_eq!(s.preedit(), "46767445");
            assert!(!s.choose(selected, tail));
            assert!(s.commit.is_empty());
        }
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
