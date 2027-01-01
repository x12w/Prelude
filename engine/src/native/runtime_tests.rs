//! Exercises both generations in one process, using real parsers and sessions.
use super::*;
use std::sync::Arc;

fn replacement() -> Fixture {
    let f = Fixture::new();
    let path = f.0.join("pinyin.bin");
    let mut data = fs::read(&path).unwrap();
    for at in 0..data.len() - 2 {
        if &data[at..at + 3] == "你".as_bytes() {
            data[at..at + 3].copy_from_slice("妮".as_bytes());
        }
    }
    fs::write(path, data).unwrap();
    fs::write(f.0.join("sentence.bin"), Fixture::model('妮', '好', 32)).unwrap();
    fs::write(f.0.join("links.tsv"), "*\t妮好\t2\n妮\t好\t1\n").unwrap();
    fs::write(f.0.join("wubi.tsv"), "vb\t好\t10\nwq\t妮\t12\n").unwrap();
    f
}

#[test]
fn component_reload_shares_only_unchanged_inputs_and_tracks_recycled_slots() {
    let (base, slot) = (Fixture::new(), replacement());
    let runtime = PredictionRuntime::load(&base.0).unwrap();
    let before = runtime.snapshot().1;
    let path = slot.0.join("wubi.tsv");
    let mut files = PredictionFiles::new(&base.0);
    files.bind(PredictionFile::Wubi, &path, "first");
    assert_eq!(runtime.reload_files(&files).unwrap(), 2);
    let first = runtime.snapshot().1;
    assert_eq!(first.wubi("wq")[0].text, "妮");
    assert_eq!(before.wubi("wq")[0].text, "你");
    assert_eq!(before.dictionary_id(), first.dictionary_id());
    assert!(Arc::ptr_eq(&first.trie, &before.trie));
    assert!(Arc::ptr_eq(&first.model, &before.model));
    assert!(Arc::ptr_eq(&first.links, &before.links));
    assert!(!Arc::ptr_eq(&first.wubi, &before.wubi));

    fs::write(&path, "wq\t拟\t12\n").unwrap();
    files.bind(PredictionFile::Wubi, &path, "third");
    assert_eq!(runtime.reload_files(&files).unwrap(), 3);
    let third = runtime.snapshot().1;
    assert_eq!(first.wubi("wq")[0].text, "妮");
    assert_eq!(third.wubi("wq")[0].text, "拟");
    assert!(Arc::ptr_eq(&first.nine, &third.nine));

    files.bind(
        PredictionFile::Pinyin,
        slot.0.join("pinyin.bin"),
        "new-trie",
    );
    assert_eq!(runtime.reload_files(&files).unwrap(), 4);
    let changed = runtime.snapshot().1;
    assert_ne!(third.dictionary_id(), changed.dictionary_id());
    assert!(Arc::ptr_eq(&third.model, &changed.model));
    assert!(Arc::ptr_eq(&third.wubi, &changed.wubi));
    assert!(!Arc::ptr_eq(&third.repairs, &changed.repairs));
    assert!(!Arc::ptr_eq(&third.nine, &changed.nine));
    assert!(!Arc::ptr_eq(&third.keys, &changed.keys));
    assert!(!Arc::ptr_eq(&third.continuations, &changed.continuations));

    fs::write(&path, "invalid\t拟\t12\n").unwrap();
    files.bind(PredictionFile::Wubi, &path, "bad");
    assert!(runtime.reload_files(&files).is_err());
    assert!(Arc::ptr_eq(&changed, &runtime.snapshot().1));
    assert_eq!(runtime.snapshot().0, 4);
}

#[test]
fn tolerant_start_does_not_cache_a_broken_supplement_as_valid() {
    let base = Fixture::new();
    fs::write(base.0.join("exact-zh.bin"), b"bad").unwrap();
    let runtime = PredictionRuntime::load(&base.0).unwrap();
    let mut files = PredictionFiles::new(&base.0);
    files.bind(PredictionFile::Links, base.0.join("links.tsv"), "new");
    assert!(runtime.reload_files(&files).is_err());
    assert_eq!(runtime.snapshot().0, 1);
}

#[test]
fn switched_resources_pin_one_spelling_and_retire_idle_snapshots() {
    let (old, new) = (Fixture::new(), replacement());
    let runtime = PredictionRuntime::load(&old.0).unwrap();
    let before = Arc::downgrade(&runtime.snapshot().1);
    let cached = runtime.snapshot().1.dictionary_id().clone();
    assert_eq!(&cached, runtime.snapshot().1.dictionary_id());
    let mut a = Session::live(runtime.clone(), false, true);
    let mut b = Session::live(runtime.clone(), false, true);
    let mut c = Session::live(runtime.clone(), true, true);
    assert!(runtime.snapshot().1.set_shortcuts("ks\t快捷词"));
    type_text(&mut a, "ni");
    assert!(c.key(key::SET_T9, 0));
    type_text(&mut c, "64426");
    let old_rev = c.revision;
    assert_eq!(runtime.reload(Some(&new.0)).unwrap(), 2);
    drop(new); // Loaded bytes and late submodels cannot depend on the source directory.
    type_text(&mut a, "hao");
    assert_eq!(a.page()[0].text, "你好");
    type_text(&mut b, "nihao");
    assert_eq!(b.page()[0].text, "妮好");
    assert!(c.choose(old_rev, 0));
    assert_eq!(c.commit, "你好");
    assert!(!c.choose(old_rev, 0));
    assert!(before.upgrade().is_some());
    assert!(a.key(32, 0));
    assert_eq!(a.commit, "你好");
    assert!(before.upgrade().is_none());
    assert_ne!(&cached, runtime.snapshot().1.dictionary_id());
    type_text(&mut a, "ks");
    assert_eq!(a.page()[0].text, "快捷词");
    a.reset();
    type_text(&mut a, "ni");
    assert_eq!(a.page()[0].text, "妮");
    let stale = a.revision;
    assert_eq!(runtime.reload(None).unwrap(), 3);
    assert!(a.key(key::BACKSPACE, 0));
    assert!(a.key(key::BACKSPACE, 0));
    type_text(&mut a, "ni");
    assert!(!a.choose(stale, 0));
    assert_eq!(a.page()[0].text, "你");
}

