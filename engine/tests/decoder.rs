//! Exercise the two product entry points without a JVM or a sentence model.
use shurufa_decoder::{
    binary::crc32,
    exact::{ExactWords, Hit},
    keys::t9,
    learning::valid_reading,
    terms::{Query, Term, TermIndex},
};
use std::{
    fs::{self, File},
    path::PathBuf,
};

fn shipped() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../prediction/exact-zh.bin")
}

fn same_hits(native: Vec<Hit>, resident: Vec<Term>) {
    assert_eq!(native.len(), resident.len());
    for (hit, term) in native.iter().zip(&resident) {
        assert_eq!(hit.text, term.text);
        assert_eq!(i32::from(hit.weight), term.weight);
        assert_eq!(hit.base_score(), term.base_score);
        assert_eq!(hit.initial_score(), term.initial_score);
        assert_eq!(hit.term_score(), term.term_score);
        assert!(valid_reading(&term.text, &term.reading));
        assert_ne!(term.id, 0);
    }
}

#[test]
fn file_backed_and_resident_search_agree_before_host_reranking() {
    let path = shipped();
    let native = ExactWords::load(&path, true).unwrap();
    let resident = TermIndex::parse(fs::read(&path).unwrap()).unwrap();
    for raw in ["lu'ci", "lvci", "luewei", "yibudiaoyong", "yuyinzhuanwenzi"] {
        for (code, nine) in [(raw.to_owned(), false), (t9(&raw.replace('\'', "")), true)] {
            let hits = native.lookup(&code, nine);
            assert!(!hits.is_empty(), "{code}");
            same_hits(hits, resident.search(&code, nine, Query::Spelling));
        }
    }
    for (code, nine, first) in [("ybdy", false, 1), ("yibdy", false, 2), ("942", true, 1)] {
        same_hits(
            native.initials(code, nine, first),
            resident.search(code, nine, Query::Initials { first }),
        );
    }
    let widths = [1u8 << 3, 0, 0, 0, 0, 0, 0];
    let mixed = resident.search("tansejz", false, Query::Mixed(&widths));
    assert!(mixed
        .iter()
        .any(|t| t.text == "碳酸二甲酯" && t.omitted == 4));
    same_hits(native.mixed("tansejz", &["tan".to_owned()]), mixed);

    let context = "蛋白质核糖核酸聚合酶胰岛素受体抑制剂";
    let field = || resident.search("942", true, Query::FieldInitials);
    let ids: Vec<_> = field().iter().map(|t| t.id).collect();
    assert!(!ids.is_empty());
    let rank = |ids: &[u32]| resident.rank(ids, context, true, true);
    assert!(rank(&ids).is_some());
    // A byte inside a valid record is not a record, and an invalid member
    // invalidates the batch. A later search still reads the original order.
    for bad in [0, ids[0] + 1, u32::MAX] {
        assert!(rank(&[ids[0], bad]).is_none());
    }
    assert!(rank(&[]).is_none());
    assert!(rank(&[ids[0]; 33]).is_none());
    assert_eq!(ids, field().iter().map(|t| t.id).collect::<Vec<_>>());
}

