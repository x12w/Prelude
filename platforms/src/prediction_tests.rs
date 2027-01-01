//! No release assets or live user directory required.
use super::*;
use crate::prelude_load_user;
use shurufa_engine::native::ffi::*;
use std::thread;
use std::{
    ffi::{CStr, CString},
    sync::atomic::{AtomicUsize, Ordering},
    time::{Duration, Instant},
};

struct Temp(PathBuf);
impl Temp {
    fn new() -> Self {
        static NEXT: AtomicUsize = AtomicUsize::new(0);
        let dir = std::env::temp_dir().join(format!(
            "prelude-predictions-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&dir).unwrap();
        Self(dir)
    }
    fn pack(c: char) -> Self {
        let dir = Self::new();
        let mut trie = b"PYP1".to_vec();
        trie.extend(2u32.to_le_bytes());
        trie.extend(2u32.to_le_bytes());
        trie.extend(b"ni");
        for (first, start) in [(1u32, 0u32), (2, 0), (2, 8)] {
            trie.extend(0u16.to_le_bytes());
            trie.extend(first.to_le_bytes());
            trie.extend(start.to_le_bytes());
        }
        trie.extend((-5f32).to_le_bytes());
        trie.push(3);
        trie.extend(c.to_string().as_bytes());
        fs::write(dir.0.join("pinyin.bin"), trie).unwrap();
        let mut model = b"WX01".to_vec();
        for _ in 0..3 {
            model.extend(1u32.to_be_bytes());
        }
        model.extend((c as u16).to_be_bytes());
        model.extend([16, 0, 1, 0, 0, 1, 16, 0, 1, 0, 0, 1, 16]);
        fs::write(dir.0.join("sentence.bin"), model).unwrap();
        fs::write(dir.0.join("links.tsv"), format!("*\t{c}\t2\n")).unwrap();
        fs::write(dir.0.join("wubi.tsv"), format!("wq\t{c}\t2\n")).unwrap();
        dir.index();
        dir
    }
    fn index(&self) {
        let mut index = String::new();
        for (name, _, _) in catalog() {
            if let Ok(bytes) = fs::read(self.0.join(name)) {
                index += &format!("{}  {name}\n", digest(&bytes));
            }
        }
        fs::write(self.0.join(INDEX), index).unwrap();
    }
    fn path(&self) -> CString {
        CString::new(self.0.to_str().unwrap()).unwrap()
    }
}
impl Drop for Temp {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[test]
fn failed_install_keeps_previous_marker_and_validated_files() {
    let user = Temp::new();
    assert_eq!(status(&user.0).unwrap(), BUNDLED);
    let first = Temp::pack('你');
    let current = install(&user.0, &first.0).unwrap();
    let root = user.0.join(DIRECTORY);
    let bad = Temp::pack('妮');
    fs::write(bad.0.join("sentence.bin"), b"WX01").unwrap();
    assert!(install(&user.0, &bad.0).is_err()); // digest mismatch
    bad.index();
    assert!(install(&user.0, &bad.0).is_err()); // valid digest, bad data
    let bad = Temp::pack('妮');
    fs::write(bad.0.join("dialogue-next.bin"), b"bad").unwrap();
    bad.index();
    assert!(install(&user.0, &bad.0).is_err());
    fs::write(bad.0.join(INDEX), format!("{}  ../history\n", current)).unwrap();
    assert!(install(&user.0, &bad.0).is_err());
    assert_eq!(status(&user.0).unwrap(), current);
    assert_eq!(verify(&root.join("a"), None).unwrap(), current);
    assert!(!root.join("b").exists());
    let next = Temp::pack('妮');
    fs::write(next.0.join("ignored.txt"), b"not a resource").unwrap();
    let latest = install(&user.0, &next.0).unwrap();
    assert_ne!(latest, current);
    assert_eq!(verify(&root.join("b"), None).unwrap(), latest);
    assert!(!root.join("b/ignored.txt").exists());
    assert!(!root.join("a").exists());
    assert_eq!(restore(&user.0).unwrap(), BUNDLED);
    assert!(!root.join("b").exists());
}

#[test]
fn learned_readings_follow_the_composing_sessions_dictionary() {
    use crate::personal::{self, Table};
    use shurufa_engine::native::{desktop::Ranking, Mode};
    use std::sync::Arc;
    let user = Temp::new();
    let row = format!("pinyin\tni\t你\t5\t{}\n", personal::now());
    fs::write(user.0.join(personal::HISTORY), &row).unwrap();
    let mut history = Table::read(&user.0, true).unwrap();
    let old = Resources::load(&Temp::pack('你').0).unwrap();
    let new = Resources::load(&Temp::pack('妮').0).unwrap();
    let mut learned = |data: &Arc<Resources>| {
        let input = Ranking {
            data,
            mode: Mode::Pinyin,
            raw: "n",
            context: "",
            remainder: false,
            append_only: false,
        };
        let mut out = Vec::new();
        history.predict(&input, 24, &mut out);
        out.iter().any(|c| c.text == "你")
    };
    assert!(learned(&old));
    assert!(!learned(&new));
    assert!(learned(&old)); // another session is finishing its previous word
    assert_eq!(Arc::strong_count(&old), 1);
    assert_eq!(
        fs::read_to_string(user.0.join(personal::HISTORY)).unwrap(),
        row
    );
}

#[test]
fn replacing_predictions_keeps_learning_consistent_across_independent_profiles() {
    use crate::{personal::HISTORY, preferences::preference, profile::Profile};
    use shurufa_engine::native::{
        desktop::{Desktop, Selection},
        Mode,
    };
    let user = Temp::new();
    let base = Temp::pack('你');
    let pack = Temp::pack('妮');
    let archive = user.0.join(HISTORY);
    let pick = |word: &str| Selection {
        mode: Mode::Pinyin,
        raw: "ni".into(),
        text: word.into(),
        segmented: false,
        corrected: false,
    };
    preference(&user.0, "learn", 1).unwrap();
    let open = || {
        let shared = crate::prediction_host::open(&base.0, Some(&user.0)).unwrap();
        Profile::new(user.0.clone(), &shared)
    };
    let first = open();
    assert!(first.confirmed(&pick("你"), None));
    install(&user.0, &pack.0).unwrap();
    let second = open();
    assert!(second.confirmed(&pick("妮"), None));
    assert!(first.confirmed(&pick("你"), None));
    let history = || fs::read_to_string(&archive).unwrap();
    let both = history();
    assert!(both.contains("ni\t你\t2\t") && both.contains("ni\t妮\t1\t"));

    // A contended write is skipped. Revoking learning between selection and
    // acknowledgment also suppresses the write, even with a warm cache.
    let guard = file::lock(&archive).unwrap();
    assert!(!second.confirmed(&pick("妮"), None));
    drop(guard);
    preference(&user.0, "private", 1).unwrap();
    assert!(!first.confirmed(&pick("你"), None));
    assert_eq!(history(), both);
    preference(&user.0, "private", 0).unwrap();
    crate::commands::command(&user.0, "history.clear", "", "", "").unwrap();
    restore(&user.0).unwrap();
    assert!(second.confirmed(&pick("妮"), None));
    assert!(history().starts_with("pinyin\tni\t妮\t1\t"));
    assert_eq!(history().lines().count(), 1);

    fs::write(&archive, "bad import").unwrap();
    assert!(!first.confirmed(&pick("你"), None));
    assert_eq!(history(), "bad import");
}

#[test]
fn concurrent_import_stages_while_previous_pack_is_in_use() {
    let user = Temp::new();
    let first = Temp::pack('你');
    let second = Temp::pack('妮');
    let previous = install(&user.0, &first.0).unwrap();
    let directory = root(&user.0);
    let writer = with_selection(&directory, |_, active| {
        let profile = user.0.clone();
        let writer = thread::spawn(move || install(&profile, &second.0));
        let start = Instant::now();
        while !directory.join("b").join(INDEX).exists() {
            assert!(start.elapsed() < Duration::from_secs(5));
            thread::sleep(Duration::from_millis(1));
        }
        assert_eq!(verify(active.unwrap(), None)?, previous);
        assert_eq!(status(&user.0)?, previous);
        assert!(!writer.is_finished());
        Ok(writer)
    })
    .unwrap();
    let current = writer.join().unwrap().unwrap();
    assert_ne!(previous, current);
    assert_eq!(verified_status(&user.0).unwrap(), current);
    assert!(!directory.join("a").exists());
}

#[test]
fn foreign_files_with_matching_names_are_not_cleaned() {
    let user = Temp::new();
    let pack = Temp::pack('新');
    let slot = root(&user.0).join("a");
    fs::create_dir_all(&slot).unwrap();
    let file = slot.join("links.tsv");
    fs::write(&file, b"unrelated").unwrap();
    assert!(install(&user.0, &pack.0).is_err());
    restore(&user.0).unwrap();
    assert_eq!(fs::read(file).unwrap(), b"unrelated");
}

#[test]
fn installed_pack_switches_existing_abi_sessions_without_a_restart() {
    let user = Temp::new();
    let base = Temp::pack('你');
    let next = Temp::pack('妮');
    unsafe {
        let shared = prelude_load_user(base.path().as_ptr(), user.path().as_ptr());
        assert!(!shared.is_null());
        let s = prelude_create(shared, 0);
        let other = prelude_create(shared, 0);
        assert!(!s.is_null() && !other.is_null());
        let input = |s: *mut Handle, code: &str| {
            for c in code.bytes() {
                assert_eq!(prelude_key(s, c as u32, 0), 1);
            }
        };
        let top = |s: *mut Handle| {
            let mut view = std::mem::MaybeUninit::uninit();
            assert_eq!(prelude_view(s, view.as_mut_ptr()), 1);
            let view = view.assume_init();
            assert!(view.count > 0);
            CStr::from_ptr(view.words[0]).to_str().unwrap().to_owned()
        };
        let until = |generation| {
            let start = Instant::now();
            while prelude_prediction_generation(shared) < generation {
                prelude_reset(other);
                input(other, "n");
                thread::yield_now();
                assert!(start.elapsed() < Duration::from_secs(5));
            }
            prelude_reset(other);
        };
        input(s, "n");
        install(&user.0, &next.0).unwrap();
        drop(next);
        until(2);
        input(s, "i");
        assert_eq!(top(s), "你");
        input(other, "ni");
        assert_eq!(top(other), "妮");
        let cold = prelude_load_user(base.path().as_ptr(), user.path().as_ptr());
        assert_eq!(prelude_prediction_generation(cold), 2);
        prelude_unload(cold);
        fs::write(user.0.join(DIRECTORY).join("a/links.tsv"), b"bad").unwrap();
        let cold = prelude_load_user(base.path().as_ptr(), user.path().as_ptr());
        assert_eq!(prelude_prediction_generation(cold), 1);
        prelude_unload(cold);
        restore(&user.0).unwrap();
        until(3);
        prelude_unload(shared);
        input(other, "ni");
        assert_eq!(top(other), "你");
        prelude_destroy(other);
        prelude_destroy(s);
    }
}

#[test]
fn cold_open_uses_selected_data_and_never_requires_a_second_chinese_copy() {
    let user = Temp::new();
    let base = Temp::new();
    let pack = Temp::pack('新');
    let command = |op, a| crate::commands::command(&user.0, op, a, "", "");
    assert!(command("prediction.install", "relative").is_err());
    let hash = command("prediction.install", pack.0.to_str().unwrap()).unwrap();
    assert_eq!(command("prediction.verify", "").unwrap(), hash);
    // This directory deliberately has no bundled Chinese resources.
    let selected = crate::prediction_host::open(&base.0, Some(&user.0)).unwrap();
    assert_eq!(selected.predictions().snapshot().0, 2);
    fs::write(root(&user.0).join("a/sentence.bin"), b"bad").unwrap();
    assert_eq!(command("prediction.status", "").unwrap(), hash);
    assert!(command("prediction.verify", "").is_err());
    assert!(crate::prediction_host::open(&base.0, Some(&user.0)).is_err());
    assert_eq!(command("prediction.restore", "").unwrap(), BUNDLED);
    assert_eq!(command("prediction.verify", "").unwrap(), BUNDLED);
}

#[test]
fn invalid_supplements_never_replace_a_working_legacy_pack() {
    let user = Temp::new();
    let original = Temp::pack('你');
    let current = install(&user.0, &original.0).unwrap();
    for (name, header) in [
        ("exact-zh.bin", b"PXT1"),
        ("exact-zh.bin", b"PXT2"),
        ("nine-short.bin", b"P9S3"),
        ("nine-phrases.bin", b"P9C1"),
        ("nine-phrases.bin", b"P9C2"),
        ("nine-spans.bin", b"P9G1"),
    ] {
        let bad = Temp::pack('妮');
        fs::write(bad.0.join(name), header).unwrap();
        bad.index();
        // Correct inventory, but invalid data or missing companion model.
        verify_for(&bad.0, None, false).unwrap();
        assert!(install(&user.0, &bad.0).is_err(), "{name}");
        assert_eq!(verified_status(&user.0).unwrap(), current);
        assert!(!user.0.join(DIRECTORY).join("b").exists());
    }
}

#[test]
fn phone_catalog_limits_supplements_individually() {
    let pack = Temp::pack('新');
    for name in ["nine-initials.bin", "nine-order.bin"] {
        fs::write(pack.0.join(name), b"inventory only").unwrap();
    }
    for (name, mb) in [
        ("exact-zh.bin", 12),
        ("nine-short.bin", 2),
        ("nine-phrases.bin", 3),
        ("nine-spans.bin", 1),
    ] {
        let file = File::create(pack.0.join(name)).unwrap();
        file.set_len(mb << 20).unwrap();
        pack.index();
        verify_for(&pack.0, None, true).unwrap();
        file.set_len((mb << 20) + 1).unwrap();
        pack.index();
        assert!(verify_for(&pack.0, None, true).is_err(), "{name}");
        fs::remove_file(pack.0.join(name)).unwrap();
    }
}

#[test]
fn phone_inventory_requires_both_nine_key_files_and_rejects_desktop_weights() {
    let pack = Temp::pack('新');
    assert!(verify_for(&pack.0, None, true).is_err());
    for name in ["nine-initials.bin", "nine-order.bin"] {
        fs::write(pack.0.join(name), b"inventory only").unwrap();
    }
    pack.index();
    assert!(verify_for(&pack.0, None, true).is_ok());
    File::create(pack.0.join("sentence.bin"))
        .unwrap()
        .set_len((6 << 20) + 1)
        .unwrap();
    pack.index();
    assert!(verify_for(&pack.0, None, false).is_ok());
    assert!(verify_for(&pack.0, None, true).is_err());
}

#[cfg(unix)]
#[test]
fn refuses_symlinked_sources_slots_and_profile_roots_without_cleaning_external_files() {
    use std::os::unix::fs::symlink;
    let user = Temp::new();
    let pack = Temp::pack('新');
    let other = Temp::pack('旧');
    let sentinel = other.0.join("wubi.tsv");
    let before = fs::read(&sentinel).unwrap();
    let directory = root(&user.0);
    symlink(&other.0, &directory).unwrap();
    assert!(install(&user.0, &pack.0).is_err());
    assert!(restore(&user.0).is_err());
    fs::remove_file(&directory).unwrap();
    fs::create_dir(&directory).unwrap();
    symlink(&other.0, directory.join("a")).unwrap();
    assert!(install(&user.0, &pack.0).is_err());
    restore(&user.0).unwrap();
    assert_eq!(fs::read(&sentinel).unwrap(), before);
    fs::remove_file(directory.join("a")).unwrap();
    fs::remove_file(pack.0.join("wubi.tsv")).unwrap();
    symlink(&sentinel, pack.0.join("wubi.tsv")).unwrap();
    pack.index();
    assert!(install(&user.0, &pack.0).is_err());
    assert_eq!(fs::read(&sentinel).unwrap(), before);
}

#[test]
fn independent_parts_keep_a_pinned_composition_and_restore_the_selected_base() {
    let user = Temp::new();
    let bundled = Temp::pack('你');
    let base = Temp::pack('妮');
    let overlay = Temp::pack('拟');
    let original = install(&user.0, &base.0).unwrap();
    let handle = crate::prediction_host::open(&bundled.0, Some(&user.0)).unwrap();
    let resources = handle.predictions();
    let selected = |role: &str, name: &str| {
        crate::commands::command(
            &user.0,
            "prediction.set",
            overlay.0.join(name).to_str().unwrap(),
            role,
            bundled.0.to_str().unwrap(),
        )
        .unwrap()
    };
    assert_eq!(resources.snapshot().0, 2);
    let change = selected("sentence", "sentence.bin");
    assert_ne!(change, original);
    let has_reading = |ch| {
        let read = crate::prediction_host::open(&bundled.0, Some(&user.0)).unwrap();
        let (_, data) = read.predictions().snapshot();
        let exists = data.pronunciations(ch).next().is_some();
        exists
    };
    assert!(has_reading('妮') && !has_reading('拟'));
    unsafe {
        let shared = prelude_load_user(bundled.path().as_ptr(), user.path().as_ptr());
        let a = prelude_create(shared, 0);
        let b = prelude_create(shared, 0);
        assert!(!a.is_null() && !b.is_null());
        let input = |editor, c: char| assert_eq!(prelude_key(editor, c as u32, 0), 1);
        let pick = |editor| {
            let mut view = std::mem::MaybeUninit::uninit();
            assert_eq!(prelude_view(editor, view.as_mut_ptr()), 1);
            let view = view.assume_init();
            assert!(view.count > 0);
            CStr::from_ptr(view.words[0]).to_str().unwrap().to_owned()
        };
        input(a, 'n');
        let latest = selected("pinyin", "pinyin.bin");
        assert_eq!(parts(&user.0).unwrap().lines().count(), 2);
        assert_ne!(change, latest);
        assert_eq!(verified_status(&user.0).unwrap(), latest);
        let start = Instant::now();
        while prelude_prediction_generation(shared) < 3 {
            prelude_reset(b);
            input(b, 'n');
            thread::yield_now();
            assert!(start.elapsed() < Duration::from_secs(5));
        }
        prelude_reset(b);
        input(a, 'i');
        input(b, 'n');
        input(b, 'i');
        assert_eq!(pick(a), "妮");
        assert_eq!(pick(b), "拟");
        prelude_destroy(a);
        prelude_destroy(b);
        prelude_unload(shared);
    }
    drop(overlay);
    assert!(has_reading('拟'));
    assert_eq!(
        component(&user.0, &bundled.0, "pinyin", None).unwrap(),
        change
    );
    assert!(has_reading('妮'));
    assert_eq!(
        component(&user.0, &bundled.0, "sentence", None).unwrap(),
        original
    );
    assert!(parts(&user.0).unwrap().is_empty());
    assert_eq!(restore(&user.0).unwrap(), BUNDLED);
    assert!(has_reading('你'));
}

#[test]
fn failed_or_incompatible_component_keeps_marker_and_live_data() {
    let user = Temp::new();
    let bundled = Temp::pack('你');
    let overlay = Temp::pack('拟');
    let set = |key, name| component(&user.0, &bundled.0, key, Some(&overlay.0.join(name)));
    set("pinyin", "pinyin.bin").unwrap();
    let hash = set("wubi", "wubi.tsv").unwrap();
    let directory = root(&user.0);
    let marker = fs::read(directory.join(ACTIVE)).unwrap();
    assert!(set("words", "sentence.bin").is_err()); // WX01 cannot use a word network
    assert!(set("spelling", "sentence.bin").is_err());
    assert!(set("exact", "pinyin.bin").is_err());
    assert!(set("pinyin", "sentence.bin").is_err());
    assert!(set("sentence", "wubi.tsv").is_err());
    assert!(set("../pinyin", "pinyin.bin").is_err());
    assert_eq!(fs::read(directory.join(ACTIVE)).unwrap(), marker);
    assert_eq!(verified_status(&user.0).unwrap(), hash);
    fs::write(directory.join("wubi.tsv-a/wubi.tsv"), b"broken").unwrap();
    assert!(verified_status(&user.0).is_err());
    assert!(with_files(&directory, &bundled.0, false, |_| Ok(())).is_err());
    // Cold recovery omits just the corrupt table, preserving the new trie.
    let read = crate::prediction_host::open(&bundled.0, Some(&user.0)).unwrap();
    let (_, data) = read.predictions().snapshot();
    assert!(data.pronunciations('拟').next().is_some());
    component(&user.0, &bundled.0, "wubi", None).unwrap();
    assert_eq!(parts(&user.0).unwrap().lines().count(), 1);
    let whole = install(&user.0, &overlay.0).unwrap();
    assert_eq!(verified_status(&user.0).unwrap(), whole);
    assert!(parts(&user.0).unwrap().is_empty());
    assert!(!directory.join("pinyin.bin-a").exists());
}

#[test]
fn concurrent_component_writers_merge_instead_of_dropping_the_other_selection() {
    let user = Temp::new();
    let base = Temp::pack('你');
    let next = Temp::pack('拟');
    thread::scope(|scope| {
        for (key, name) in [
            ("sentence", "sentence.bin"),
            ("pinyin", "pinyin.bin"),
            ("wubi", "wubi.tsv"),
        ] {
            let (user, base, next) = (&user.0, &base.0, &next.0);
            scope.spawn(move || {
                component(user, base, key, Some(&next.join(name))).unwrap();
            });
        }
    });
    assert_eq!(parts(&user.0).unwrap().lines().count(), 3);
    assert_eq!(verified_status(&user.0).unwrap(), status(&user.0).unwrap());
    let dir = root(&user.0);
    let first = dir.join("pinyin.bin-a");
    component(&user.0, &base.0, "pinyin", Some(&base.0.join("pinyin.bin"))).unwrap();
    assert!(!first.exists());
    assert!(dir.join("pinyin.bin-b/pinyin.bin").is_file());
    restore(&user.0).unwrap();
    assert!(parts(&user.0).unwrap().is_empty());
}

#[test]
fn inventory_covers_all_importers_and_rejects_wrong_formats() {
    let user = Temp::new();
    let base = Temp::pack('你');
    let input = base.0.join("candidate");
    fs::write(&input, b"malformed").unwrap();
    let catalogue = inventory(&user.0).unwrap();
    let mut keys = std::collections::BTreeSet::new();
    for line in catalogue.lines() {
        let columns = line.split('\t').collect::<Vec<_>>();
        assert_eq!(columns.len(), 4);
        assert!(keys.insert(columns[0]));
        assert_eq!(columns[3], "-");
        assert!(component(&user.0, &base.0, columns[0], Some(&input)).is_err());
        assert_eq!(verified_status(&user.0).unwrap(), BUNDLED);
    }
    assert!(keys.is_superset(
        &[
            "sentence",
            "exact",
            "wubi",
            "dialogue",
            "fields",
            "links",
            "rare",
            "pinyin",
            "words",
            "spelling",
            "continuation",
            "classics"
        ]
        .into()
    ));
    assert!(component(&user.0, &base.0, "wubi", Some(&base.0.join("links.tsv"))).is_err());
    assert_eq!(inventory(&user.0).unwrap(), catalogue);
}

#[test]
fn component_list_and_selection_digest_share_one_snapshot() {
    let user = Temp::new();
    let base = Temp::pack('你');
    let overlay = Temp::pack('拟');
    let view = || component_catalog(&user.0).unwrap();
    assert!(view().selection_digest.is_none());
    let whole = install(&user.0, &base.0).unwrap();
    let original = view();
    let current = component(
        &user.0,
        &base.0,
        "pinyin",
        Some(&overlay.0.join("pinyin.bin")),
    )
    .unwrap();
    let changed = view();
    assert_ne!(whole, current);
    // A different writer can publish another selection while a host is
    // building a picker. Completed snapshots keep their original identity.
    restore(&user.0).unwrap();
    for (snapshot, expected, count) in [(original, whole, 0), (changed, current, 1)] {
        let mut active = 0;
        let state = snapshot.visit("pinyin", |entry| active += entry.active);
        assert_eq!(active, count);
        assert_eq!(&state.selection_digest[..64], expected.as_bytes());
        assert_eq!(state.selection_digest[64], 0);
    }
    assert!(view().selection_digest.is_none());
}

#[test]
fn same_bytes_have_stable_identity_across_slot_rotation() {
    let user = Temp::new();
    let base = Temp::pack('你');
    let set =
        |key: &str, name: &str| component(&user.0, &base.0, key, Some(&base.0.join(name))).unwrap();
    let first = set("links", "links.tsv");
    let marker = root(&user.0).join(ACTIVE);
    let bytes = fs::read(&marker).unwrap();
    assert_eq!(set("links", "links.tsv"), first);
    assert_ne!(fs::read(marker).unwrap(), bytes);
    let other = set("wubi", "wubi.tsv");
    assert_ne!(first, other);
    assert_eq!(set("links", "links.tsv"), other);
    assert_eq!(component(&user.0, &base.0, "wubi", None).unwrap(), first);
    let dir = root(&user.0).join("links.tsv-a");
    fs::write(dir.join("wubi.tsv"), b"foreign").unwrap();
    restore(&user.0).unwrap();
    assert_eq!(fs::read(dir.join("wubi.tsv")).unwrap(), b"foreign");
    assert!(!dir.join("links.tsv").exists());
}

#[test]
fn corrupt_component_marker_cannot_redirect_a_slot_and_can_be_reset() {
    let user = Temp::new();
    let dir = writable_root(&user.0).unwrap();
    fs::create_dir(dir.join("exact-zh.bin-b")).unwrap();
    let sentinel = user.0.join("untouched");
    fs::write(&sentinel, b"not a component").unwrap();
    let hash = digest(b"x");
    for extra in [
        format!("exact\t../untouched\t{hash}"),
        format!("exact\ta\t{hash}\nexact\tb\t{hash}"),
        format!("fake\ta\t{hash}"),
        "links\tb\tbad".to_string(),
    ] {
        publish(&dir.join(ACTIVE), &format!("bundled\n{extra}")).unwrap();
        assert!(status(&user.0).is_err());
        assert!(inventory(&user.0).is_err());
        assert_eq!(restore(&user.0).unwrap(), BUNDLED);
        assert!(dir.join("exact-zh.bin-b").is_dir());
        assert_eq!(fs::read(&sentinel).unwrap(), b"not a component");
    }
}
