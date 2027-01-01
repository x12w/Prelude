use super::*;
use std::{
    ffi::CString,
    sync::atomic::{AtomicU32, Ordering},
};

struct Temp(PathBuf);
impl Temp {
    fn new() -> Self {
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let dir = std::env::temp_dir().join(format!(
            "prelude-extensions-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&dir).unwrap();
        Self(dir)
    }

    fn op(&self, name: &str, arg: &str) -> io::Result<String> {
        crate::commands::command(&self.0, name, arg, "", "")
    }

    fn style(&self) -> Style {
        let path = CString::new(self.0.to_str().unwrap()).unwrap();
        unsafe { prelude_keyboard_style(path.as_ptr()) }
    }
}
impl Drop for Temp {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.0).unwrap();
    }
}

fn fixtures() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .unwrap()
        .join("extensions")
}
fn example(name: &str) -> String {
    fixtures()
        .join("examples")
        .join(format!("{name}.tsv"))
        .to_str()
        .unwrap()
        .into()
}

#[test]
fn android_and_native_contract() {
    for row in fs::read_to_string(fixtures().join("cases.tsv"))
        .unwrap()
        .lines()
    {
        let (result, raw) = row.split_once('\t').unwrap();
        let input = raw.replace("\\n", "\n").replace("\\r", "\r");
        let accepted = [Kind::Layout, Kind::Style]
            .into_iter()
            .filter(|&k| format::parse(k, input.as_bytes()).is_ok())
            .count();
        assert_eq!(accepted, usize::from(result == "ok"), "{raw}");
    }
    for row in fs::read_dir(fixtures().join("examples")).unwrap() {
        let input = fs::read(row.unwrap().path()).unwrap();
        let kind = if input.starts_with(b"PreludeStyle") {
            Kind::Style
        } else {
            Kind::Layout
        };
        assert!(format::parse(kind, &input).is_ok());
    }
    let mut invalid = fs::read(example("qwertz")).unwrap();
    invalid[0] = 255;
    assert!(format::parse(Kind::Layout, &invalid).is_err());
    assert!(format::parse(Kind::Style, &vec![0; format::LIMIT + 1]).is_err());
}

#[test]
fn inspect_does_not_open_a_profile_or_change_a_selection() {
    let user = Temp::new();
    let file = example("qwertz");
    let value = fs::read_to_string(&file).unwrap();
    let id = digest(value.replace("\r\n", "\n").as_bytes());
    assert_eq!(
        user.op("layout.check", &file).unwrap(),
        format!("qwertz\t1\tQWERTZ\t{id}\n")
    );
    assert!(user.op("style.check", &file).is_err());
    assert_eq!(fs::read_dir(&user.0).unwrap().count(), 0);
    user.op("layout.install", &file).unwrap();
    user.op("layout.check", &example("reach")).unwrap();
    assert_eq!(
        user.op("layout.active", "").unwrap(),
        value.replace("\r\n", "\n")
    );
}

#[test]
fn two_independent_catalogues_and_live_style() {
    let user = Temp::new();
    let layout = example("qwertz");
    let style = example("lagoon");
    assert_eq!(user.style(), Style::default());
    assert_eq!(
        user.op("layout.install", &layout).unwrap(),
        "1\tqwertz\t1\tQWERTZ\n"
    );
    assert_eq!(
        user.op("style.install", &style).unwrap(),
        "1\tlagoon\t1\t海盐薄荷\n"
    );
    let custom = user.style();
    assert_eq!(custom.light[4], 0x006a60);
    assert_eq!(custom.dark[5], 0x073b35);
    assert_eq!((custom.enabled, custom.radius, custom.border), (1, 13, 1));
    assert!(user.op("style.install", &layout).is_err());
    assert!(user.op("layout.install", &style).is_err());
    user.op("layout.install", &example("colemak")).unwrap();
    assert_eq!(
        user.op("layout.pause", "").unwrap().matches("0\t").count(),
        2
    );
    assert_eq!(user.style(), custom);
    assert_eq!(user.op("layout.active", "").unwrap(), "");
    user.op("layout.activate", "qwertz").unwrap();
    user.op("style.install", &example("apricot")).unwrap();
    assert_ne!(user.style(), custom);
    user.op("style.pause", "").unwrap();
    assert_eq!(user.style(), Style::default());
    user.op("style.activate", "lagoon").unwrap();
    assert_eq!(user.style(), custom);
    assert!(user.op("style.remove", "../qwertz").is_err());
    assert_eq!(
        user.op("layout.active", "").unwrap(),
        fs::read_to_string(&layout).unwrap()
    );
    let file = path(&user.0, Kind::Style);
    let original = fs::read(&file).unwrap();
    for end in [1, 64, 65, original.len() - 1] {
        fs::write(&file, &original[..end]).unwrap();
        assert!(user.op("style.install", &style).is_err());
        assert_eq!(user.style(), Style::default());
        assert_eq!(fs::read(&file).unwrap(), original[..end]);
    }
    user.op("style.reset", "").unwrap();
    assert!(!file.exists());
    assert!(user
        .op("layout.remove", "qwertz")
        .unwrap()
        .starts_with("0\tcolemak-26"));
    assert_eq!(user.op("layout.remove", "colemak-26").unwrap(), "");
}

