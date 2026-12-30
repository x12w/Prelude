use shurufa_engine::{ffi::*, review::eligible, Engine, Source};
use std::ffi::{c_char, CStr, CString};
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};

struct Data(PathBuf);
impl Data {
    fn new() -> Self {
        static ID: AtomicUsize = AtomicUsize::new(0);
        let p = std::env::temp_dir().join(format!(
            "prelude-test-{}-{}",
            std::process::id(),
            ID.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&p).unwrap();
        fs::write(p.join("lexicon.tsv"),"的\tde\t49000\n是\tshi\t43000\n到\tdao\t14000\n你\tni\t98000\n明天\tming tian\t98000\n被\tbei\t91000\n北\tbei\t63000\n背\tbei\t51000\n北京\tbei jing\t40000\n背景\tbei jing\t32000\n京\tjing\t4500\n人工\tren gong\t12000\n智能\tzhi neng\t9000\n我\two\t130000\n").unwrap();
        fs::write(p.join("bigram.tsv"), "北京\t的\t1\n").unwrap();
        Self(p)
    }
    fn engine(&self) -> Engine {
        Engine::open(&self.0).unwrap()
    }
}
impl Drop for Data {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[test]
fn optional_vocabularies_and_expanded_readings() {
    let dir = Data::new();
    fs::write(
        dir.0.join("common.tsv"),
        "被\tbei\t100\n贻贝\tyi bei\t350\n",
    )
    .unwrap();
    fs::write(dir.0.join("rare.tsv"), "bei\t钡 褙\nbei jing\t背静\n").unwrap();
    fs::copy(
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../prediction/exact-zh.bin"),
        dir.0.join("exact-zh.bin"),
    )
    .unwrap();
    let mut file = fs::OpenOptions::new()
        .append(true)
        .open(dir.0.join("lexicon.tsv"))
        .unwrap();
    use std::io::Write;
    file.write_all("柠\tning\t35\n檬\tmeng\t30\n酸\tsuan\t700\n钠\tna\t40\n宁\tning\t9000\n梦\tmeng\t8000\n算\tsuan\t7000\n那\tna\t6000\n离子\tli zi\t4000\n".as_bytes()).unwrap();
    drop(file);
    let mut e = dir.engine();
    e.config.correction = false;
    assert_eq!(e.query("bei")[0].text, "被");
    assert!(e
        .query("yibei")
        .iter()
        .any(|c| c.text == "贻贝" && c.consumed == 5));
    let code = "ning'meng'suan'na";
    let row = e.query(code);
    let item = row.iter().take(9).find(|c| c.text == "柠檬酸钠").unwrap();
    assert_eq!(e.select(code, item).commit.as_deref(), Some("柠檬酸钠"));
    e.config.max_candidates = 2;
    let normal = e.query("beijing");
    assert_eq!(normal.len(), 2);
    let expanded = e.query_expanded("beijing");
    assert_eq!(expanded[0].text, normal[0].text);
    assert!(expanded.iter().all(|c| c.text != "背静"));
    for word in ["被", "背", "北", "钡", "褙"] {
        assert_eq!(
            expanded
                .iter()
                .filter(|c| c.consumed == 3 && c.text == word)
                .count(),
            1
        );
    }
    let expanded = e.query_expanded("beilizi");
    let rare = expanded
        .iter()
        .find(|c| c.text == "钡" && c.consumed == 3)
        .unwrap();
    let picked = e.select("beilizi", rare);
    assert_eq!(picked.remaining, "lizi");
    assert!(picked.commit.is_none());
    let last = e
        .query(&picked.remaining)
        .into_iter()
        .find(|c| c.text == "离子")
        .unwrap();
    assert_eq!(e.select("lizi", &last).commit.as_deref(), Some("钡离子"));
}

#[test]
fn ffi_expanded_characters_keep_the_selected_boundary() {
    let dir = Data::new();
    fs::write(dir.0.join("rare.tsv"), "bei\t褙\n").unwrap();
    let path = CString::new(dir.0.to_str().unwrap()).unwrap();
    let input = CString::new("bei'jing").unwrap();
    unsafe {
        let h = shurufa_open(path.as_ptr());
        let row = take(shurufa_query_expanded(h, input.as_ptr()));
        let i = row.lines().position(|s| s == "褙\t3").unwrap();
        let mut committed = std::ptr::null_mut();
        assert_eq!(take(shurufa_select(h, i as i32, &mut committed)), "jing");
        assert!(committed.is_null());
        shurufa_close(h);
    }
}

#[test]
fn full_ue_spelling_is_not_a_correction() {
    let data = Data::new();
    fs::write(
        data.0.join("lexicon.tsv"),
        "虐\tnve\t500\n略\tlve\t400\n虐待\tnve dai\t900\n攻略\tgong lve\t850\n女儿\tnu er\t800\n绿萼\tlu e\t10\n",
    )
    .unwrap();
    let mut e = data.engine();
    e.config.correction = false;
    for prefix in ["nu", "lu"] {
        let index = usize::from(b'e' - b'a');
        assert!(e.next_letter_prior(prefix)[index] > e.next_letter_prior("")[index]);
    }
    for (input, word) in [
        ("nue", "虐"),
        ("nve", "虐"),
        ("lue", "略"),
        ("lve", "略"),
        ("nuedai", "虐待"),
        ("gonglue", "攻略"),
        ("nuer", "女儿"),
        ("lu'e", "绿萼"),
    ] {
        let best = &e.query(input)[0];
        assert_eq!(best.text, word, "{input}");
        assert_eq!(best.consumed, input.len());
    }
}

#[test]
fn sentence_prefixes_leave_exact_keystrokes_for_next_selection() {
    let data = Data::new();
    for (code, rest) in [
        ("beijingrengongzhineng", "zhineng"),
        ("bei'jing'ren'gong'zhi'neng", "zhi'neng"),
        ("bjrgzn", "zn"),
    ] {
        let mut e = data.engine();
        e.config.correction = false;
        let row = e.query(code);
        assert_eq!(row[0].text, "北京人工智能");
        let c = row.iter().take(10).find(|c| c.text == "北京人工").unwrap();
        let step = e.select(code, c);
        assert!(step.commit.is_none());
        assert_eq!(step.remaining, rest);
        let end = e.query(rest);
        let result = e.select(rest, &end[0]);
        assert_eq!(result.commit.as_deref(), Some("北京人工智能"));
    }
}

#[test]
fn frequent_alternatives_are_selectable_before_the_sentence_tail() {
    let data = Data::new();
    fs::write(
        data.0.join("lexicon.tsv"),
        concat!(
            "是\tshi\t90000\n时\tshi\t7300\n事\tshi\t6500\n",
            "间\tjian\t7200\n上\tshang\t37000\n",
            "时间\tshi jian\t68000\n事件\tshi jian\t12000\n实践\tshi jian\t6000\n",
            "时间上\tshi jian shang\t110000\n时间伤\tshi jian shang\t80000\n",
            "世间上\tshi jian shang\t73000\n事件上\tshi jian shang\t64000\n",
            "实践上\tshi jian shang\t63000\n时间尚\tshi jian shang\t61000\n",
        ),
    )
    .unwrap();
    for (keys, prefix, tail) in [
        ("shijianshang", "是", "jianshang"),
        ("shi'jian'shang", "事件", "shang"),
        ("sjs", "事件", "s"),
    ] {
        let mut e = data.engine();
        e.config.correction = false;
        let row = e.query(keys);
        assert_eq!(row[0].text, "时间上");
        let item = row.iter().take(10).find(|c| c.text == prefix).unwrap();
        assert_eq!(row.iter().filter(|c| c.text == prefix).count(), 1);
        let step = e.select(keys, item);
        assert!(step.commit.is_none());
        assert_eq!(step.remaining, tail);
    }
}

#[test]
fn complete_and_predict() {
    let data = Data::new();
    let mut e = data.engine();
    e.config.correction = false;
    assert_eq!(e.query("")[0].text, "我");
    assert!(e.query("1234").is_empty());
    assert!(e
        .query("beijing")
        .iter()
        .any(|c| c.text == "北京" && c.consumed == 7));
    assert!(e.query("bj").iter().any(|c| c.text == "北京"));
    assert!(e.query("shengchengshi").iter().any(|c| c.text == "生成式"));
    let typed = e.query("bei");
    assert_eq!(typed[0].text, "被");
    assert_eq!(typed[3].source, Source::Completion);
    assert_eq!(typed[3].text, "北京");
    assert_eq!(e.select("bei", &typed[3]).commit.unwrap(), "北京");
    assert!(e.select("bei", &typed[3]).commit.is_none());
    e.set_context("人工");
    let p = e.predict_next(8);
    assert_eq!(p[0].text, "智能");
    assert_eq!(e.select("", &p[0]).commit.unwrap(), "智能");
    assert_eq!(e.context(), "人工智能");
    assert!(e.select("", &p[0]).commit.is_none());
    e.set_context("我想喝");
    let p = e.predict_next(3);
    assert_eq!(p[0].text, "咖啡");
    e.set_context("新句。");
    assert!(e.select("", &p[0]).commit.is_none());
    e.config.offer_starters = false;
    assert!(e.query("").is_empty());
    e.set_context("人工");
    e.config.offer_next = false;
    assert!(e.predict_next(8).is_empty());
    e.config.offer_completions = false;
    assert!(e
        .query("bei")
        .iter()
        .all(|c| c.source != Source::Completion));
}

#[test]
fn identical_rows_need_separate_consent_and_revocation() {
    let data = Data::new();
    let state = data.0.join("state.tsv");
    let export = data.0.join("selected.txt");
    let mut e = data.engine();
    for _ in 0..2 {
        e.set_context("");
        let c = e
            .query("beijing")
            .into_iter()
            .find(|c| c.text == "北京")
            .unwrap();
        e.select("beijing", &c);
    }
    e.user.learn_sentence("验证密码");
    e.user.learn_sentence("新用户008");
    e.user.learn_sentence("人工智能");
    let rows: Vec<_> = e.user.history.reviewable().cloned().collect();
    assert_eq!(rows.len(), 3);
    e.set_context("");
    assert_eq!(e.query("")[0].text, "我");
    e.export_history(&export).unwrap();
    assert_eq!(fs::read_to_string(&export).unwrap(), "");
    assert!(e.review_history(&rows[1], true));
    assert!(!e.review_history(&rows[1], true));
    assert!(e.user.history.reviewable().nth(1).unwrap().approved());
    assert!(!e.user.history.reviewable().nth(2).unwrap().approved());
    e.export_history(&export).unwrap();
    assert_eq!(fs::read_to_string(&export).unwrap(), "北京");
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            fs::metadata(&export).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }
    assert_eq!(e.query("")[0].text, "北京");
    e.save_user(&state).unwrap();
    e.load_user(&state).unwrap();
    assert!(!e.review_history(&rows[2], true));
    assert_eq!(e.query("")[0].text, "北京");
    let active = e
        .user
        .history
        .reviewable()
        .find(|r| r.approved())
        .unwrap()
        .clone();
    e.set_privacy(true);
    assert!(e.export_history(&export).is_err());
    assert!(e.query("").is_empty());
    assert!(!e.review_history(&active, false));
    assert!(e
        .query("bei")
        .iter()
        .all(|c| c.source != Source::Completion));
    e.set_privacy(false);
    assert!(e.review_history(&active, false));
    assert_eq!(e.query("")[0].text, "我");
    e.export_history(&export).unwrap();
    assert_eq!(fs::read_to_string(&export).unwrap(), "");
}

#[test]
fn filters_and_eviction() {
    for s in [
        "",
        "一",
        "张三@公司",
        "有验证码",
        "我的住址",
        "一二三",
        "啊啊啊",
        "1234",
        "有\n换行",
    ] {
        assert!(!eligible(s));
    }
    assert!(eligible("明天开会"));
    let data = Data::new();
    let mut e = data.engine();
    e.user.max_history = 1;
    e.user.learn_sentence("学习汉语");
    let row = e.user.history.reviewable().next().unwrap().clone();
    assert!(e.review_history(&row, true));
    e.user.learn_sentence("学习汉语");
    assert!(!e.review_history(&row, true));
    assert!(!e.user.history.reviewable().next().unwrap().approved());
    let path = data.0.join("approved.txt");
    e.export_history(&path).unwrap();
    assert!(fs::read(path).unwrap().is_empty());
}

unsafe fn take(p: *mut c_char) -> String {
    assert!(!p.is_null());
    let t = CStr::from_ptr(p).to_str().unwrap().to_owned();
    shurufa_free_string(p);
    t
}

#[test]
fn ffi_selects_predictions_once_and_drops_stale_results() {
    let dir = Data::new();
    let path = CString::new(dir.0.to_str().unwrap()).unwrap();
    let ctx = CString::new("人工").unwrap();
    unsafe {
        let h = shurufa_open(path.as_ptr());
        assert!(!h.is_null());
        shurufa_set_context(h, ctx.as_ptr());
        assert!(take(shurufa_predict(h, 4)).starts_with("智能\t0"));
        let mut committed = std::ptr::null_mut();
        assert_eq!(take(shurufa_select(h, 0, &mut committed)), "");
        assert_eq!(take(committed), "智能");
        take(shurufa_select(h, 0, &mut committed));
        assert!(committed.is_null());
        take(shurufa_predict(h, 4));
        shurufa_set_context(h, ctx.as_ptr());
        take(shurufa_select(h, 0, &mut committed));
        assert!(committed.is_null());
        take(shurufa_predict(h, 4));
        shurufa_set_privacy(h, 1);
        take(shurufa_select(h, 0, &mut committed));
        assert!(committed.is_null());
        assert_eq!(take(shurufa_predict(h, 4)), "");
        shurufa_close(h);
    }
}

#[test]
fn demo_picks_a_character_on_the_requested_page() {
    use std::io::Write;
    use std::process::{Command, Stdio};

    let dir = Data::new();
    fs::write(
        dir.0.join("rare.tsv"),
        "bei\t钡 褙 杯 碑 悲 贝 悖 备 倍 辈 埤 惫 呗 蓓 卑 陂 碚\n",
    )
    .unwrap();
    let engine = dir.engine();
    let row = engine.query_expanded("beijing");
    let index = row
        .iter()
        .position(|c| c.text == "碚" && c.consumed == 3)
        .unwrap();
    assert!(index >= 9);
    let page = index / 9 + 1;
    let key = index % 9 + 1;
    let mut child = Command::new(env!("CARGO_BIN_EXE_demo"))
        .arg(&dir.0)
        .arg(dir.0.join("demo-state.tsv"))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    writeln!(
        child.stdin.take().unwrap(),
        "beijing\n:more {page}\n{key}\n1\n:q"
    )
    .unwrap();
    let result = child.wait_with_output().unwrap();
    let text = String::from_utf8(result.stdout).unwrap();
    assert!(result.status.success(), "{text}");
    assert!(text.contains(&format!("{key}.碚[bei]")), "{text}");
    assert!(text.contains("上屏：碚京"), "{text}");
}
