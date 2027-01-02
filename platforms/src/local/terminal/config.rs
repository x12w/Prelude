//! Settings in a terminal, without a graphical session. The same options, in
//! the same files and under the same names as in the desktop window.
use super::{
    keys::{Action, Keys},
    look::{self, Layout, Look, Preset, Probe, Style, PRESETS},
    screen::{clip, tail, visible, width, Screen},
    tty,
};
use crate::settings::{self, Settings};
use crate::theme::Theme;
use shurufa_engine::native::key;
use std::{
    collections::HashMap,
    env,
    io::{self, Read, Write},
    path::PathBuf,
    process::{Child, Command, Stdio},
    time::SystemTime,
};
use unicode_width::UnicodeWidthChar;

/// Titles as in the desktop window. Its handwriting and guide need a pointer
/// or a picture. Terminal settings use the shared desktop profile.
const PAGES: [&str; 9] = [
    "终端外观",
    "输入设置",
    "语言与切换",
    "预测引擎",
    "短语与记录",
    "语言包与词库",
    "输入工具",
    "键盘外观",
    "系统与快捷键",
];

const LANGUAGES: [(&str, &str); 10] = [
    ("简体中文", "简体中文"),
    ("English", "英语"),
    ("日本語", "日语"),
    ("한국어", "韩语"),
    ("Español", "西班牙语"),
    ("Français", "法语"),
    ("Deutsch", "德语"),
    ("Português", "葡萄牙语"),
    ("Русский", "俄语"),
    ("跟随系统", "跟随系统"),
];

/// Code, title, and what it stands for.
const METHODS: [(&str, &str, &str); 10] = [
    ("pinyin", "全键拼音", "中文"),
    ("wubi", "五笔 86", "中文"),
    ("en", "英文预测", "英语"),
    ("ja", "日本語", "日语 · 罗马字"),
    ("ko", "한국어", "韩语 · 两套式"),
    ("es", "Español", "西班牙语"),
    ("fr", "Français", "法语"),
    ("de", "Deutsch", "德语"),
    ("pt", "Português", "葡萄牙语"),
    ("ru", "Русский", "俄语 · ЙЦУКЕН"),
];

const LIMITS: [(&str, &str); 7] = [
    ("context", "不读取光标前的文字"),
    ("learn", "不记录或使用选词习惯"),
    ("phrases", "不使用个人短语"),
    ("interests", "不使用兴趣词库"),
    ("emoji", "不推荐表情"),
    ("symbols", "不推荐符号"),
    ("wordPack", "不使用个人词库"),
];