#[test]
fn full_readings_check_every_letter_and_boundary() {
    let table = ExactWords::load(&shipped(), false).unwrap();
    let has = |key: &str, nine, word: &str| table.lookup(key, nine).iter().any(|h| h.text == word);
    for (py, word) in [
        ("lu'ci", "鸬鹚"),
        ("lvci", "屡次"),
        ("luewei", "略微"),
        ("lvewei", "略微"),
        ("yuyinzhuanwenzi", "语音转文字"),
        ("ningmengsuanna", "柠檬酸钠"),
        ("yibudiaoyong", "异步调用"),
    ] {
        assert!(has(py, false, word), "{py}");
        assert!(has(&t9(&py.replace('\'', "")), true, word), "{py}");
    }
    // tan + s + e(r) + j + z uses a vowel as a single initial.
    let tan = [String::from("tan")];
    assert!(table
        .mixed("tansejz", &tan)
        .iter()
        .any(|h| h.text == "碳酸二甲酯" && h.starts == 0b1111001));
    for bad in ["tansajz", "tansijz", "tansujz", "tansvjz", "tansjz"] {
        assert!(!table
            .mixed(bad, &tan)
            .iter()
            .any(|h| h.text == "碳酸二甲酯"));
    }
    let syllables = ["bu", "dao", "diao", "yi", "yong"].map(String::from);
    // Every expanded syllable, including the final one, has to match.
    // A shared initial hash by itself is insufficient.
    for (keys, starts) in [
        ("ybdiaoy", 0b1000111),
        ("ybdyong", 0b1111),
        ("ybudiaoy", 0b10001011),
    ] {
        let hits = table.mixed(keys, &syllables);
        assert_eq!(
            hits.iter().find(|h| h.text == "异步调用").unwrap().starts,
            starts
        );
    }
    for bad in [
        "ybdaoy",
        "yb'diaoy",
        "ybdi8oy",
        "异bdiaoy",
        "yibudiaoyong",
        "ybdy",
    ] {
        assert!(
            !table
                .mixed(bad, &syllables)
                .iter()
                .any(|h| h.text == "异步调用"),
            "{bad}"
        );
    }
    // Both are on 5824. The bucket alone cannot choose a reading.
    assert!(has("5824", true, "鸬鹚") && has("5824", true, "屡次"));
    assert!(!has("luci", false, "屡次") && !has("lvci", false, "鸬鹚"));
    assert!(!has("582'4", true, "鸬鹚"));
    for key in ["x'ian", "xia'n", "xi''an", "'xian", "xa", "xianm", "西安"] {
        assert!(!has(key, false, "西安"), "{key}");
    }
    for (key, starts) in [("xian", 0b101), ("xi'an", 0b1001), ("xi'an'", 0b1001)] {
        let hits = table.lookup(key, false);
        assert_eq!(
            hits.iter().find(|h| h.text == "西安").unwrap().starts,
            starts
        );
        assert!(hits.windows(2).all(|pair| pair[0].weight >= pair[1].weight));
    }
    // Letter inputs follow displayed cuts. An already attested pair
    // cannot be demoted by another join, nor can a join cross a separator.
    let starts = 1 | 1 << 2 | 1 << 5 | 1 << 7 | 1 << 10;
    let pairs = table.compounds("yidaosuzhushe", false, starts, "已到速注射");
    assert_eq!(pairs[0].text, "胰岛素注射");
    assert_eq!(pairs[0].starts, starts);
    let alternatives = table.compounds("yidaosuzhushe", false, starts, &pairs[0].text);
    assert!(alternatives.first().is_none_or(|c| !c.confirmed));
    assert!(alternatives.iter().all(|c| c.text != pairs[0].text));
    assert!(table
        .compounds("yidaosu'zhushe", false, starts, "已到速注射")
        .is_empty());
}

#[test]
fn compact_lookup_reuses_the_open_file_and_checks_each_read() {
    let temp = std::env::temp_dir().join(format!("prelude-exact-{}.bin", std::process::id()));
    let mut source = File::options()
        .read(true)
        .write(true)
        .create_new(true)
        .open(&temp)
        .unwrap();
    std::io::copy(&mut File::open(shipped()).unwrap(), &mut source).unwrap();
    let table = ExactWords::load(&temp, true).unwrap();
    let resident = ExactWords::load(&temp, false).unwrap();
    for (reading, nine) in [
        ("yuyinzhuanwenzi", false),
        ("xi'an", false),
        ("5824", true),
        ("luewei", false),
    ] {
        assert_eq!(table.lookup(reading, nine), resident.lookup(reading, nine));
    }
    // A truncated file must not invalidate the in-memory tables or
    // leak a partially decoded bucket to another composition.
    source.set_len(12).unwrap();
    assert!(table.lookup("5824", true).is_empty());
    assert!(!resident.lookup("5824", true).is_empty());
    drop(table);
    drop(source);
    std::fs::remove_file(temp).unwrap();
}

#[test]
fn corrupt_index_is_rejected_before_use() {
    let mut bytes = fs::read(shipped()).unwrap();
    assert!(TermIndex::parse(bytes[..12].to_vec()).is_err());
    *bytes.last_mut().unwrap() ^= 1;
    assert!(TermIndex::parse(bytes.clone()).is_err());
    // Also exercise internal bounds independently of the checksum.
    let len = bytes.len();
    bytes[len - 2..].copy_from_slice(&u16::MAX.to_be_bytes());
    let crc = crc32(&bytes[12..]);
    bytes[8..12].copy_from_slice(&crc.to_be_bytes());
    assert!(TermIndex::parse(bytes).is_err());
}