#[test]
fn switch_keeps_segmented_undo_and_private_context() {
    let (old, new) = (Fixture::new(), replacement());
    let runtime = PredictionRuntime::load(&old.0).unwrap();
    let mut s = Session::live(runtime.clone(), true, true);
    s.set_privacy(Privacy::Private);
    type_text(&mut s, "nihao");
    let pick = s.page().iter().position(|c| c.text == "你").unwrap();
    assert!(s.choose(s.revision, pick));
    assert_eq!(s.preedit(), "你hao");
    runtime.reload(Some(&new.0)).unwrap();
    assert!(s.key(key::BACKSPACE, 0));
    assert_eq!(s.page()[0].text, "你好");
    assert!(s.key(32, 0));
    assert_eq!(s.commit, "你好");
    assert!(s.page().is_empty());
    type_text(&mut s, "nihao");
    assert_eq!(s.page()[0].text, "妮好");
    s.set_privacy(Privacy::Secure);
    runtime.reload(None).unwrap();
    assert!(!s.key(b'n' as u32, 0));
    assert!(s.page().is_empty());
}

#[test]
fn invalid_replacement_is_atomic_even_for_lazily_loaded_files() {
    let (old, next) = (Fixture::new(), replacement());
    let rt = PredictionRuntime::load(&old.0).unwrap();
    let (generation, original) = rt.snapshot();
    for name in [
        "pinyin.bin",
        "links.tsv",
        "wubi.tsv",
        "sentence.bin",
        "words.bin",
        "spelling.bin",
        "rare.tsv",
        "dialogue-zh.bin",
        "fields-zh.bin",
        "classics.bin",
        "dialogue-keys.bin",
        "initials.bin",
        "dialogue-next.bin",
        "nine-initials.bin",
        "nine-order.bin",
    ] {
        let path = next.0.join(name);
        let bytes = fs::read(&path).ok();
        fs::write(&path, [1, 2, 3]).unwrap();
        assert!(rt.reload(Some(&next.0)).is_err(), "{name}");
        let (current, live) = rt.snapshot();
        assert_eq!(current, generation);
        assert!(Arc::ptr_eq(&live, &original));
        if let Some(bytes) = bytes {
            fs::write(&path, bytes).unwrap();
        } else {
            fs::remove_file(&path).unwrap();
        }
    }
    assert_eq!(rt.reload(Some(&next.0)).unwrap(), generation + 1);
    let live = rt.snapshot().1;
    assert_ne!(live.text_prior("妮"), original.text_prior("妮"));
    assert_eq!(live.query("nihao", "", false, 6)[0].text, "妮好");
    assert_eq!(live.wubi("wq")[0].text, "妮");
    assert_eq!(live.predict("")[0].text, "妮好");
}

#[cfg(target_os = "linux")]
#[test]
fn pending_linux_query_cannot_mix_assets_across_a_swap() {
    let (old, next) = (Fixture::new(), replacement());
    let rt = PredictionRuntime::load(&old.0).unwrap();
    let worker = background::Worker::start().unwrap();
    let mut s = Session::live(rt.clone(), false, false);
    assert!(s.watch_predictions(worker) >= 0);
    type_text(&mut s, "nihao");
    assert!(s.pending());
    rt.reload(Some(&next.0)).unwrap();
    assert!(s.collect(true));
    assert_eq!(s.page()[0].text, "你好");
    assert!(s.key(32, 0));
    type_text(&mut s, "nihao");
    assert!(s.key(32, 0));
    assert_eq!(s.commit, "妮好");
}

#[test]
fn concurrent_readers_only_see_complete_generations() {
    let (old, next) = (Fixture::new(), replacement());
    let rt = PredictionRuntime::load(&old.0).unwrap();
    let start = std::sync::Barrier::new(5);
    std::thread::scope(|scope| {
        for _ in 0..4 {
            scope.spawn(|| {
                start.wait();
                for _ in 0..150 {
                    let (version, resources) = rt.snapshot();
                    let first = if version % 2 == 0 { "妮" } else { "你" };
                    assert_eq!(resources.wubi("wq")[0].text, first);
                    assert_eq!(resources.query("ni", "", false, 6)[0].text, first);
                    assert!(resources.predict("")[0].text.starts_with(first));
                }
            });
        }
        start.wait();
        for _ in 0..24 {
            rt.reload(Some(&next.0)).unwrap();
            rt.reload(None).unwrap();
        }
    });
}