#[derive(Clone)]
enum View {
    Page,
    Method(&'static str),
    Limits(&'static str),
    /// Which method a new phrase is for.
    Kinds,
    /// `phrases` or `history`.
    Table(&'static str),
    Entry(&'static str, [String; 3], bool),
    /// `languages` or `interests`.
    Packs(&'static str),
    Pack(&'static str, String),
    Choose(String, Vec<(i32, String)>),
    DesktopStyles,
    Presets,
    Styles,
    Colors,
    Extensions,
    Sure(String, Box<Act>),
    Ask(Ask, String),
}

#[derive(Clone)]
enum Ask {
    Code(&'static str),
    Phrase(&'static str, String),
    Import(&'static str),
    Export(&'static str),
    Model,
    Extension,
}

#[derive(Clone)]
enum Act {
    /// A heading, or something to read.
    None,
    Flip(String),
    /// Left and right step through the values.
    Step(String, Vec<(i32, String)>),
    Open(View),
    Set(String, i32),
    Look(Look),
    Layout,
    /// Operation, its arguments, and what to say afterwards.
    Edit(String, [String; 3], &'static str),
    /// Arguments of `prelude-settings`, which has the network access.
    Job(Vec<String>, &'static str),
}

#[derive(Clone)]
enum Field {
    None,
    Switch(bool),
    /// One of several. The present one is marked.
    Radio(bool),
    Text(String),
    /// Something to read, in as many rows as it needs.
    Note,
}

struct Item {
    label: String,
    note: String,
    alias: &'static str,
    field: Field,
    act: Act,
    on: bool,
}

struct Level {
    view: View,
    title: String,
    at: usize,
    top: usize,
    query: String,
    searching: bool,
}

struct Job {
    child: Child,
    english: bool,
}

struct App {
    screen: Screen,
    settings: Settings,
    values: HashMap<String, i32>,
    methods: Vec<settings::Method>,
    locale: i32,
    look: Look,
    page: usize,
    levels: Vec<Level>,
    items: Vec<Item>,
    message: String,
    job: Option<Job>,
    stamp: Stamp,
    quit: bool,
    /// Rows of the last drawing, for the mouse: first row, then item numbers.
    hits: (usize, Vec<usize>),
    side: usize,
    /// Columns of the items. Long texts are broken for it.
    cells: usize,
}

type Stamp = (
    Vec<Option<(SystemTime, u64, u64)>>,
    Option<(SystemTime, u64, u64)>,
);

/// The alternate screen with mouse clicks and bracketed paste.
struct Full;

impl Full {
    fn open() -> io::Result<Self> {
        let mut out = io::stdout().lock();
        out.write_all(b"\x1b[?1049h\x1b[?25l\x1b[?2004h\x1b[?1000h\x1b[?1006h\x1b[2J")?;
        out.flush()?;
        Ok(Self)
    }
}

impl Drop for Full {
    fn drop(&mut self) {
        let mut out = io::stdout().lock();
        let _ = out.write_all(
            b"\x1b[0m\x1b[2J\x1b[H\x1b[?1006l\x1b[?1000l\x1b[?2004l\x1b[?25h\x1b[?1049l",
        );
        let _ = out.flush();
    }
}

pub fn run(ascii: bool) -> io::Result<()> {
    let settings = Settings::open()?;
    let look = Look::saved().unwrap_or_default();
    let values = settings.values()?;
    let raw = tty::Raw::enter(true)?;
    let mut probe = Probe::ask(&mut io::stdout().lock())?;
    let screen = Screen::new(ascii, look, Default::default(), &probe);
    let mut app = App::new(screen, settings, values)?;
    let full = Full::open()?;
    let result = app.serve(&mut probe);
    drop(full);
    drop(raw);
    if let Some(job) = &mut app.job {
        // An update is verified as a whole before it replaces anything.
        let _ = job.child.kill();
        let _ = job.child.wait();
    }
    result
}

fn item(label: impl Into<String>, note: impl Into<String>, field: Field, act: Act) -> Item {
    Item {
        label: label.into(),
        note: note.into(),
        alias: "",
        field,
        act,
        on: true,
    }
}

impl App {
    fn new(screen: Screen, settings: Settings, values: HashMap<String, i32>) -> io::Result<Self> {
        let mut app = Self {
            look: screen.look,
            stamp: (settings.stamp(), look::stamp()),
            methods: settings.methods()?,
            screen,
            settings,
            values,
            locale: 0,
            page: 0,
            levels: vec![],
            items: vec![],
            message: String::new(),
            job: None,
            quit: false,
            hits: (0, vec![]),
            side: 0,
            cells: 60,
        };
        app.relabel();
        app.show(0);
        Ok(app)
    }

    /// A console without a Chinese font gets the English names.
    fn relabel(&mut self) {
        self.locale = match settings::locale(self.get("uiLanguage")) {
            _ if self.screen.ascii => 1,
            n => n,
        };
    }

    fn serve(&mut self, probe: &mut Probe) -> io::Result<()> {
        let mut keys = Keys::default();
        let mut queue = std::mem::take(&mut probe.typed);
        let mut dirty = true;
        while tty::stopped() == 0 && !self.quit {
            // A slow terminal answers only now. Its words are not keys.
            if !probe.late.is_empty() && !queue.is_empty() {
                probe.sort(&mut queue);
                self.screen.dark = probe.dark;
                self.screen.wide = probe.wide;
                dirty = true;
            }
            let started = |w: &[u8]| w == b"\x1b]";
            let partial = queue.windows(2).position(started);
            let held = partial.map_or_else(Vec::new, |at| queue.split_off(at));
            for byte in std::mem::replace(&mut queue, held) {
                if let Some(action) = keys.push(byte) {
                    self.take(action);
                    dirty = true;
                }
            }
            if self.quit {
                break;
            }
            dirty |= tty::resized() | self.follow();
            if dirty {
                let size = tty::size();
                let rows = self.draw(size.ws_col.into(), size.ws_row.into());
                paint(&rows)?;
                dirty = false;
            }
            let mut fds = [libc::pollfd {
                fd: 0,
                events: libc::POLLIN,
                revents: 0,
            }];
            let escaping = keys.waiting_for_escape();
            tty::poll(&mut fds, if escaping { 50 } else { 250 })?;
            if fds[0].revents & libc::POLLIN != 0 {
                let mut buffer = [0; 1024];
                let n = tty::read(&mut buffer)?;
                if n == 0 {
                    break;
                }
                queue.extend_from_slice(&buffer[..n]);
            } else if fds[0].revents != 0 {
                break;
            } else if escaping {
                if let Some(action) = keys.timed_out() {
                    self.take(action);
                    dirty = true;
                }
            }
        }
        Ok(())
    }

    /// Changes from the desktop window or another terminal, and the end of a
    /// download.
    fn follow(&mut self) -> bool {
        let mut changed = false;
        if let Some(job) = &mut self.job {
            if let Ok(Some(status)) = job.child.try_wait() {
                let mut text = String::new();
                let mut errors = String::new();
                if let Some(out) = &mut job.child.stdout {
                    let _ = out.take(4096).read_to_string(&mut text);
                }
                if let Some(out) = &mut job.child.stderr {
                    let _ = out.take(4096).read_to_string(&mut errors);
                }
                self.message = if status.success() && job.english {
                    self.show_text(&text.trim().replace('\n', " · "))
                } else if status.success() {
                    self.t("已核验并刷新本地资源")
                } else if errors.contains("404") {
                    self.t("此频道暂未提供目录，请切换频道后重试")
                } else {
                    let detail = self.show_text(errors.lines().last().unwrap_or(""));
                    format!("{}  {detail}", self.t("操作未完成，请检查文件和权限。"))
                };
                self.job = None;
                self.reload();
                changed = true;
            }
        }
        if self.stamp != (self.settings.stamp(), look::stamp()) {
            self.reload();
            changed = true;
        }
        changed
    }

    fn reload(&mut self) {
        self.stamp = (self.settings.stamp(), look::stamp());
        match (self.settings.values(), self.settings.methods()) {
            (Ok(values), Ok(methods)) => {
                self.values = values;
                self.methods = methods;
                self.relabel();
            }
            _ => self.message = self.t("无法读取设置或模型文件，已保留原文件。"),
        }
        match Look::saved() {
            Ok(look) => self.look = look,
            Err(e) => self.message = format!("tui.json: {e}"),
        }
        self.rebuild();
    }

    fn t(&self, key: &str) -> String {
        let text = settings::label(self.locale, key);
        if self.screen.ascii {
            plain(text)
        } else if self.screen.wide {
            text.replace('·', "-")
        } else {
            text.into()
        }
    }

    /// Text from a file, never a label of this program.
    fn show_text(&self, text: &str) -> String {
        if self.screen.ascii {
            self.screen.display(&plain(text))
        } else {
            self.screen.display(text)
        }
    }

    fn get(&self, key: &str) -> i32 {
        self.values.get(key).copied().unwrap_or(0)
    }

    fn on(&self, key: &str) -> bool {
        self.get(key) == 1
    }

    fn method(&self, code: &str) -> String {
        let Some(m) = METHODS.iter().find(|m| m.0 == code) else {
            return self.show_text(code);
        };
        // Most names are not in ASCII. The language is.
        self.t(if self.screen.ascii && m.0 != "pinyin" && m.0 != "wubi" {
            m.2
        } else {
            m.1
        })
    }

    fn level(&mut self) -> &mut Level {
        self.levels.last_mut().expect("the page")
    }

    fn show(&mut self, page: usize) {
        self.page = page;
        self.levels.clear();
        let title = self.t(PAGES[page]);
        self.open(View::Page, title);
    }

    fn open(&mut self, view: View, title: String) {
        self.levels.push(Level {
            view,
            title,
            at: 0,
            top: 0,
            query: String::new(),
            searching: false,
        });
        self.rebuild();
        // Start at what is chosen now.
        let now = |i: &Item| matches!(i.field, Field::Radio(true));
        let at = self.items.iter().position(now);
        if let Some(at) = at.filter(|_| self.levels.len() > 1) {
            self.level().at = at;
        }
    }

    fn back(&mut self) {
        if self.levels.len() > 1 {
            self.levels.pop();
            self.rebuild();
        }
    }

    // ---- What is on a page

    fn switch(&self, key: &str, label: &str, note: &str) -> Item {
        let on = self.on(key);
        item(
            self.t(label),
            self.t(note),
            Field::Switch(on),
            Act::Flip(key.into()),
        )
    }

    fn step(&self, key: &str, label: &str, note: &str, values: &[(i32, &str)]) -> Item {
        let values: Vec<_> = values.iter().map(|v| (v.0, self.t(v.1))).collect();
        let now = values.iter().find(|v| v.0 == self.get(key));
        let text = now.map_or_else(|| self.get(key).to_string(), |v| v.1.clone());
        item(
            self.t(label),
            self.t(note),
            Field::Text(text),
            Act::Step(key.into(), values),
        )
    }

    fn range(&self, key: &str, label: &str, note: &str, range: (i32, i32), unit: &str) -> Item {
        let text = |n: i32| format!("{n}{}", self.t(unit));
        let values = (range.0..=range.1).map(|n| (n, text(n))).collect();
        item(
            self.t(label),
            self.t(note),
            Field::Text(text(self.get(key))),
            Act::Step(key.into(), values),
        )
    }

    fn head(&self, label: &str) -> Item {
        item(self.t(label), "", Field::None, Act::None)
    }

    fn text(&self, label: &str) -> Item {
        item(self.t(label), "", Field::Note, Act::None)
    }

    fn link(&self, label: &str, note: &str, value: String, view: View) -> Item {
        item(
            self.t(label),
            self.t(note),
            Field::Text(value),
            Act::Open(view),
        )
    }

    fn button(&self, label: &str, note: &str, act: Act) -> Item {
        item(self.t(label), self.t(note), Field::None, act)
    }

    fn edit(&self, op: &str, a: &str, b: &str, c: &str, done: &'static str) -> Act {
        Act::Edit(op.into(), [a.into(), b.into(), c.into()], done)
    }

    fn sure(&self, text: &str, act: Act) -> Act {
        Act::Open(View::Sure(self.t(text), Box::new(act)))
    }

    fn rebuild(&mut self) {
        let level = self.levels.last().expect("the page");
        let mut items: Vec<Item> = match &level.view {
            View::Page => match self.page {
                0 => self.terminal(),
                1 => self.input(),
                2 => self.languages(),
                3 => self.prediction(),
                4 => self.personal(),
                5 => self.resources(),
                6 => self.tools(),
                7 => self.appearance(),
                _ => self.system(),
            },
            View::Method(code) => self.method_items(code),
            View::Limits(code) => self.limits(code),
            View::Kinds => self.kinds(),
            View::Table(name) => self.table(name),
            View::Entry(table, row, approved) => self.entry(table, row, *approved),
            View::Packs(family) => self.packs(family),
            View::Pack(family, id) => self.pack(family, id),
            View::Choose(key, values) => values
                .iter()
                .map(|(n, text)| {
                    let now = Field::Radio(self.get(key) == *n);
                    item(text.clone(), "", now, Act::Set(key.clone(), *n))
                })
                .collect(),
            View::Presets => self.presets(),
            View::Styles => Style::ALL
                .iter()
                .map(|&(style, id, name)| {
                    let look = Look { style, ..self.look };
                    let now = Field::Radio(self.look.style == style);
                    item(self.t(name), id, now, Act::Look(look))
                })
                .collect(),
            View::DesktopStyles | View::Colors => self.colors(&level.view),
            View::Extensions => self.extensions(),
            View::Sure(text, act) => vec![
                item(text.clone(), "", Field::Note, Act::None),
                self.button("取消", "", Act::Open(View::Page)),
                item(self.t("确认"), "", Field::None, (**act).clone()),
            ],
            View::Ask(..) => vec![],
        };
        if items.iter().any(|i| matches!(i.field, Field::Note)) {
            let split = |i: Item| match i.field {
                Field::Note => wrap(&i.label, self.cells.saturating_sub(4))
                    .into_iter()
                    .map(|row| item(row, "", Field::Note, Act::None))
                    .collect(),
                _ => vec![i],
            };
            items = items.into_iter().flat_map(split).collect();
        }
        // A heading stands apart from what is above it.
        let heading = |i: &Item| matches!((&i.act, &i.field), (Act::None, Field::None));
        for n in (1..items.len()).rev() {
            if heading(&items[n]) && !items[n].label.is_empty() {
                items.insert(n, self.head(""));
            }
        }
        if !level.query.is_empty() {
            let query = level.query.to_lowercase();
            items.retain(|i| {
                let text = format!("{} {}", i.label, i.note).to_lowercase();
                !matches!(i.act, Act::None) && (text.contains(&query) || i.alias.contains(&query))
            });
        }
        self.items = items;
        let last = self.items.len().saturating_sub(1);
        let at = level.at.min(last);
        let usable = |n: &usize| !matches!(self.items[*n].act, Act::None);
        let at = (at..self.items.len())
            .find(usable)
            .or_else(|| (0..at).rev().find(usable));
        self.level().at = at.unwrap_or(0);
    }

    fn terminal(&self) -> Vec<Item> {
        let preset = self.look.preset();
        let preset = preset.map_or_else(|| self.t("自定义"), |p| self.t(p.name()));
        let layout = Layout::ALL.iter().find(|l| l.0 == self.look.layout);
        let colors = match self.look.colors {
            None => self.t("跟随桌面设置"),
            Some(theme) => self.look_name(theme.look),
        };
        vec![
            self.link(
                "风格预设",
                "外形、配色和排列搭配好的成套外观，移动时即时预览",
                preset,
                View::Presets,
            ),
            self.link("外形", "", self.t(self.look.style.names().1), View::Styles),
            self.link(
                "配色",
                "与桌面共用 92 套配色，也可以跟随桌面设置",
                colors,
                View::Colors,
            ),
            item(
                self.t("排列方式"),
                "",
                Field::Text(layout.map_or_else(String::new, |l| self.t(l.2))),
                Act::Layout,
            ),
            self.head(""),
            self.text("只影响终端里的候选框，已打开的终端会立即更新。"),
            self.switch(
                "tui.enabled",
                "自动启用终端输入",
                "新开的本地终端和窗格自动使用 TUI",
            ),
            self.text("Ctrl + 空格 切换中文，Ctrl + ] 备用。"),
        ]
    }

    fn look_name(&self, look: i32) -> String {
        let name = Theme::names().nth(look as usize);
        name.map_or_else(String::new, |n| self.t(n.1))
    }

    fn presets(&self) -> Vec<Item> {
        let row = |p: &Preset| {
            let look = p.look();
            // Show the actual direction even when both layout and palette
            // follow the desktop. The preset still stores an automatic layout.
            let vertical = look.layout.vertical(self.on("desk.vertical"));
            let note = format!(
                "{} · {} · {}",
                self.t(look.style.names().1),
                look.colors
                    .map_or_else(|| self.t("跟随桌面设置"), |c| self.look_name(c.look)),
                self.t(if vertical { "竖排" } else { "横排" }),
            );
            let note = if self.screen.ascii {
                plain(&note)
            } else {
                note
            };
            let now = Field::Radio(look == self.look);
            let mut choice = item(self.t(p.name()), note, now, Act::Look(look));
            choice.alias = p.id;
            choice
        };
        let group = |(name, all): &(&str, &[Preset])| {
            let head = self.head(name);
            std::iter::once(head)
                .chain(all.iter().map(row))
                .collect::<Vec<_>>()
        };
        PRESETS.iter().flat_map(group).collect()
    }

    fn colors(&self, view: &View) -> Vec<Item> {
        let mut items = Vec::new();
        let now = self.look.colors.map(|c| c.look);
        if matches!(view, View::Colors) {
            items.push(item(
                self.t("跟随桌面设置"),
                "auto",
                Field::Radio(now.is_none()),
                Act::Look(Look {
                    colors: None,
                    ..self.look
                }),
            ));
        }
        for (n, (id, name)) in Theme::names().enumerate() {
            if let Some(group) = Theme::heading(n) {
                items.push(self.head(group));
            }
            let n = n as i32;
            let (selected, act) = if matches!(view, View::DesktopStyles) {
                (
                    self.get("desk.style") == n,
                    Act::Set("desk.style".into(), n),
                )
            } else {
                let look = Look {
                    colors: Theme::named(id),
                    ..self.look
                };
                (now == Some(n), Act::Look(look))
            };
            // Keep the ASCII identifier searchable without an input method.
            items.push(item(self.t(name), id, Field::Radio(selected), act));
        }
        items
    }

    fn input(&self) -> Vec<Item> {
        let exits = [(0, "选首项"), (1, "留原文"), (2, "舍弃")];
        vec![
            self.switch("private", "隐私模式", "不读取光标前的文字，不使用个人短语"),
            self.head("未完成的输入"),
            self.switch(
                "panelPreedit",
                "仅在候选栏显示原始输入",
                "拼音、五笔、日语和韩语输入时，回车输入原文，空格选词",
            ),
            self.switch(
                "undoPick",
                "退格撤销选词",
                "分段选词时，先还原上一次选择的拼音",
            ),
            self.step("onSwitch", "切换输入模式时", "", &exits),
            self.step("onClose", "关闭输入法时", "", &exits),
        ]
    }

    fn languages(&self) -> Vec<Item> {
        let mut rows = vec![self.head("启用与排序")];
        for m in &self.methods {
            let Some(row) = METHODS.iter().find(|r| r.0 == m.code) else {
                continue;
            };
            let enabled = self.on(&format!("enable.{}", m.code));
            let mut state = vec![];
            if !m.installed {
                state.push(self.t("未下载"));
            } else if !enabled {
                state.push(self.t("已停用"));
            } else {
                if self.get("default") == m.id {
                    state.push(self.t("默认"));
                }
                if self.on(&format!("cycle.{}", m.code)) {
                    state.push(self.t("快捷切换"));
                }
                if state.is_empty() {
                    state.push(self.t("已启用"));
                }
            }
            rows.push(item(
                self.method(m.code),
                self.t(row.2),
                Field::Text(state.join(self.t(" · ").as_str())),
                Act::Open(View::Method(row.0)),
            ));
        }
        rows.push(self.head(""));
        rows.push(self.text(
            "停用后保留该语言的词库和选词记录。停用默认输入法时，会自动选择列表中的第一项。",
        ));
        rows
    }

    fn method_items(&self, code: &'static str) -> Vec<Item> {
        let Some(at) = self.methods.iter().position(|m| m.code == code) else {
            return vec![];
        };
        let m = &self.methods[at];
        let enable = format!("enable.{code}");
        if !m.installed {
            let note =
                "停用后保留该语言的词库和选词记录。停用默认输入法时，会自动选择列表中的第一项。";
            let mut rows = vec![self.button(
                "获取语言包",
                "中英文可离线使用，其余语言按需下载。下载后可以单独启用。",
                Act::Open(View::Packs("languages")),
            )];
            if self.on(&enable) {
                rows.push(self.switch(&enable, "启用", note));
            }
            return rows;
        }
        let mut rows = vec![self.switch(&enable, "启用", "")];
        if self.on(&enable) {
            let follows = self.methods.get(at + 1);
            let more = follows.is_some_and(|n| self.on(&format!("enable.{}", n.code)));
            let default = self.get("default") == m.id;
            rows.push(item(
                self.t("默认输入法"),
                "",
                Field::Radio(default),
                Act::Set("default".into(), m.id),
            ));
            rows.push(self.switch(
                &format!("cycle.{code}"),
                "快捷切换",
                "Ctrl + Shift + G 仅轮换快捷列表中的输入法。移出后仍能手动选用。",
            ));
            let mut up = self.button("上移", "", self.edit("move", code, "up", "", ""));
            up.on = at > 0;
            let mut down = self.button("下移", "", self.edit("move", code, "down", "", ""));
            down.on = more;
            rows.extend([up, down]);
        }
        rows.push(self.link(
            "单独设置预测",
            "默认沿用通用设置。打开下方开关可单独停用功能，不影响其他输入方式。",
            String::new(),
            View::Limits(code),
        ));
        rows
    }

    fn limits(&self, code: &str) -> Vec<Item> {
        let mut rows: Vec<_> = LIMITS
            .iter()
            .filter(|l| l.0 != "wordPack" || code == "pinyin")
            .map(|(key, label)| self.switch(&format!("skip.{code}.{key}"), label, ""))
            .collect();
        rows.push(self.button(
            "恢复通用设置",
            "只清除此输入方式的限制，已保存的短语和选词记录不会删除。",
            Act::Set(format!("inherit.{code}"), 1),
        ));
        rows
    }

    /// Personal data is out of use in the private mode.
    fn open_only(&self, mut item: Item) -> Item {
        item.on = !self.on("private");
        item
    }

    fn prediction(&self) -> Vec<Item> {
        let mut rows = vec![
            self.head("候选与上下文"),
            self.open_only(self.switch(
                "context",
                "使用光标前的文字",
                "仅在本机使用当前编辑框的上文",
            )),
            self.switch(
                "chat",
                "中文对话预测",
                "用本地模型补全口语、简拼和接续短句",
            ),
            self.switch(
                "english",
                "中文输入时推荐英语",
                "全键拼音下显示匹配的英文词",
            ),
            self.switch(
                "emoji",
                "表情候选",
                "输入 zhu 或 pig 时穿插少量相关表情",
            ),
            self.switch(
                "symbols",
                "符号候选",
                "输入 jia、dengyu 等读音，直接选择 +、= 等符号",
            ),
            self.range("pageSize", "每页候选数", "", (3, 9), ""),
            self.head("个性化预测"),
            self.open_only(self.switch(
                "learn",
                "用选词记录优化预测",
                "启用后仅在本机保存输入方式、编码、选词、改选标记、次数和时间。关闭后停止记录和使用，可在「短语与记录」删除已有数据。",
            )),
        ];
        if self.on("learn") {
            rows.push(self.open_only(self.switch(
                "adaptive",
                "跨拼法与前缀匹配",
                "用 jiagou 选过「加购」后，输入 jg 或 jiag 也能找到。关闭后只匹配相同输入码。",
            )));
            rows.push(self.open_only(self.step(
                "suggestHours",
                "近期选择优先",
                "时间范围以外的选词按使用次数和时间衰减",
                &[
                    (0, "仅频率"),
                    (1, "1 小时"),
                    (6, "6 小时"),
                    (24, "24 小时"),
                    (168, "7 天"),
                ],
            )));
        }
        rows.extend([
            self.open_only(self.switch("interests", "启用兴趣词库", "可在资源页分别启停词库")),
            self.open_only(self.switch("phrases", "使用个人短语", "")),
        ]);
        rows
    }

    fn count(&self, name: &str) -> String {
        let text = self.settings.command(&format!("{name}.list"), "", "", "");
        text.map_or_else(|_| "!".into(), |t| t.lines().count().to_string())
    }

    fn files(&self, table: &'static str) -> [Item; 2] {
        let note = match table {
            "phrases" => "按输入方式保存简码和短语。UTF-8 表格每行依次为输入方式、简码、短语，列间用制表符隔开。两列时按全键拼音导入。",
            "words" => "可导入与 Android 通用的 PreludeWords1 文件。支持全拼和简拼。最多 5,000 词、512 KB。",
            _ => "只保存已确认的简码和选词，不保存整段对话。试打区不记录。导出的 TSV 是明文，请妥善保管。",
        };
        [
            self.button(
                "导入",
                note,
                Act::Open(View::Ask(Ask::Import(table), String::new())),
            ),
            self.button(
                "导出",
                note,
                Act::Open(View::Ask(Ask::Export(table), String::new())),
            ),
        ]
    }

    fn personal(&self) -> Vec<Item> {
        let mut rows = vec![
            self.head("个人短语"),
            self.button("添加常用短语", "", Act::Open(View::Kinds)),
            self.link(
                "个人短语",
                "",
                self.count("phrases"),
                View::Table("phrases"),
            ),
        ];
        rows.extend(self.files("phrases"));
        rows.extend([
            self.head("选词记录"),
            self.link(
                "选词记录",
                "",
                self.count("history"),
                View::Table("history"),
            ),
            self.open_only(self.switch(
                "learn",
                "用选词记录优化预测",
                "只在本机按输入方式调序，最多保留 2048 条",
            )),
        ]);
        if self.on("learn") {
            let days = [(0, "仅手动"), (1, "1 天"), (7, "7 天"), (30, "30 天")];
            rows.extend([
                self.open_only(self.switch(
                    "reviewOnly",
                    "仅使用已训练的记录",
                    "新选词仍会记录，加入训练并完成训练后才影响排序。",
                )),
                self.open_only(self.step(
                    "trainDays",
                    "自动训练",
                    "周期到期后，下次确认选词时更新。",
                    &days,
                )),
            ]);
        }
        let status = self.settings.command("history.status", "", "", "");
        let counts: Vec<u64> = status
            .unwrap_or_default()
            .split('\t')
            .filter_map(|n| n.trim().parse().ok())
            .collect();
        if let [approved, trained, last] = counts[..] {
            let last = if last > 0 { date(last) } else { "-".into() };
            let note = format!(
                "{} {}    {} {trained}    {} {last}",
                self.t("待训练"),
                approved.saturating_sub(trained),
                self.t("已训练"),
                self.t("上次训练"),
            );
            let act = self.edit("history.train", "", "", "", "已更新个人预测模型");
            let mut train = item(self.t("立即训练"), note, Field::None, act);
            train.on = approved > 0 && self.on("learn") && !self.on("private");
            rows.push(train);
            if approved > 0 {
                let act = self.edit("history.reset", "", "", "", "");
                let text = "清除训练授权和权重，保留选词记录？";
                rows.push(self.button("重置训练", text, self.sure(text, act)));
            }
        }
        rows.extend(self.files("history"));
        rows.push(self.button(
            "清空记录",
            "会永久删除本机的选词次数和时间，个人短语保持不变。",
            self.sure(
                "清空所有输入方式的记录？",
                self.edit("history.clear", "", "", "", ""),
            ),
        ));
        rows.push(self.head("个人词库"));
        let words = self.settings.command("words.status", "", "", "");
        let words = words.unwrap_or_else(|_| "!\t!".into());
        let mut fields = words.split('\t');
        if let (Some(version), Some(count)) = (fields.next(), fields.next()) {
            if version == "!" {
                rows.push(self.text("词库文件损坏"));
            } else {
                let count = format!("v{version} · {count}{}", self.t(" 词"));
                let count = self.show_text(&count);
                rows.push(self.open_only(self.switch(
                    "wordPack",
                    "参与拼音预测",
                    "停用会保留已导入的词条，隐私模式下暂停使用。",
                )));
                rows.push(item(
                    self.t("当前版本    v").trim_end_matches('v').trim_end(),
                    "",
                    Field::Text(count),
                    Act::None,
                ));
            }
            rows.push(self.button(
                "移除个人词库",
                "原始文件、个人短语和记录会保留。",
                self.sure("移除个人词库？", self.edit("words.clear", "", "", "", "")),
            ));
        }
        let [import, export] = self.files("words");
        rows.push(import);
        if words.contains('\t') && !words.starts_with('!') {
            rows.push(export);
        }
        rows
    }

    fn kinds(&self) -> Vec<Item> {
        self.methods
            .iter()
            .filter_map(|m| METHODS.iter().find(|r| r.0 == m.code))
            .map(|m| {
                let view = View::Ask(Ask::Code(m.0), String::new());
                item(self.method(m.0), self.t(m.2), Field::None, Act::Open(view))
            })
            .collect()
    }

    fn table(&self, name: &'static str) -> Vec<Item> {
        let history = name == "history";
        let op = if history {
            "history.review"
        } else {
            "phrases.list"
        };
        let Ok(text) = self.settings.command(op, "", "", "") else {
            return vec![self.text("请检查选词记录、学习开关和文件权限。")];
        };
        let mut rows = vec![];
        for line in text.lines() {
            let cells: Vec<&str> = line.split('\t').collect();
            let [mode, code, word, rest @ ..] = &cells[..] else {
                continue;
            };
            let approved = rest.get(2).is_some_and(|s| *s != "0");
            let mut note = format!("{} · {code}", self.method(mode));
            if let [count, last, ..] = rest {
                let time = last.parse().map_or_else(|_| String::new(), date);
                note += &format!(
                    " · {count}{} · {time}",
                    self.t(" 次   ·   ").trim_end_matches([' ', '·', '-'])
                );
            }
            let state = match rest.get(2) {
                Some(&"1") => self.t("待训练"),
                Some(&"0") | None => String::new(),
                _ => self.t("已训练"),
            };
            let value = if state.is_empty() {
                self.show_text(code)
            } else {
                format!("{}  {state}", self.show_text(code))
            };
            let row = [mode, code, word].map(|s| s.to_string());
            rows.push(item(
                self.show_text(word),
                self.show_text(&note),
                Field::Text(value),
                Act::Open(View::Entry(name, row, approved)),
            ));
        }
        if rows.is_empty() {
            let text = if history {
                "暂无记录。开启学习后，在应用中选择候选词并上屏，记录将显示在这里。"
            } else {
                "还没有个人短语。可以试试输入 wx，添加「闻弦输入法」。"
            };
            rows.push(self.text(text));
        }
        rows
    }

    fn entry(&self, table: &str, [mode, code, word]: &[String; 3], approved: bool) -> Vec<Item> {
        let text = format!("{}  {code}  {word}", self.method(mode));
        let mut rows = vec![item(self.show_text(&text), "", Field::Note, Act::None)];
        if table == "history" && (approved || self.on("learn")) {
            let (op, label) = if approved {
                ("history.revoke", "移出训练")
            } else {
                ("history.approve", "加入训练")
            };
            let note = "只在本机训练已勾选的记录。移出训练后，相关权重立即失效。";
            let mut row = self.button(label, note, self.edit(op, mode, code, word, ""));
            row.on = approved || !self.on("private") && !self.on(&format!("skip.{mode}.learn"));
            rows.push(row);
        }
        let act = self.edit(&format!("{table}.remove"), mode, code, word, "");
        rows.push(self.button("删除", "", self.sure("删除这一项？", act)));
        rows
    }

    fn job(&self, args: &[&str]) -> Act {
        let status = match args {
            [_, "check", ..] => "正在检查可用资源…",
            ["prediction", "restore"] => "正在恢复内置资源…",
            ["prediction" | "extension", ..] => "正在验证本地资源…",
            _ => "正在下载并验证签名…",
        };
        let mut args: Vec<String> = args.iter().map(|s| s.to_string()).collect();
        if matches!(args[0].as_str(), "english" | "languages" | "interests") {
            args.push("--channel".into());
            args.push(if self.on("beta") { "beta" } else { "stable" }.into());
        }
        Act::Job(args, status)
    }

    fn resources(&self) -> Vec<Item> {
        let english = self.settings.command("english.status", "", "", "");
        let english = english.unwrap_or_default();
        let version = english.split('\t').next().unwrap_or("");
        let bundled = matches!(version, "" | "1") && !english.trim_end().ends_with("\t1");
        let model = self.settings.command("prediction.status", "", "", "");
        let imported = model.is_ok_and(|m| !m.starts_with("bundled") && !m.trim().is_empty());
        let mut rows = vec![
            self.step(
                "beta",
                "资源频道",
                "中英文离线可用。其他语言选中后再下载。",
                &[(0, "稳定"), (1, "测试")],
            ),
            self.link("语言包", "", String::new(), View::Packs("languages")),
            self.link("兴趣词库", "", String::new(), View::Packs("interests")),
            self.head("英文模型与词库"),
            self.button(
                "检查更新",
                "查看当前频道的英文资源版本",
                self.job(&["english", "check"]),
            ),
            self.button("下载并安装", "", self.job(&["english", "install"])),
        ];
        if !bundled {
            rows.push(self.button(
                "恢复内置",
                "将删除已下载的英文更新。仍可再次下载安装。",
                self.sure(
                    "恢复内置英文资源？",
                    self.edit("english.restore", "", "", "", ""),
                ),
            ));
        }
        rows.push(self.head("中文预测资源"));
        rows.push(self.button(
            "导入",
            "请只导入含 prediction.sha256 的可信文件夹。验证通过后会替换整包并重置所有单项选择，保留个人数据。",
            Act::Open(View::Ask(Ask::Model, String::new())),
        ));
        if imported {
            rows.push(self.button(
                "恢复内置",
                "将移除导入的中文资源包和所有单项替换，保留个人数据。",
                self.sure("恢复内置中文资源？", self.job(&["prediction", "restore"])),
            ));
        }
        rows
    }

    /// Rows of `packs.list`, by their columns.
    fn list(&self, family: &str) -> Option<Vec<Vec<String>>> {
        let channel = if self.on("beta") { "beta" } else { "stable" };
        let text = self
            .settings
            .command("packs.list", family, "", channel)
            .ok()?;
        let split = |l: &str| l.split('\t').map(str::to_owned).collect::<Vec<_>>();
        let rows = text.lines().map(split).filter(|r| r.len() == 12);
        Some(rows.collect())
    }

    fn packs(&self, family: &'static str) -> Vec<Item> {
        let list = self.list(family);
        let label = match &list {
            Some(list) if !list.is_empty() => "检查更新",
            _ => "获取目录",
        };
        let mut rows = vec![self.button(
            label,
            "点「获取目录」查看本频道提供的资源。只有选中的项目才会下载，下载后可随时停用或移除。",
            self.job(&[family, "check"]),
        )];
        let Some(list) = list else {
            rows.push(self.text("无法读取目录，请重新检查更新。"));
            return rows;
        };
        for pack in list {
            let (local, remote) = (&pack[8], &pack[7]);
            let newer = local != "0"
                && pack[11] == "1"
                && remote.parse::<u64>().ok() > local.parse::<u64>().ok();
            let on = if family == "languages" {
                self.on(&format!("enable.{}", pack[0]))
            } else {
                pack[9] == "1"
            };
            let state = match (local.as_str(), newer, on) {
                ("0", ..) if pack[11] == "0" => "不可用",
                ("0", ..) => "未下载",
                (_, true, _) => "可更新",
                (.., true) => "已启用",
                _ => "已停用",
            };
            let kib = pack[5].parse::<u64>().unwrap_or(0).div_ceil(1024);
            let note = format!("{}   {}{}   {kib} KB", pack[4], pack[6], self.t(" 词"));
            let title = if self.screen.ascii && family == "languages" {
                self.method(&pack[0])
            } else {
                self.show_text(&pack[2])
            };
            rows.push(item(
                title,
                self.show_text(&note),
                Field::Text(self.t(state)),
                Act::Open(View::Pack(family, pack[0].clone())),
            ));
        }
        rows
    }

    fn pack(&self, family: &'static str, id: &str) -> Vec<Item> {
        let list = self.list(family).unwrap_or_default();
        let Some(pack) = list.iter().find(|p| p[0] == id) else {
            return vec![self.text("不可用")];
        };
        let about = self.show_text(&pack[4]);
        let mut rows = vec![item(about, "", Field::Note, Act::None)];
        let installed = pack[8] != "0";
        let newer = pack[7].parse::<u64>().ok() > pack[8].parse::<u64>().ok();
        if !installed || newer {
            let label = if installed { "更新" } else { "下载" };
            let mut row = self.button(label, "", self.job(&[family, "install", id]));
            row.on = pack[11] == "1";
            row.field = Field::Text(format!("v{}", pack[7]));
            rows.push(row);
        }
        if installed {
            let on = pack[9] == "1";
            rows.push(if family == "languages" {
                self.switch(&format!("enable.{id}"), "启用", "")
            } else {
                let op = if on { "packs.disable" } else { "packs.enable" };
                let act = self.edit(op, family, id, "", "");
                item(self.t("启用"), "", Field::Switch(on), act)
            });
            rows.push(self.button(
                "删除",
                "",
                self.sure(
                    "删除下载的资源？",
                    self.edit("packs.delete", family, id, "", ""),
                ),
            ));
        }
        rows
    }

    fn tools(&self) -> Vec<Item> {
        let mut otp = self.open_only(self.switch(
            "otp",
            "从已复制的消息中提取验证码",
            "识别出唯一验证码时将它列为首选，同时保留完整原文",
        ));
        otp.on &= self.on("clipboard");
        vec![
            self.switch(
                "tools",
                "拼音扩展与表情面板",
                "全键拼音下以 v 计算或查金额，以 u 拆字。按 Ctrl + Shift + ; 查看表情。",
            ),
            self.switch(
                "readings",
                "生僻字读音",
                "在手写、拆字和码位查询结果旁显示拼音",
            ),
            self.switch(
                "clock",
                "本地日期与时间",
                "输入 riqi、shijian 或 xingqi 查看候选",
            ),
            self.switch(
                "punctuation",
                "默认使用中文标点",
                "输入时可按 Ctrl + . 临时切换",
            ),
            self.head("剪贴板"),
            self.open_only(self.switch(
                "clipboard",
                "按需读取剪贴板",
                "只在按 Ctrl + Shift + F11 时显示，按 Esc 取消。隐私和密码输入时不读取。",
            )),
            otp,
        ]
    }

    fn appearance(&self) -> Vec<Item> {
        let accents = Theme::accents().enumerate();
        let accents = accents.map(|(n, (_, name))| (n as i32, self.t(name)));
        let active = self.extension();
        let mut rows = vec![
            self.step(
                "desk.theme",
                "明暗模式",
                "",
                &[(0, "跟随系统"), (1, "浅色"), (2, "深色")],
            ),
            self.link(
                "样式扩展",
                "",
                active.clone().unwrap_or_else(|| self.t("内置样式")),
                View::Extensions,
            ),
        ];
        if active.is_none() {
            rows.push(self.link(
                "外观样式",
                "",
                self.look_name(self.get("desk.style")),
                View::DesktopStyles,
            ));
            // A preset owns its colors.
            if self.get("desk.style") < Theme::base_count() as i32 {
                let name = Theme::accents().nth(self.get("desk.accent") as usize);
                rows.push(self.link(
                    "强调色",
                    "",
                    name.map_or_else(String::new, |n| self.t(n.1)),
                    View::Choose("desk.accent".into(), accents.collect()),
                ));
            }
            rows.push(self.switch(
                "desk.rememberAccent",
                "按样式记住颜色",
                "首次换用的样式采用推荐色，之后恢复上次选择",
            ));
            let mut quiet = self.switch(
                "desk.quiet",
                "简化装饰",
                "隐藏角花、点阵和光带，保留选中提示",
            );
            quiet.on = self.get("desk.style") >= 4;
            rows.push(quiet);
        }
        let mut solid = self.switch(
            "desk.reduceTransparency",
            "减少透明度",
            "磨砂和玻璃样式改用实色背景",
        );
        solid.on = active.is_none() && self.get("desk.style") < 2;
        rows.extend([
            self.head("候选栏"),
            solid,
            self.switch(
                "desk.nativePanel",
                "闻弦候选窗",
                "在 KWin 和配套的 Qt、GTK 输入模块中使用统一样式",
            ),
            self.range("desk.fontSize", "文字大小", "", (10, 22), " pt"),
            self.step("desk.vertical", "排列方式", "", &[(0, "横排"), (1, "竖排")]),
        ]);
        rows
    }

    /// Rows of an extension list: active, id, version, title.
    fn styles(&self) -> Vec<Vec<String>> {
        let text = self.settings.command("style.list", "", "", "");
        let split = |l: &str| l.split('\t').map(str::to_owned).collect::<Vec<_>>();
        let text = text.unwrap_or_default();
        let rows = text.lines().map(split).filter(|r| r.len() == 4);
        rows.collect()
    }

    fn extension(&self) -> Option<String> {
        let all = self.styles();
        let active = all.iter().find(|r| r[0] == "1")?;
        Some(self.show_text(&active[3]))
    }

    fn extensions(&self) -> Vec<Item> {
        let all = self.styles();
        let active = all.iter().find(|r| r[0] == "1");
        let mut rows = vec![item(
            self.t("内置样式"),
            "",
            Field::Radio(active.is_none()),
            self.edit("style.pause", "", "", "", ""),
        )];
        for row in &all {
            rows.push(item(
                self.show_text(&row[3]),
                self.show_text(&format!("v{}  {}", row[2], row[1])),
                Field::Radio(row[0] == "1"),
                self.edit("style.activate", &row[1], "", "", ""),
            ));
        }
        rows.push(self.head(""));
        rows.push(self.button(
            "导入样式",
            "PreludeStyle1  ·  TSV",
            Act::Open(View::Ask(Ask::Extension, String::new())),
        ));
        if let Some(row) = active {
            let act = self.edit("style.remove", &row[1], "", "", "");
            rows.push(self.button("删除", "只删除应用内的副本。", self.sure("移除样式？", act)));
        }
        rows
    }

    fn system(&self) -> Vec<Item> {
        let languages: Vec<_> = LANGUAGES
            .iter()
            .enumerate()
            .map(|(n, (own, name))| {
                let text = if self.screen.ascii { name } else { own };
                (n as i32, self.t(text))
            })
            .collect();
        let now = languages[self.get("uiLanguage").clamp(0, 9) as usize]
            .1
            .clone();
        let mut rows = vec![
            self.link(
                "界面语言",
                "",
                now,
                View::Choose("uiLanguage".into(), languages),
            ),
            self.switch(
                "announce",
                "首次打开新版本时显示提示",
                "随时可从使用指南再次查看",
            ),
            self.head("常用快捷键"),
        ];
        for (label, keys) in [
            ("启用或关闭输入法", "Ctrl + 空格"),
            ("切换快捷列表中的输入方式", "Ctrl + Shift + G"),
            ("全部输入法", "Ctrl + Shift + F9"),
            ("表情面板", "Ctrl + Shift + ;"),
            ("剪贴板候选（需启用）", "Ctrl + Shift + F11"),
            ("切换英文直通", "Shift"),
            ("切换拼音和五笔", "Ctrl + Shift + F12"),
            ("切换英文预测", "Ctrl + Shift + E"),
            ("切换中英文标点", "Ctrl + ."),
            ("候选翻页", "PgUp / PgDn"),
        ] {
            let keys = Field::Text(self.t(keys));
            rows.push(item(self.t(label), "", keys, Act::None));
        }
        rows
    }

    // ---- What a key does

    fn take(&mut self, action: Action) {
        if let View::Ask(..) = self.level().view {
            return self.type_text(action);
        }
        if self.level().searching {
            return self.search(action);
        }
        self.message.clear();
        let code = match action {
            Action::Key(key::TAB, 1) => {
                return self.show((self.page + PAGES.len() - 1) % PAGES.len())
            }
            Action::Key(key::TAB, _) => return self.show((self.page + 1) % PAGES.len()),
            Action::Key(code, _) => code,
            Action::Accept => return self.press(),
            Action::Abort => {
                self.quit = true;
                return;
            }
            Action::Escape => {
                if !self.level().query.is_empty() {
                    self.level().query.clear();
                    return self.rebuild();
                }
                if self.levels.len() == 1 {
                    self.quit = true;
                }
                return self.back();
            }
            Action::Mouse(button, col, row) => return self.click(button, col, row),
            Action::Text(_) | Action::Help => return,
        };
        let letter = char::from_u32(code).filter(|c| c.is_ascii_graphic() || *c == ' ');
        match (code, letter) {
            (key::UP, _) | (_, Some('k')) => self.walk(-1),
            (key::DOWN, _) | (_, Some('j')) => self.walk(1),
            (key::PAGE_UP, _) => self.walk(-10),
            (key::PAGE_DOWN, _) => self.walk(10),
            (key::HOME, _) => self.walk(i32::MIN),
            (key::END, _) => self.walk(i32::MAX),
            (key::LEFT, _) | (_, Some('h')) => self.turn(-1),
            (key::RIGHT, _) | (_, Some('l')) => self.turn(1),
            (key::BACKSPACE, _) => self.back(),
            (_, Some(' ')) => self.press(),
            (_, Some('/')) if self.searchable() => self.level().searching = true,
            (_, Some('q')) => self.quit = true,
            (_, Some(c @ '1'..='9')) => self.show(c as usize - '1' as usize),
            _ => {}
        }
    }

    fn searchable(&self) -> bool {
        let level = self.levels.last().expect("the page");
        match level.view {
            View::Table(_)
            | View::Packs(_)
            | View::Colors
            | View::DesktopStyles
            | View::Presets => true,
            View::Choose(..) => !level.query.is_empty() || self.items.len() > 12,
            _ => false,
        }
    }

    /// Move over the items, past headings.
    fn walk(&mut self, by: i32) {
        let usable: Vec<usize> = (0..self.items.len())
            .filter(|&n| !matches!(self.items[n].act, Act::None))
            .collect();
        let Some(last) = usable.len().checked_sub(1) else {
            return;
        };
        let now = self.level().at;
        let here = usable.iter().position(|&n| n == now).unwrap_or(0);
        let next = (here as i64 + i64::from(by)).clamp(0, last as i64) as usize;
        self.level().at = usable[next];
    }

    fn current(&self) -> Option<(Act, String, bool)> {
        let level = self.levels.last()?;
        let item = self.items.get(level.at)?;
        Some((item.act.clone(), item.label.clone(), item.on))
    }

    fn turn(&mut self, by: i32) {
        let Some((act, _, true)) = self.current() else {
            return;
        };
        match act {
            Act::Step(key, values) => {
                let now = values.iter().position(|v| v.0 == self.get(&key));
                let next = now.map_or(0, |n| n as i64 + i64::from(by));
                if let Some(value) = usize::try_from(next).ok().and_then(|n| values.get(n)) {
                    self.set(&key, value.0);
                }
            }
            Act::Flip(key) => self.set(&key, i32::from(by > 0)),
            Act::Layout => self.layout(by),
            _ if by < 0 => self.back(),
            Act::Open(_) => self.press(),
            _ => {}
        }
    }

    fn layout(&mut self, by: i32) {
        let all = Layout::ALL.map(|l| l.0);
        let now = all.iter().position(|&l| l == self.look.layout).unwrap_or(0);
        let next = (now as i32 + by).rem_euclid(all.len() as i32) as usize;
        self.keep(Look {
            layout: all[next],
            ..self.look
        });
    }

    fn press(&mut self) {
        let Some((act, label, on)) = self.current() else {
            return;
        };
        if on {
            self.act(act, label);
        }
    }

    fn act(&mut self, act: Act, label: String) {
        match act {
            Act::None => {}
            Act::Flip(key) => self.set(&key, 1 - self.get(&key)),
            Act::Step(key, values) if values.len() > 3 => {
                self.open(View::Choose(key, values), label)
            }
            Act::Step(key, values) => {
                let now = values.iter().position(|v| v.0 == self.get(&key));
                let next = now.map_or(0, |n| (n + 1) % values.len());
                self.set(&key, values[next].0);
            }
            Act::Layout => self.layout(1),
            // "Cancel" of a question.
            Act::Open(View::Page) => self.back(),
            Act::Open(view) => self.open(view, label),
            Act::Set(key, value) => {
                self.set(&key, value);
                if matches!(self.level().view, View::Choose(..) | View::DesktopStyles)
                    && self.get(&key) == value
                {
                    self.back();
                }
            }
            Act::Look(look) => self.keep(look),
            Act::Edit(op, [a, b, c], done) => {
                let result = self.settings.command(&op, &a, &b, &c);
                self.leave(&op);
                self.message = match result {
                    Ok(_) => self.t(done),
                    Err(e) => self.failed(&op, &e),
                };
                let moved = op == "move" && self.message.is_empty();
                self.reload();
                if moved && !self.items[self.level_at()].on {
                    self.walk(if b == "up" { 1 } else { -1 });
                }
            }
            Act::Job(args, status) => self.start(args, status),
        }
    }

    fn level_at(&self) -> usize {
        self.levels.last().map_or(0, |l| l.at)
    }

    /// Close a confirmed question, and the page of what is gone.
    fn leave(&mut self, op: &str) {
        if let View::Sure(..) = self.level().view {
            self.levels.pop();
        }
        let gone = op.ends_with(".remove") || matches!(op, "history.approve" | "history.revoke");
        if gone && matches!(self.level().view, View::Entry(..)) {
            self.levels.pop();
        }
    }

    fn failed(&self, op: &str, e: &io::Error) -> String {
        if e.kind() == io::ErrorKind::WouldBlock {
            return self.t("其他窗口正在保存设置，请稍后重试。");
        }
        let text = match op.split(['.', ' ']).next().unwrap_or("") {
            "cycle" => "请在快捷切换中保留至少一种输入法",
            "enable" | "default" => "请先下载语言包，并保留至少一种可用输入法",
            "phrases" => "无法保存，请检查输入方式、简码和短语",
            "history" => "请检查选词记录、学习开关和文件权限。",
            "style" => "未更改样式，请检查文件类型、版本和存储空间。",
            "words" => "导入失败，原词库保持不变。",
            "move" | "packs" | "english" => "操作未完成，请检查文件和权限。",
            _ => "未能保存这项设置",
        };
        format!("{}  ({})", self.t(text), self.show_text(&e.to_string()))
    }

    fn set(&mut self, key: &str, value: i32) {
        if self.get(key) == value && !key.starts_with("inherit.") {
            return;
        }
        let result = self.settings.set(key, value);
        self.message = match &result {
            Err(e) => self.failed(key, e),
            Ok(()) if key.starts_with("inherit.") => self.t("已保存"),
            Ok(()) => String::new(),
        };
        self.reload();
    }

    fn keep(&mut self, look: Look) {
        let key = match self.level().view {
            View::Styles => "style",
            View::Colors => "colors",
            View::Presets => "preset",
            _ => "layout",
        };
        match look::change(key, look.value(key)) {
            Ok(()) => self.message = self.t("已保存"),
            Err(e) => self.message = self.failed("tui.json", &e),
        }
        self.reload();
    }

    fn start(&mut self, args: Vec<String>, status: &str) {
        if let View::Sure(..) = self.level().view {
            self.back();
        }
        if self.job.is_some() {
            self.message = self.t("请等待当前任务完成");
            return;
        }
        // Next to this program, as in every package.
        let tool = env::current_exe()
            .ok()
            .map(|p| p.with_file_name("prelude-settings"))
            .filter(|p| p.exists())
            .unwrap_or_else(|| "prelude-settings".into());
        let child = Command::new(tool)
            .args(&args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn();
        match child {
            Ok(child) => {
                self.message = self.t(status);
                self.job = Some(Job {
                    child,
                    english: args[0] == "english",
                });
            }
            Err(e) => self.message = format!("prelude-settings: {e}"),
        }
    }

    fn search(&mut self, action: Action) {
        let query = &mut self.level().query;
        match action {
            Action::Key(key::BACKSPACE, _) => {
                query.pop();
            }
            Action::Key(code, _) if (32..127).contains(&code) => {
                query.push(char::from(code as u8));
            }
            Action::Text(text) => query.push_str(&text),
            Action::Escape => {
                query.clear();
                self.level().searching = false;
            }
            Action::Accept | Action::Key(key::UP | key::DOWN | key::TAB, _) => {
                self.level().searching = false;
                return;
            }
            Action::Abort => self.quit = true,
            _ => return,
        }
        self.level().at = 0;
        self.rebuild();
    }

    fn type_text(&mut self, action: Action) {
        let View::Ask(ask, text) = &mut self.level().view else {
            return;
        };
        let ask = ask.clone();
        match action {
            Action::Key(key::BACKSPACE, _) => {
                text.pop();
            }
            Action::Key(code, _) if (32..127).contains(&code) => text.push(char::from(code as u8)),
            Action::Text(more) => text.push_str(&more),
            Action::Accept => {
                let text = text.trim().to_owned();
                if !text.is_empty() {
                    self.answer(ask, text);
                }
            }
            Action::Escape => self.back(),
            Action::Abort => self.quit = true,
            _ => {}
        }
    }

    fn answer(&mut self, ask: Ask, text: String) {
        let path = || -> PathBuf {
            let home = text.strip_prefix("~/").zip(env::var_os("HOME"));
            let path = home.map_or_else(|| text.clone().into(), |(t, h)| PathBuf::from(h).join(t));
            std::path::absolute(&path).unwrap_or(path)
        };
        self.message.clear();
        match ask {
            Ask::Code(mode) => {
                self.levels.pop();
                let title = self.method(mode);
                self.open(View::Ask(Ask::Phrase(mode, text), String::new()), title);
            }
            Ask::Phrase(mode, code) => {
                match self.settings.command("phrases.save", mode, &code, &text) {
                    Ok(_) => {
                        // Back to the page. The list there has the new one.
                        self.levels.truncate(1);
                        self.message = format!("{}  {code} → {text}", self.t("已保存个人短语"));
                        self.message = self.show_text(&self.message);
                        self.reload();
                    }
                    Err(e) => self.message = self.failed("phrases", &e),
                }
            }
            Ask::Import(table) => match self.settings.inspect(table, &path()) {
                Ok((text, approval)) if table == "words" => {
                    let mut cells = approval.split('\t');
                    let mut cell = || cells.next().unwrap_or("").to_owned();
                    let (version, count, sample) = (cell(), cell(), cell());
                    let question = format!(
                        "{}{version}？ {count}{}{sample}",
                        self.t("导入个人词库 v"),
                        self.t(" 个词条，例如 "),
                    );
                    let question = self.show_text(&question);
                    let op = [text, approval, String::new()];
                    let act = Act::Edit("words.import".into(), op, "已载入个人词库");
                    self.levels.pop();
                    let title = self.t("导入");
                    self.open(View::Sure(question, Box::new(act)), title);
                }
                Ok((text, approval)) => {
                    let op = format!("{table}.import");
                    let result = self.settings.command(&op, &text, &approval, "");
                    self.done(result.map(|_| ()), &op, "已合并并去重");
                }
                Err(e) => self.message = self.failed(table, &e),
            },
            Ask::Export(table) => {
                let result = self.settings.export(table, &path());
                if let Err(e) = result {
                    let text = self.t("导出失败，请检查目录权限");
                    self.message = format!("{text}  ({e})");
                } else {
                    self.done(result, table, "已导出 UTF-8 表格");
                }
            }
            Ask::Model => {
                let path = path().to_string_lossy().into_owned();
                let act = self.job(&["prediction", "install", &path]);
                self.levels.pop();
                let question = View::Sure(self.t("导入中文预测资源？"), Box::new(act));
                let title = self.t("导入");
                self.open(question, title);
            }
            Ask::Extension => {
                let path = path().to_string_lossy().into_owned();
                let result = self.settings.command("style.install", &path, "", "");
                self.done(result.map(|_| ()), "style", "已保存");
            }
        }
    }

    /// Close the field after a success. Otherwise the text can be corrected.
    fn done(&mut self, result: io::Result<()>, op: &str, text: &str) {
        match result {
            Ok(()) => {
                self.levels.pop();
                self.message = self.t(text);
                self.reload();
            }
            Err(e) => self.message = self.failed(op, &e),
        }
    }

    fn click(&mut self, button: u32, col: usize, row: usize) {
        match button {
            64 => return self.walk(-3),
            65 => return self.walk(3),
            0 => {}
            _ => return,
        }
        if self.side > 0 && col < self.side {
            if let Some(page) = row.checked_sub(2).filter(|&n| n < PAGES.len()) {
                self.show(page);
            }
            return;
        }
        let (top, rows) = &self.hits;
        let Some(&n) = row.checked_sub(*top).and_then(|r| rows.get(r)) else {
            return;
        };
        if matches!(self.items[n].act, Act::None) {
            return;
        }
        // The first click on a choice with a preview only shows it.
        let level = self.levels.last().expect("the page");
        let shown = level.at != n
            && matches!(self.items[n].field, Field::Radio(_))
            && self
                .appearance_for(&level.view, Some(&self.items[n].act))
                .is_some();
        self.level().at = n;
        if !shown {
            self.press();
        }
    }

    // ---- Drawing

    /// The panel preview and inline swatch must show the same saved accent.
    fn appearance_for(&self, view: &View, act: Option<&Act>) -> Option<(Theme, Look)> {
        let mut theme = Theme {
            look: self.get("desk.style"),
            accent: self.get("desk.accent"),
            theme: self.get("desk.theme"),
            vertical: self.on("desk.vertical"),
            ..Theme::default()
        };
        let look = match (view, act) {
            (_, Some(Act::Look(look))) => *look,
            (View::Choose(..) | View::DesktopStyles, Some(Act::Set(key, n)))
                if key.starts_with("desk.") =>
            {
                match key.as_str() {
                    "desk.style" => {
                        theme.look = *n;
                        if let Some(accent) = self.values.get(&format!("desk.styleAccent.{n}")) {
                            theme.accent = *accent;
                        }
                    }
                    "desk.accent" => theme.accent = *n,
                    _ => return None,
                }
                // Only the colors. The window has more than a terminal shows.
                Look {
                    style: Style::Flat,
                    ..Look::default()
                }
            }
            (View::Page, _) if self.page == 0 => self.look,
            _ => return None,
        };
        Some((theme, look))
    }

    fn preview(&mut self, cells: usize) -> Vec<String> {
        let level = self.levels.last().expect("the page");
        let act = self.items.get(level.at).map(|i| &i.act);
        let Some((theme, look)) = self.appearance_for(&level.view, act) else {
            return vec![];
        };
        let mut frame = super::sample();
        // Preset and shape pickers mix single-line and vertical panels.
        // Keep their mouse targets fixed without reserving eight full rows.
        let fixed = matches!(level.view, View::Presets | View::Styles);
        let height = if fixed { 5 } else { 8 };
        let count = if fixed && look.layout.vertical(theme.vertical) {
            if look.style == Style::Blocks {
                2
            } else {
                3
            }
        } else {
            5
        };
        frame.candidates.truncate(count);
        frame.page_size = count;
        frame.theme = theme;
        let old = std::mem::replace(&mut self.screen.look, look);
        let mut panel = self.screen.choices(&frame, cells, height);
        self.screen.look = old;
        if fixed {
            panel.rows.resize(height, String::new());
        } else if panel.rows.len() < height {
            panel.rows.push(String::new());
        }
        panel.rows
    }

    fn draw(&mut self, cols: usize, rows: usize) -> Vec<String> {
        let paint = self.screen.paint(&self.screen_theme(), Style::Card);
        let end = |code: &str| if code.is_empty() { "" } else { "\x1b[0m" };
        let tint = |s: &str| format!("{}{s}{}", paint.tint, end(&paint.tint));
        let dim = |s: &str| format!("{}{s}{}", paint.muted, end(&paint.muted));
        if cols < 24 || rows < 8 {
            self.hits = (0, vec![]);
            self.side = 0;
            return vec![clip(&self.t("窗口太小"), cols)];
        }
        let titles: Vec<String> = PAGES.iter().map(|p| self.t(p)).collect();
        let widest = titles.iter().map(|t| width(t)).max().unwrap_or(0);
        self.side = if cols >= widest + 50 { widest + 6 } else { 0 };
        let side = self.side;
        let cells = (cols - side - 2).min(100);
        if cells != self.cells {
            self.cells = cells;
            self.rebuild();
        }
        let (line, wall) = (self.screen.mark("─", "-"), self.screen.mark("│", "|"));

        // The path to what is open.
        let mut path: Vec<&str> = self.levels.iter().map(|l| l.title.as_str()).collect();
        if side > 0 && path.len() > 1 {
            path.remove(0);
        }
        let arrow = self.screen.mark(" › ", " > ");
        let place = path.join(arrow);
        let header = if side > 0 {
            // A VGA console has room for “Prelude Settings” without the
            // separator. Keep whole words for longer translations too.
            let name = self.screen.label("闻弦", "Prelude");
            let title = self.t("设置");
            let mut brand = format!(" {name} {} {title}", self.screen.mark("·", "-"));
            if width(&brand) >= side {
                brand = format!(" {name} {title}");
            }
            if width(&brand) >= side {
                brand = format!(" {name}");
            }
            let pad = " ".repeat(side + 1 - width(&brand));
            format!("{}{pad}{}", tint(&brand), clip(&place, cells))
        } else {
            let count = format!(" {}/{} ", self.page + 1, PAGES.len());
            let room = cols.saturating_sub(width(&count) + 1);
            format!(" {}{}", tint(&clip(&place, room)), dim(&count))
        };
        let mut out = vec![header];
        out.push(dim(&line.repeat(cols)));

        let body = rows - 6;
        let mut content: Vec<String> = vec![];
        let field = if let View::Ask(ask, text) = &self.levels.last().expect("the page").view {
            Some(self.field(ask, text, cells))
        } else {
            None
        };
        if let Some(field) = field {
            content.extend(field);
            self.hits = (0, vec![]);
        } else {
            let preview = if body >= 13 {
                self.preview(cells - 2)
            } else {
                vec![]
            };
            content.extend(preview.into_iter().map(|row| format!(" {row}")));
            let level = self.levels.last().expect("the page");
            if level.searching || !level.query.is_empty() {
                let caret = if level.searching {
                    self.screen.mark("▏", "|")
                } else {
                    ""
                };
                let text = format!("/ {}{caret}", self.show_text(&level.query));
                content.push(format!(" {}", tint(&clip(&text, cells - 2))));
            }
            let room = body - content.len();
            let (at, count) = (level.at, self.items.len());
            let mut top = level.top.min(count.saturating_sub(room));
            // Keep a heading above the first item in view.
            let first = (0..at).all(|n| matches!(self.items[n].act, Act::None));
            if at < top || first {
                top = if first { 0 } else { at };
            }
            if at >= top + room {
                top = at + 1 - room;
            }
            let shown: Vec<usize> = (top..count.min(top + room)).collect();
            self.hits = (2 + content.len(), shown.clone());
            for n in shown {
                content.push(self.row(&self.items[n], n == at, cells, &paint));
            }
            if count == 0 {
                let none = self.t("没有找到符合条件的条目。");
                content.push(format!("   {}", dim(&clip(&none, cells - 3))));
            }
            self.level().top = top;
        }
        for n in 0..body {
            let right = content.get(n).map_or("", String::as_str);
            if side == 0 {
                out.push(right.into());
                continue;
            }
            let left = titles.get(n).map_or_else(String::new, |title| {
                let now = n == self.page;
                let mark = if now {
                    self.screen.mark("▌", ">")
                } else {
                    " "
                };
                let row = format!("{mark}{} {title}", n + 1);
                if now {
                    tint(&row)
                } else {
                    row
                }
            });
            let pad = " ".repeat((side - 1).saturating_sub(visible(&left)));
            out.push(format!("{left}{pad}{}{right}", dim(wall)));
        }

        out.push(dim(&line.repeat(cols)));
        let at = self.level_at();
        let note = self.items.get(at).map_or("", |i| i.note.as_str());
        let (text, colored) = if self.message.is_empty() {
            (note, false)
        } else {
            (self.message.as_str(), true)
        };
        let mut lines = wrap(text, cols - 2).into_iter();
        for _ in 0..2 {
            let row = lines.next().unwrap_or_default();
            out.push(format!(" {}", if colored { tint(&row) } else { row }));
        }
        out.push(format!(" {}", dim(&clip(&self.guide(), cols - 2))));
        out
    }

    /// The colors of the terminal look, or of the desktop that it follows.
    fn screen_theme(&self) -> Theme {
        Theme {
            look: self.get("desk.style"),
            accent: self.get("desk.accent"),
            ..Theme::default()
        }
    }

    fn guide(&self) -> String {
        let level = self.levels.last().expect("the page");
        let back = if self.levels.len() > 1 {
            ("Esc", "返回")
        } else {
            ("q", "退出")
        };
        let enter = ("回车", "确认");
        let cancel = ("Esc", "取消");
        let walk = (self.screen.mark("↑↓", "Up/Down"), "选择");
        let turn = (self.screen.mark("←→", "Left/Right"), "更改");
        let keys = match level.view {
            View::Ask(..) => vec![enter, cancel, ("Ctrl + 空格", "切换中文")],
            _ if level.searching => vec![("回车", "完成"), cancel],
            View::Sure(..) => vec![walk, enter, cancel],
            _ if self.searchable() => vec![walk, enter, ("/", "搜索"), back],
            _ => vec![walk, turn, ("回车", "打开"), ("Tab", "切换页面"), back],
        };
        keys.iter()
            .map(|(key, does)| format!("{} {}", self.t(key).replace(" + ", "+"), self.t(does)))
            .collect::<Vec<_>>()
            .join("   ")
    }

    fn field(&self, ask: &Ask, text: &str, cells: usize) -> Vec<String> {
        let (label, hint) = match ask {
            Ask::Code(mode) => {
                let hint = match *mode {
                    "pinyin" => "简码由 1 至 32 个字母组成，每条短语最多 64 个字符。",
                    _ => "简码",
                };
                ("简码", hint)
            }
            Ask::Phrase(..) => ("要上屏的短语", "请输入最多 64 个字符的单行短语"),
            Ask::Model => ("文件夹路径", "请选择本机文件夹"),
            Ask::Export(_) => ("文件路径", "新文件只有当前用户可读，不会覆盖已有文件"),
            Ask::Import(_) | Ask::Extension => ("文件路径", "可以用 ~ 表示主目录"),
        };
        let paint = self.screen.paint(&self.screen_theme(), Style::Card);
        let caret = self.screen.mark("▏", "|");
        let shown = tail(&self.show_text(text), cells - 6);
        let end = |code: &str| if code.is_empty() { "" } else { "\x1b[0m" };
        let mut rows = vec![
            String::new(),
            format!("  {}", clip(&self.t(label), cells - 3)),
            String::new(),
            format!("  > {shown}{}{caret}{}", paint.tint, end(&paint.tint)),
            String::new(),
        ];
        for row in wrap(&self.t(hint), cells - 4) {
            rows.push(format!("  {}{row}{}", paint.muted, end(&paint.muted)));
        }
        rows
    }

    fn row(&self, item: &Item, now: bool, cells: usize, paint: &look::Paint) -> String {
        let end = |code: &str| if code.is_empty() { "" } else { "\x1b[0m" };
        if matches!(item.act, Act::None) {
            if let Field::Text(text) = &item.field {
                let text = clip(text, cells / 2);
                let label = clip(&item.label, cells - width(&text) - 6);
                let gap = " ".repeat(cells - width(&text) - width(&label) - 4);
                let muted = &paint.muted;
                return format!("   {label}{gap}{muted}{text}{}", end(muted));
            }
            let label = clip(&item.label, cells - 2);
            if let Field::Note = item.field {
                return format!("   {}{label}{}", paint.muted, end(&paint.muted));
            }
            return format!(" {}{label}{}", paint.tint, end(&paint.tint));
        }
        let (on, off) = (self.screen.mark("●", "[x]"), self.screen.mark("○", "[ ]"));
        let value = match &item.field {
            Field::None => String::new(),
            Field::Switch(true) => on.into(),
            Field::Switch(false) => off.into(),
            Field::Radio(_) | Field::Note => String::new(),
            Field::Text(text) => text.clone(),
        };
        let value = match &item.act {
            Act::Step(..) | Act::Layout if now => {
                let (l, r) = (self.screen.mark("‹", "<"), self.screen.mark("›", ">"));
                format!("{l} {value} {r}")
            }
            Act::Open(_) if !matches!(item.field, Field::None) => {
                format!("{value} {}", self.screen.mark("›", ">"))
            }
            _ => value,
        };
        let view = &self.levels.last().expect("the page").view;
        let sample = if cells >= 42
            && matches!(item.field, Field::Radio(_))
            && !matches!(view, View::Styles)
        {
            self.appearance_for(view, Some(&item.act))
                .and_then(|(theme, look)| {
                    self.screen
                        .swatch(look.colors.as_ref().unwrap_or(&theme), look.style)
                })
        } else {
            None
        };
        let value = sample.unwrap_or_else(|| clip(&value, cells / 2));
        let value_width = visible(&value);
        let label = clip(&item.label, cells.saturating_sub(value_width + 6));
        let gap = " ".repeat(cells - value_width - width(&label) - 4);
        let text = format!("{label}{gap}{value}");
        let chosen = matches!(item.field, Field::Radio(true));
        let dot = if chosen {
            self.screen.mark("●", "*")
        } else {
            " "
        };
        if now {
            // Without colors the mark alone has to show it.
            let plain = paint.selected.is_empty();
            let (left, mark) = if plain { (">", dot) } else { (" ", dot) };
            return format!(
                "{left}{}{mark} {text} {}",
                paint.selected,
                end(&paint.selected)
            );
        }
        let dot = format!("{}{dot}{}", paint.tint, end(&paint.tint));
        if !item.on {
            return format!(" {dot} {}{text}{}", paint.muted, end(&paint.muted));
        }
        let value = match item.field {
            Field::Switch(true) => {
                format!("{}{value}{}", paint.tint, end(&paint.tint))
            }
            _ => format!("{}{value}{}", paint.muted, end(&paint.muted)),
        };
        format!(" {dot} {label}{gap}{value}")
    }
}

fn paint(rows: &[String]) -> io::Result<()> {
    let mut out = io::stdout().lock();
    let mut text = String::from("\x1b[?2026h");
    for (n, row) in rows.iter().enumerate() {
        text += &format!("\x1b[{};1H\x1b[0m{row}\x1b[0m\x1b[K", n + 1);
    }
    text += "\x1b[J\x1b[?2026l";
    out.write_all(text.as_bytes())?;
    out.flush()
}

/// Labels for a console that has only the basic characters.
fn plain(text: &str) -> String {
    let mut out = String::new();
    // The layout has the name of its first keys.
    for c in text.replace("ЙЦУКЕН", "JCUKEN").chars() {
        match c {
            '’' | '‘' => out.push('\''),
            '“' | '”' | '「' | '」' => out.push('"'),
            '·' | '–' | '—' | '−' => out.push('-'),
            '…' => out.push_str("..."),
            '→' => out.push_str("->"),
            '？' => out.push('?'),
            '\u{a0}' => out.push(' '),
            'é' => out.push('e'),
            c => out.push(c),
        }
    }
    out
}

/// Break at spaces, or anywhere between wide characters.
fn wrap(text: &str, cells: usize) -> Vec<String> {
    let mut rows = vec![];
    for line in text.lines() {
        let mut row = String::new();
        let mut used = 0;
        for c in line.chars() {
            let w = c.width().unwrap_or(0);
            if used + w > cells {
                let cut = row
                    .rfind(' ')
                    .filter(|&at| c.is_ascii() && at > row.len() / 2);
                // A row does not start with the end of a sentence.
                let cut = cut.map(|at| at + 1).or_else(|| {
                    let last = row.char_indices().next_back()?.0;
                    ("，。、；：？！」）".contains(c) && last > 0).then_some(last)
                });
                let rest = cut.map_or_else(String::new, |at| row.split_off(at));
                rows.push(std::mem::take(&mut row).trim_end().into());
                row = rest;
                used = width(&row);
                if c == ' ' && row.is_empty() {
                    continue;
                }
            }
            row.push(c);
            used += w;
        }
        rows.push(row);
    }
    rows
}

fn date(seconds: u64) -> String {
    let mut parts = std::mem::MaybeUninit::<libc::tm>::uninit();
    #[allow(deprecated)]
    let time = seconds as libc::time_t;
    // SAFETY: both pointers are valid. The result is NULL if it was not set.
    let parts = unsafe {
        if libc::localtime_r(&time, parts.as_mut_ptr()).is_null() {
            return String::new();
        }
        parts.assume_init()
    };
    format!(
        "{}-{:02}-{:02} {:02}:{:02}",
        parts.tm_year + 1900,
        parts.tm_mon + 1,
        parts.tm_mday,
        parts.tm_hour,
        parts.tm_min
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn notes_wrap_within_the_window() {
        let label = "仅在本机使用当前编辑框的上文";
        let text = &format!("{label} and a few words that follow it {label}");
        for cells in 8..60 {
            let rows = wrap(text, cells);
            assert!(rows.iter().all(|r| width(r) <= cells), "{cells} {rows:?}");
            let bare = |s: &str| s.replace(' ', "");
            assert_eq!(bare(&rows.concat()), bare(text));
        }
        assert!(plain("“Rosé” · a → b…").is_ascii());
    }
}