#[test]
fn rejects_collisions_and_interrupted_writes() {
    let user = Temp::new();
    let source = user.0.join("source.tsv");
    let name = source.to_str().unwrap();
    let raw = fs::read_to_string(example("qwertz")).unwrap();
    fs::write(&source, raw.replace('\n', "\r\n")).unwrap();
    user.op("layout.install", name).unwrap();
    let file = path(&user.0, Kind::Layout);
    let body = format!("qwertz\n{raw}");
    assert_eq!(
        fs::read_to_string(&file).unwrap(),
        format!("{}\n{body}", digest(body.as_bytes()))
    );
    fs::write(&source, raw.replace("QWERTZ", "other")).unwrap();
    assert!(user.op("layout.install", name).is_err());
    fs::write(&source, raw.replace("\t1\t", "\t2\t")).unwrap();
    user.op("layout.install", name).unwrap();
    assert!(user.op("layout.install", &example("qwertz")).is_err());
    let before = fs::read(&file).unwrap();
    fs::create_dir(file.with_extension("pending")).unwrap();
    assert!(user.op("layout.pause", "").is_err());
    assert_eq!(before, fs::read(&file).unwrap());
    #[cfg(unix)]
    {
        let link = user.0.join("link");
        std::os::unix::fs::symlink(&source, &link).unwrap();
        assert!(user.op("layout.install", link.to_str().unwrap()).is_err());
    }
}

#[test]
fn simultaneous_owners_preserve_each_other() {
    let user = Temp::new();
    std::thread::scope(|scope| {
        for i in 0..CAPACITY {
            let user = &user;
            scope.spawn(move || {
                let path = user.0.join(format!("{i}.tsv"));
                fs::write(
                    &path,
                    format!("PreludeLayout1\tlayout{i}\t1\t{i}\nqwerty\ta b\tb a\n"),
                )
                .unwrap();
                user.op("layout.install", path.to_str().unwrap()).unwrap();
                let list = user.op("layout.list", "").unwrap();
                assert_eq!(list.lines().filter(|l| l.starts_with("1\t")).count(), 1);
            });
        }
    });
    assert_eq!(
        user.op("layout.list", "").unwrap().lines().count(),
        CAPACITY
    );
    assert!(user.op("layout.install", &example("qwertz")).is_err());
}

#[test]
fn pinned_layout_assigns_host_actions_or_nothing() {
    let user = Temp::new();
    let path = CString::new(user.0.to_str().unwrap()).unwrap();
    let mode = CString::new("qwerty").unwrap();
    let ids = ["q", "y", "z", "DEL"].map(|v| CString::new(v).unwrap());
    let mut slots = ids.each_ref().map(|s| layout::KeySlot {
        id: s.as_ptr(),
        row: 0,
        action: 99,
        weight: 7.,
    });
    let open = || unsafe { prelude_layout_open(path.as_ptr()) };
    let apply = |layout, slots: &mut [layout::KeySlot]| unsafe {
        prelude_layout_apply(layout, mode.as_ptr(), slots.as_mut_ptr(), slots.len())
    };
    assert!(open().is_null());
    user.op("layout.install", &example("qwertz")).unwrap();
    let snapshot = open();
    assert_eq!(unsafe { prelude_layout_has(snapshot, mode.as_ptr()) }, 1);
    user.op("layout.pause", "").unwrap();
    assert!(open().is_null());
    assert_eq!(apply(snapshot, &mut slots[..2]), 0);
    assert!(slots.iter().all(|s| s.action == 99 && s.weight == 7.));
    slots[3].id = ids[1].as_ptr();
    assert_eq!(apply(snapshot, &mut slots), 0);
    slots[3].id = ids[3].as_ptr();
    assert_eq!(apply(snapshot, &mut slots), 1);
    assert_eq!(slots.each_ref().map(|s| s.action), [0, 2, 1, 3]);
    assert!(slots.iter().all(|s| s.weight == 0.));
    unsafe { prelude_layout_close(snapshot) };
}

#[test]
fn width_runs_respect_host_boundaries() {
    let layout = format::parse(
        Kind::Layout,
        b"PreludeLayout1\ttest\t2\tSample\nqwerty\ta b c d e\tb a e d c\t90 110 90 110 90\n",
    )
    .unwrap()
    .layout;
    let plan = layout
        .resolve(
            "qwerty",
            &[("a", 1), ("b", 1), ("c", 2), ("DEL", 2), ("d", 2), ("e", 2)],
        )
        .unwrap();
    assert_eq!(
        plan,
        [(1, 0.9), (0, 1.1), (5, 1.), (3, 0.), (4, 1.1), (2, 0.9)]
    );
    assert!(layout.resolve("t9", &[]).is_none());
    assert!(layout.resolve("qwerty", &[("a", 0), ("b", 0)]).is_none());
}
