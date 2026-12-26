use super::{
    calendar,
    decode::{Keyboard, Predictions, Remainder, Source, Spelling, LIMIT},
    desktop::{self, Selection, Settings},
    Choice, Resources,
};
use std::sync::Arc;

pub const PAGE: usize = 9;

#[derive(Clone, Copy, PartialEq, Debug)]
#[repr(i32)]
pub enum Mode {
    Pinyin,
    English,
    Wubi,
    T9, // Touch only. Keep ABI slot 3 stable for iOS and saved mode IDs.
    EnglishPredict,
    Japanese,
    Korean,
    Spanish,
    French,
    German,
    Portuguese,
    Russian,
}

impl Mode {
    pub const ALL: [Self; 12] = [
        Self::Pinyin,
        Self::English,
        Self::Wubi,
        Self::T9,
        Self::EnglishPredict,
        Self::Japanese,
        Self::Korean,
        Self::Spanish,
        Self::French,
        Self::German,
        Self::Portuguese,
        Self::Russian,
    ];
    pub fn code(self) -> &'static str {
        [
            "pinyin", "direct", "wubi", "t9", "en", "ja", "ko", "es", "fr", "de", "pt", "ru",
        ][self as usize]
    }
    pub fn from_code(s: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|m| m.code() == s)
    }
    pub fn foreign(self) -> bool {
        self as i32 >= Self::Japanese as i32
    }
}

#[derive(Clone, Copy, PartialEq)]
pub enum Privacy {
    Normal,
    Private,
    Secure,
}

/// Applies to an explicit boundary only, never to a focus or privacy reset.
#[derive(Clone, Copy, PartialEq, Debug)]
#[repr(i32)]
pub enum ExitAction {
    First,
    Raw,
    Discard,
}

pub mod key {
    pub const BACKSPACE: u32 = 256;
    pub const DELETE: u32 = 257;
    pub const RETURN: u32 = 258;
    pub const ESCAPE: u32 = 259;
    pub const LEFT: u32 = 260;
    pub const RIGHT: u32 = 261;
    pub const HOME: u32 = 262;
    pub const END: u32 = 263;
    pub const UP: u32 = 264;
    pub const DOWN: u32 = 265;
    pub const PAGE_UP: u32 = 266;
    pub const PAGE_DOWN: u32 = 267;
    pub const TAB: u32 = 268;
    pub const TOGGLE: u32 = 269;
    pub const PUNCTUATION: u32 = 270;
    pub const PREDICT: u32 = 271;
    pub const SCHEME: u32 = 272;
    pub const F12: u32 = 273;
    pub const SET_PINYIN: u32 = 274;
    pub const SET_ENGLISH: u32 = 275;
    pub const SET_WUBI: u32 = 276;
    pub const SET_T9: u32 = 277;
    pub const FINISH: u32 = 278;
    pub const SET_ENGLISH_PREDICT: u32 = 279;
    pub const CLOSE: u32 = 280;
    pub const SWITCH_OUT: u32 = 281;
    pub const ENGLISH_ERASED: u32 = 282;
    pub const ENGLISH_ERASED_BY_CLIENT: u32 = 283;
    pub const NEXT_MODE: u32 = 284;
    pub const EXPRESSIONS: u32 = 285;
    pub const F9: u32 = 286;
    pub const METHODS: u32 = 287;
    pub const SET_MODE: u32 = 300;
}

pub(super) fn tail(s: &str) -> &str {
    &s[s.char_indices().rev().nth(63).map_or(0, |(i, _)| i)..]
}

// Some ordinary text fields do not advertise a secure input type. Avoid
// applying or extending a profile near common credential and link markers.
fn protected_context(text: &str) -> bool {
    if text.is_empty() {
        return false;
    }
    if text.contains(|c: char| c.is_numeric() || matches!(c, '@' | '＠'))
        || text.contains("://")
        || crate::review::sensitive(text)
    {
        return true;
    }
    let lower = text.to_lowercase();
    [
        "www.",
        "password",
        "passcode",
        "passphrase",
        "one-time",
        "verification code",
        "security code",
        "login code",
        "mot de passe",
        "contraseña",
        "senha",
        "passwort",
        "пароль",
        "認証コード",
        "パスワード",
        "인증번호",
        "비밀번호",
    ]
    .iter()
    .any(|tag| lower.contains(tag))
        || lower
            .split(|c: char| !c.is_ascii_alphabetic())
            .any(|s| matches!(s, "otp" | "pin"))
}

enum Action {
    Type(char),
    Literal(char),
    Separate,
    Accept(usize),
    Raw,
    Finish,
    Boundary { closing: bool },
    Cancel,
    Back,
    EnglishErased,
    Delete,
    Move(usize),
    Navigate(i32),
    Page(i32),
    Mode(Mode),
    Methods,
    MethodCursor(usize),
    Punctuation,
    Predict,
    Expressions,
    Search(char),
    SearchBack,
}

// The input method menu is a view over a still-live composition. It never
// overwrites the candidate vector, choice highlight, learning key or raw text.
struct MethodMenu {
    labels: Vec<Choice>,
    selected: usize,
}

struct Segment {
    raw: String,
    word: String,
    // Reuse the rest of a sentence only while those exact keys remain.
    remainder: Option<Arc<Remainder>>,
}

struct Decoded {
    predicted: Predictions,
    choices: Vec<Choice>,
    spelling: Option<Spelling>,
}

pub struct Session {
    data: Arc<Resources>,
    touch: bool,
    options: Settings,
    requested: Privacy,
    trial: bool,
    fallback_english: super::english::State,
    methods: Option<MethodMenu>,
    palette: Option<Vec<String>>,
    search: Option<String>,
    deferred_default: bool,
    pending_learning: Option<(Selection, Option<Selection>)>,
    last_choice: Option<Selection>,
    learnable: bool,
    width: usize,
    privacy: Privacy,
    chinese: Mode,
    // Ctrl+Shift+E can be used from any enabled input method. It needs a
    // different return target than Shift passthrough and the F12 scheme key.
    before_english: Option<Mode>,
    resume: Mode,
    english: super::english::State,
    // These letters have already been committed. They are never preedit.
    pub(super) appended: String,
    replace_english: bool,
    pub(super) english_pick: Option<(String, bool)>,
    pub(super) mode: Mode,
    pub(super) punctuation: bool,
    pub(super) revision: u64,
    pub(super) choices: Vec<Choice>,
    pub(super) selected: usize,
    pub(super) commit: String,
    context: String,
    // One forward pass per changed prefix. Never share user-specific scores
    // between clients, or retain them across a reset/privacy change.
    predicted: Option<Predictions>,
    #[cfg(target_os = "linux")]
    background: Option<super::background::Lane<Decoded>>,
    // Converted segments stay provisional until all the input is consumed.
    // Preserve exactly the keys they replaced so Backspace can undo a pick.
    segments: Vec<Segment>,
    spelling: Option<Spelling>,
    input: String,
    cursor: usize,
    quote_open: [bool; 2],
}

impl Session {
    pub fn new(data: Arc<Resources>, touch: bool, light: bool) -> Self {
        let options = if touch {
            Settings::default()
        } else {
            data.desktop.get().map(|b| b.options()).unwrap_or_default()
        };
        let mode = options.default;
        let privacy = if !touch && options.private {
            Privacy::Private
        } else {
            Privacy::Normal
        };
        Self {
            data,
            touch,
            requested: Privacy::Normal,
            trial: false,
            fallback_english: Default::default(),
            pending_learning: None,
            last_choice: None,
            learnable: false,
            methods: None,
            palette: None,
            search: None,
            deferred_default: false,
            width: if light { 6 } else { 24 },
            privacy,
            chinese: if matches!(mode, Mode::Wubi | Mode::T9) {
                mode
            } else {
                Mode::Pinyin
            },
            before_english: None,
            resume: mode,
            english: Default::default(),
            appended: String::new(),
            replace_english: false,
            english_pick: None,
            mode,
            punctuation: options.punctuation,
            options,
            revision: 1,
            choices: vec![],
            selected: 0,
            commit: String::new(),
            context: String::new(),
            predicted: None,
            #[cfg(target_os = "linux")]
            background: None,
            segments: vec![],
            spelling: None,
            input: String::new(),
            cursor: 0,
            quote_open: [false; 2],
        }
    }

    pub fn composing(&self) -> bool {
        !self.input.is_empty()
            || !self.segments.is_empty()
            || self.search.as_ref().is_some_and(|q| !q.is_empty())
    }
    fn prefix(&self) -> String {
        self.segments
            .iter()
            .map(|segment| segment.word.as_str())
            .collect()
    }
    /// Conversion methods buffer keystrokes. Direct layouts and live English
    /// edits keep their normal editor semantics, including Tab completion.
    pub(super) fn panel_preedit(&self) -> bool {
        !self.touch
            && self.options.panel_preedit
            && matches!(
                self.mode,
                Mode::Pinyin | Mode::Wubi | Mode::Japanese | Mode::Korean
            )
    }
    fn display(&self, keys: &str) -> String {
        // In the panel show exactly the spelling Return would submit.
        // The conversion candidates still use the language's script.
        if self.mode.foreign() && !self.panel_preedit() {
            if let Some(adapter) = self.data.desktop.get() {
                return adapter.display(self.mode, keys);
            }
        }
        keys.into()
    }
    pub fn preedit(&self) -> String {
        if let Some(search) = &self.search {
            return search.clone();
        }
        self.prefix() + &self.display(&self.input)
    }
    pub fn caret(&self) -> usize {
        if let Some(search) = &self.search {
            return search.len();
        }
        if self.mode.foreign() {
            return self
                .display(&self.input[..self.cursor])
                .chars()
                .count()
                .min(self.preedit().chars().count());
        }
        self.segments
            .iter()
            .map(|segment| segment.word.chars().count())
            .sum::<usize>()
            + self.cursor
    }
    pub(super) fn ui_language(&self) -> i32 {
        self.data
            .desktop
            .get()
            .map(|host| host.ui_language())
            .unwrap_or(0)
    }
    pub(super) fn appearance(&self) -> super::desktop::Appearance {
        self.data
            .desktop
            .get()
            .map(|d| d.appearance())
            .unwrap_or_default()
    }
    pub(super) fn page_size(&self) -> usize {
        self.options.page_size.clamp(3, PAGE)
    }
    pub(super) fn in_methods(&self) -> bool {
        self.methods.is_some()
    }
    pub(super) fn displayed(&self) -> (&[Choice], usize) {
        match &self.methods {
            Some(m) => (&m.labels, m.selected),
            None => (&self.choices, self.selected),
        }
    }
    fn page_start(&self) -> usize {
        self.displayed().1 / self.page_size() * self.page_size()
    }
    pub fn page(&self) -> &[Choice] {
        let start = self.page_start();
        let choices = self.displayed().0;
        &choices[start..(start + self.page_size()).min(choices.len())]
    }
    fn begin(&mut self) {
        self.revision = self.revision.wrapping_add(1);
        self.commit.clear();
        self.english_pick = None;
        self.pending_learning = None;
    }
    fn clear(&mut self) {
        #[cfg(target_os = "linux")]
        if let Some(lane) = &mut self.background {
            lane.cancel();
        }
        self.methods = None;
        self.palette = None;
        self.search = None;
        self.predicted = None;
        self.english.reset();
        self.fallback_english.reset();
        self.appended.clear();
        self.replace_english = false;
        self.input.clear();
        self.learnable = false;
        self.segments.clear();
        self.spelling = None;
        self.cursor = 0;
        self.selected = 0;
        self.choices.clear();
    }
    pub fn reset(&mut self) {
        self.begin();
        self.clear();
        self.english = Default::default();
        self.context.clear();
        self.last_choice = None;
        self.quote_open = [false; 2];
    }
    pub fn set_privacy(&mut self, privacy: Privacy) {
        self.requested = privacy;
        self.sync();
    }
    pub(super) fn as_trial(&mut self) {
        self.trial = true;
    }
    /// Preferences are shared by the settings UI and the system IME. Never
    /// flush a draft to another editor when a setting changes in the background.
    pub(super) fn sync(&mut self) {
        if !self.touch {
            if let Some(source) = self.data.desktop.get() {
                let next = source.options();
                // Moving the same draft between the panel and editor must not
                // restart prediction or lose a highlighted candidate.
                self.options.panel_preedit = next.panel_preedit;
                if next != self.options {
                    // Stale pointer clicks must never select the method that
                    // just moved into the old slot, or a word behind the menu.
                    if self.methods.take().is_some() {
                        self.begin();
                    }
                    self.deferred_default |= next.default != self.options.default
                        || !next.enabled.contains(&self.resume);
                    if next.punctuation != self.options.punctuation {
                        self.punctuation = next.punctuation;
                    }
                    let clear_context = next.context != self.options.context
                        || next.skip(self.mode).context != self.options.skip(self.mode).context;
                    let hide_panel = self.palette.is_some()
                        && if self.search.is_some() {
                            !next.tools
                        } else {
                            !next.clipboard || next.otp != self.options.otp
                        };
                    let page_changed = next.page_size != self.options.page_size;
                    // Merely editing the switch list must not change an active
                    // selection or throw away its original keys.
                    self.options.enabled.clone_from(&next.enabled);
                    self.options.cycle.clone_from(&next.cycle);
                    self.options.default = next.default;
                    // A restriction for a different language must not steal
                    // the user's current highlight or invalidate its click.
                    let changed = next.skip(self.mode) != self.options.skip(self.mode);
                    if !next.learn
                        || next.skip(self.mode).learn
                        || next.adaptive != self.options.adaptive
                    {
                        self.learnable = false;
                        self.pending_learning = None;
                        self.last_choice = None;
                    }
                    self.options.skip = next.skip;
                    let refresh = changed || next != self.options;
                    self.options = next;
                    if clear_context {
                        self.last_choice = None;
                        self.context.clear();
                        self.predicted = None;
                        self.replace_english = false;
                        self.english.reset();
                    }
                    if hide_panel {
                        self.begin();
                        self.clear();
                    } else if self.palette.is_some() {
                        if page_changed {
                            self.begin();
                            self.selected = 0;
                        }
                    } else if refresh && self.composing() {
                        self.begin();
                        self.refresh();
                    } else if refresh && !self.appended.is_empty() {
                        self.begin();
                        self.suggest_english();
                    } else if refresh && !self.choices.is_empty() {
                        self.begin();
                        self.clear();
                    }
                }
            }
        }
        let privacy = if self.requested == Privacy::Normal && self.options.private {
            Privacy::Private
        } else {
            self.requested
        };
        if self.privacy != privacy {
            self.reset();
            self.privacy = privacy;
        }
        // Apply settings changes only between input transactions. A mode
        // switch requested explicitly in this editor takes precedence.
        if self.deferred_default
            && !self.composing()
            && self.appended.is_empty()
            && self.palette.is_none()
            && self.methods.is_none()
        {
            self.deferred_default = false;
            self.resume = self.options.default;
            self.before_english = None;
            if self.mode != Mode::English {
                self.mode = self.resume;
            }
            if matches!(self.resume, Mode::Pinyin | Mode::T9 | Mode::Wubi) {
                self.chinese = self.resume;
            }
            self.reset();
        }
    }
    fn special(&self) -> bool {
        !self.touch
            && self.options.tools
            && self.mode == Mode::Pinyin
            && self.segments.is_empty()
            && self.input.starts_with(['v', 'u'])
    }
    fn normal_user(&self) -> bool {
        !self.touch
            && self.privacy == Privacy::Normal
            && !protected_context(&self.context)
            && (self.mode != Mode::EnglishPredict || !super::english::blocked(&self.context))
    }
    fn can_learn(&self) -> bool {
        self.options.learn
            && !self.options.skip(self.mode).learn
            && !self.trial
            && self.normal_user()
    }

    /// A host acknowledges only after the target accepts the complete edit.
    /// Partial picks, dropped edits and automatic boundaries never persist.
    pub(super) fn acknowledge(&mut self, rev: u64) -> bool {
        if rev != self.revision || !self.can_learn() {
            return false;
        }
        let Some((pick, previous)) = self.pending_learning.take() else {
            return false;
        };
        let recorded = self
            .data
            .desktop
            .get()
            .is_some_and(|d| d.confirmed(&pick, previous.as_ref()));
        if recorded && self.options.adaptive && self.can_context() {
            self.last_choice = Some(pick);
        }
        recorded
    }
    pub fn set_context(&mut self, value: &str) {
        if !self.can_context()
            || self.palette.is_some()
            || self.composing()
            || !self.appended.is_empty()
        {
            return;
        }
        let value = tail(value);
        if value != self.context {
            self.begin();
            self.clear();
            self.last_choice = None;
            self.context = value.into();
        }
    }
    fn emit(&mut self, text: &str) {
        self.commit.push_str(text);
        self.remember(text);
    }
    pub(super) fn can_context(&self) -> bool {
        self.privacy == Privacy::Normal
            && self.options.context
            && !self.options.skip(self.mode).context
            && self.palette.is_none()
            && self.methods.is_none()
    }
    fn remember(&mut self, text: &str) {
        // Any intervening commit breaks adjacency. A confirmed selection
        // reinstates it only after the editor has accepted the edit.
        self.last_choice = None;
        if self.can_context() {
            self.context.push_str(text);
            self.context = tail(&self.context).into();
        }
    }
    // Capture only the immutable search inputs. Never let the worker read
    // live editor state, preferences, personal dictionaries or the clipboard.
    fn decoder(&self) -> impl FnOnce() -> Decoded + Send + 'static {
        let data = self.data.clone();
        let input = self.input.clone();
        let ctx = self.context.clone() + &self.prefix();
        let predicted = self.predicted.clone();
        let suffix = self
            .segments
            .last()
            .and_then(|s| s.remainder.clone())
            .filter(|s| s.keys == input);
        let dialogue =
            self.segments.is_empty() && self.privacy == Privacy::Normal && self.options.chat;
        let keyboard = if self.mode == Mode::T9 {
            Keyboard::Nine
        } else if self.touch {
            Keyboard::Touch
        } else {
            Keyboard::Desktop
        };
        let width = self.width;
        move || {
            let mut predicted = predicted.unwrap_or_else(|| Predictions::new(&data, &ctx));
            let source = match suffix.as_deref() {
                Some(suffix) => Source::Remainder(suffix),
                None if dialogue => Source::Dialogue,
                _ => Source::Lexicon,
            };
            let (choices, spelling) =
                data.decode(&input, &ctx, keyboard, width, &mut predicted, source);
            Decoded {
                predicted,
                choices,
                spelling,
            }
        }
    }

    fn apply_decoded(&mut self, result: Decoded) {
        self.predicted = Some(result.predicted);
        self.spelling = result.spelling;
        self.choices = result.choices;
        self.decorate();
    }

    #[cfg(target_os = "linux")]
    pub(super) fn watch_predictions(&mut self, worker: Arc<super::background::Worker>) -> i32 {
        if self.touch || self.trial {
            return -1;
        }
        if self.background.is_none() {
            self.background = super::background::Lane::open(worker).ok();
        }
        self.background.as_ref().map_or(-1, |lane| lane.fd())
    }

    #[cfg(target_os = "linux")]
    pub(super) fn unwatch_predictions(&mut self) {
        self.background = None;
    }

    #[cfg(target_os = "linux")]
    pub(super) fn pending(&self) -> bool {
        self.background.as_ref().is_some_and(|lane| lane.pending())
    }

    #[cfg(target_os = "linux")]
    pub(super) fn collect(&mut self, wait: bool) -> bool {
        let Some(result) = self.background.as_mut().and_then(|lane| lane.take(wait)) else {
            return false;
        };
        self.begin();
        if let Some(decoded) = result {
            self.apply_decoded(decoded);
        }
        true
    }

    // Only edits can supersede one another. Selection, conversion at a
    // boundary and Wubi's four-key auto-commit still need exact candidates.
    fn refresh_edit(&mut self) {
        #[cfg(target_os = "linux")]
        if self.background.is_some()
            && self.mode == Mode::Pinyin
            && !self.input.is_empty()
            && !self.special()
        {
            let decode = self.decoder();
            if self
                .background
                .as_mut()
                .is_some_and(|lane| lane.submit(decode))
            {
                self.selected = 0;
                self.spelling = None;
                self.choices.clear();
                return;
            }
        }
        self.refresh();
    }

    fn refresh(&mut self) {
        #[cfg(target_os = "linux")]
        if let Some(lane) = &mut self.background {
            lane.cancel();
        }
        self.selected = 0;
        self.spelling = None;
        if self.special() {
            self.choices = self.data.assist.special(
                &self.input,
                &self.options,
                self.data.desktop.get().map(Box::as_ref),
            );
            return;
        }
        self.choices = if self.input.is_empty() {
            vec![]
        } else if self.mode.foreign() {
            self.data
                .desktop
                .get()
                .map(|d| {
                    d.candidates(
                        self.mode,
                        &self.input,
                        &self.context,
                        self.privacy != Privacy::Normal,
                    )
                })
                .unwrap_or_default()
        } else if self.mode == Mode::Wubi {
            self.data.wubi(&self.input)
        } else {
            let decode = self.decoder();
            return self.apply_decoded(decode());
        };
        self.decorate();
    }
    fn decorate(&mut self) {
        let n = self.input.len();
        if !self.touch && n > 0 && self.segments.is_empty() {
            if self.mode == Mode::Pinyin
                && self.options.english
                && n >= 3
                && self.input.bytes().all(|c| c.is_ascii_alphabetic())
            {
                let hints =
                    self.fallback_english
                        .suggest(&self.data.english, "", &self.input, true, true);
                if let Some(top) = hints.first() {
                    desktop::insert(&mut self.choices, 4, &top.text, n);
                }
            }
            if self.options.clock && matches!(self.mode, Mode::Pinyin | Mode::T9) {
                if let Some(code) = calendar::named(&self.input, self.mode == Mode::T9) {
                    if let Some(now) = self.data.desktop.get().and_then(|d| d.now()) {
                        let mut values = vec![];
                        calendar::named_values(code, now, &mut values);
                        for (i, value) in values.iter().take(3).enumerate() {
                            desktop::insert(&mut self.choices, 1 + 3 * i, value, n);
                        }
                    }
                }
            }
            // An exact four-key Wubi match must retain its automatic or ambiguous state.
            if !self.mode.foreign() && !(self.mode == Mode::Wubi && n == 4) {
                self.data
                    .assist
                    .enrich(self.mode, &self.input, &self.options, &mut self.choices);
            }
        }
        if !self.touch && n > 0 {
            self.rank_desktop();
        }
        if self.mode == Mode::Pinyin
            && self.privacy == Privacy::Normal
            && self.segments.is_empty()
            && self.options.phrases
            && !self.options.skip(self.mode).phrases
        {
            if let Some(text) = self.data.shortcut(&self.input) {
                self.choices.retain(|c| c.text != text);
                self.choices.insert(
                    0,
                    Choice {
                        text,
                        consumed: self.input.len(),
                        hint: String::new(),
                    },
                );
            }
        }
    }
    fn rank_desktop(&mut self) {
        let Some(adapter) = self.data.desktop.get() else {
            return;
        };
        let remainder = !self.segments.is_empty();
        let english = self.mode == Mode::EnglishPredict;
        let append_only = english && !self.replace_english;
        if !self.normal_user()
            || ((remainder || append_only)
                && (!self.options.learn
                    || !self.options.adaptive
                    || self.options.skip(self.mode).learn))
        {
            return;
        }
        let combined;
        let context = if remainder && self.can_context() {
            combined = self.context.clone() + &self.prefix();
            if protected_context(&combined) {
                return;
            }
            tail(&combined)
        } else {
            &self.context
        };
        adapter.rank(
            desktop::Ranking {
                data: &self.data,
                mode: self.mode,
                raw: if english { &self.appended } else { &self.input },
                context,
                remainder,
                append_only,
            },
            &mut self.choices,
        );
    }
    /// Only touch keyboards have a persistent strip for predictions between words.
    /// Desktop uses the same context when ranking the next non-empty input.
    fn predict_touch(&mut self) {
        if self.touch
            && self.privacy == Privacy::Normal
            && self.mode != Mode::English
            && !self.composing()
        {
            self.selected = 0;
            self.choices = if self.mode == Mode::EnglishPredict {
                self.english
                    .suggest(&self.data.english, &self.context, "", false, false)
            } else {
                if self.mode.foreign() {
                    self.data
                        .desktop
                        .get()
                        .map(|d| d.candidates(self.mode, "", &self.context, false))
                        .unwrap_or_default()
                } else {
                    self.data
                        .predict_with_chat(&self.context, self.options.chat)
                }
            };
        }
    }
    /// A touch client has already inserted the letters into its proxy.
    /// Derive suggestions from the current field; never request a deletion.
    pub fn english_after(&mut self, before: &str) -> bool {
        self.english_after_typed(before, "")
    }
    pub(super) fn english_after_typed(&mut self, before: &str, typed: &str) -> bool {
        if !self.touch
            || self.mode != Mode::EnglishPredict
            || self.privacy != Privacy::Normal
            || self.composing()
        {
            return false;
        }
        self.begin();
        self.selected = 0;
        self.choices.clear();
        let text = tail(before);
        let left =
            text.trim_end_matches(|c: char| c.is_ascii_alphabetic() || c == '\'' || c == '’');
        let word = &text[left.len()..];
        // Suffix-only completions are safe for pre-existing text. A repair
        // must belong entirely to this keyboard and match the client exactly.
        self.replace_english = !typed.is_empty() && typed.is_ascii() && word == typed;
        self.appended = word.replace('’', "'");
        if self.context != left {
            self.english.reset();
            self.context = left.into();
        }
        if self.appended.starts_with('\'')
            || self.appended.is_empty() && !left.ends_with([' ', '\t'])
        {
            self.english.reset();
            return true;
        }
        self.suggest_english();
        true
    }
    fn suggest_english(&mut self) {
        self.selected = 0;
        self.choices = self.english.suggest(
            &self.data.english,
            &self.context,
            &self.appended,
            self.privacy == Privacy::Private,
            !self.replace_english,
        );
        if !self.touch && self.replace_english && self.privacy == Privacy::Normal {
            self.data
                .assist
                .enrich(self.mode, &self.appended, &self.options, &mut self.choices);
        }
        if !self.touch && !self.appended.is_empty() {
            self.rank_desktop();
        }
    }
    pub(super) fn english_anchor(&mut self) {
        if !self.touch
            && self.mode == Mode::EnglishPredict
            && self.privacy == Privacy::Normal
            && self.appended.is_empty()
        {
            self.replace_english = true;
        }
    }

    pub fn english_keys(&self) -> Option<[f32; 26]> {
        if self.mode != Mode::EnglishPredict || self.privacy != Privacy::Normal {
            return None;
        }
        self.english.key_prior(&self.appended)
    }
    fn pick(&mut self, index: usize) {
        if self.palette.is_none()
            && self.learnable
            && self.can_learn()
            && !self.special()
            && (self.segments.is_empty() || self.options.adaptive)
        {
            if let Some(c) = self.choices.get(index) {
                let raw = if self.mode == Mode::EnglishPredict {
                    &self.appended
                } else {
                    &self.input
                };
                if !raw.is_empty()
                    && (self.mode == Mode::EnglishPredict || c.consumed == raw.len())
                    && (self.mode != Mode::EnglishPredict
                        || c.text != *raw
                        || self.options.adaptive && self.english.contains(&c.text))
                {
                    // Only the still-selected segments count. A prior undo has
                    // already restored its keys and removed the discarded text.
                    let mut keys: String = self.segments.iter().map(|s| s.raw.as_str()).collect();
                    keys.push_str(raw);
                    let previous = self.last_choice.take().filter(|last| {
                        self.can_context()
                            && self.options.adaptive
                            && self.mode == last.mode
                            && self.context.trim_end_matches(' ').ends_with(&last.text)
                    });
                    let pick = Selection {
                        mode: self.mode,
                        raw: keys,
                        text: self.prefix() + &c.text,
                        segmented: !self.segments.is_empty(),
                        corrected: index != 0,
                    };
                    self.pending_learning = Some((pick, previous));
                }
            }
        }
        self.accept(index);
    }
    fn accept(&mut self, index: usize) {
        if let Some(values) = &self.palette {
            if let Some(v) = values.get(index) {
                self.last_choice = None;
                self.commit.push_str(v);
                self.clear();
            }
            return;
        }
        let Some(c) = self.choices.get(index).cloned() else {
            return;
        };
        if self.mode == Mode::EnglishPredict {
            let prefix = std::mem::take(&mut self.appended);
            let replace = self.replace_english && !c.text.starts_with(&prefix);
            if replace {
                self.commit.push_str(&c.text);
            } else if let Some(suffix) = c.text.get(prefix.len()..) {
                // Touch proxies cannot atomically replace an arbitrary range.
                // Append only when the retained letters actually match.
                if !c.text[..prefix.len()].eq_ignore_ascii_case(&prefix) {
                    self.clear();
                    return;
                }
                self.commit.push_str(suffix);
            } else {
                self.clear();
                return;
            }
            let space = desktop::token(&c.text);
            self.remember(&c.text);
            if space {
                self.commit.push(' ');
                self.remember(" ");
            }
            self.english_pick = Some((prefix, replace));
            self.clear();
            return;
        }
        if c.consumed == 0 && !self.input.is_empty() || !self.input.is_char_boundary(c.consumed) {
            self.emit(&(self.prefix() + &self.input));
            self.clear();
            return;
        }
        let rest = self.input[c.consumed..].trim_start_matches('\'');
        if rest.is_empty() {
            self.emit(&(self.prefix() + &c.text));
            self.clear();
            if self.touch {
                self.predict_touch();
            }
        } else {
            self.predicted = None;
            let cut = self.input.len() - rest.len();
            let remainder = self
                .spelling
                .as_ref()
                .and_then(|s| s.after(&c.text, cut, rest));
            self.segments.push(Segment {
                raw: self.input[..cut].into(),
                word: c.text,
                remainder: remainder.map(Arc::new),
            });
            self.input = rest.into();
            self.cursor = self.input.len();
            self.refresh();
        }
    }
    pub fn choose(&mut self, revision: u64, index: usize) -> bool {
        self.sync();
        if revision != self.revision || index >= self.page().len() {
            return false;
        }
        let slot = self.page_start() + index;
        self.begin();
        if self.methods.take().is_some() {
            self.switch(self.options.enabled[slot]);
        } else {
            self.pick(slot);
        }
        true
    }

    fn finish(&mut self, raw: bool) {
        if self.palette.is_some() {
            self.clear();
            return;
        }
        // A boundary commits the selected path once. Predictions must never
        // insert themselves on Space, Enter, mode changes or punctuation.
        if self.mode == Mode::EnglishPredict {
            let word = std::mem::take(&mut self.appended);
            self.remember(&word);
        }
        while self.composing() {
            if raw || self.choices.is_empty() || self.special() {
                self.emit(&(self.prefix() + &self.input));
                break;
            }
            self.accept(self.selected);
        }
        self.clear();
    }

    fn settle(&mut self, closing: bool) {
        if self.palette.is_some() || !self.composing() {
            self.clear();
            return;
        }
        // Only a boundary with pending keys reads a preference. A caller
        // that loads the engine without user settings keeps the old ABI.
        match self.data.exits.get().map(|read| read(closing)) {
            None => self.finish(false),
            Some(ExitAction::Raw) => self.finish(true),
            Some(ExitAction::Discard) => {
                let prefix = self.prefix();
                if !prefix.is_empty() {
                    self.emit(&prefix);
                }
                self.clear();
            }
            Some(ExitAction::First) => {
                self.selected = 0;
                self.finish(false);
            }
        }
    }

    fn at_limit(&self) -> bool {
        self.input.len() + self.segments.iter().map(|s| s.raw.len()).sum::<usize>() >= LIMIT
    }

    fn type_char(&mut self, c: char) {
        if self.mode == Mode::EnglishPredict {
            if self.appended.is_empty() {
                self.learnable = self.can_learn();
            }
            // Publish the literal once, even without a model or matches.
            // Only remember the word in prediction context at its boundary.
            self.commit.push(c);
            // A long identifier stops matching after 32 letters, but keep
            // the actual tail for the next word, never a stale prefix.
            if self.appended.len() == 64 {
                self.appended.remove(0);
            }
            self.appended.push(c);
            self.suggest_english();
            return;
        }
        if self.mode == Mode::Wubi
            && self.cursor == self.input.len()
            && !self.input.is_empty()
            && (self.input.len() == 4
                || self
                    .data
                    .wubi
                    .lookup(&format!("{}{c}", self.input), true)
                    .next()
                    .is_none())
        {
            self.finish(false);
        }
        if self.at_limit() {
            if c == '\'' {
                return;
            }
            self.finish(false);
        }
        if self.mode == Mode::Wubi && self.input.len() >= 4 {
            return;
        }
        if self.input.is_empty() && self.segments.is_empty() {
            self.learnable = self.can_learn();
        }
        self.input.insert(self.cursor, c);
        self.cursor += 1;
        self.refresh_edit();
        if self.mode == Mode::Wubi
            && self.input.len() == 4
            && self.choices.len() == 1
            && self.choices[0].hint.is_empty()
        {
            self.accept(0);
        }
    }

    fn undo_word(&mut self) {
        if let Some(Segment { raw, .. }) = self.segments.pop() {
            self.predicted = None;
            self.input.insert_str(0, &raw);
            self.cursor += raw.len();
        }
    }

    fn punctuation(&self, c: char) -> Option<&'static str> {
        if self.mode.foreign() {
            return if self.punctuation && self.mode == Mode::Japanese {
                match c {
                    ',' => Some("、"),
                    '.' => Some("。"),
                    '[' => Some("「"),
                    ']' => Some("」"),
                    _ => None,
                }
            } else {
                None
            };
        }
        if !self.punctuation || self.mode == Mode::EnglishPredict {
            return None;
        }
        Some(match c {
            ',' => "，",
            '.' if self.composing() || !self.context.ends_with(|c: char| c.is_ascii_digit()) => {
                "。"
            }
            '?' => "？",
            '!' => "！",
            ':' => "：",
            ';' => "；",
            '(' => "（",
            ')' => "）",
            '[' => "【",
            ']' => "】",
            '{' => "｛",
            '}' => "｝",
            '<' => "《",
            '>' => "》",
            '\\' => "、",
            '`' => "·",
            '~' => "～",
            '"' => {
                if self.quote_open[0] {
                    "”"
                } else {
                    "“"
                }
            }
            '\'' => {
                if self.quote_open[1] {
                    "’"
                } else {
                    "‘"
                }
            }
            _ => return None,
        })
    }

    fn switch(&mut self, mode: Mode) {
        if self.mode == mode {
            return;
        }
        self.settle(false);
        if mode != Mode::English {
            self.deferred_default = false;
            if mode == Mode::EnglishPredict && self.resume != Mode::EnglishPredict {
                self.before_english = Some(self.resume);
            }
            self.resume = mode;
            if mode != Mode::EnglishPredict && !mode.foreign() {
                self.chinese = mode;
            }
        }
        if mode != Mode::EnglishPredict {
            self.english = Default::default();
        }
        self.mode = mode;
        self.last_choice = None;
        self.context.clear();
    }

    fn toggle_methods(&mut self) {
        if self.methods.take().is_some() || self.options.enabled.is_empty() {
            return;
        }
        let modes = &self.options.enabled;
        // Endonyms keep the list usable even if the UI was set to a
        // language the user doesn't yet understand.
        const NAMES: [&str; Mode::ALL.len()] = [
            "拼音 Pinyin",
            "English",
            "五笔 Wubi",
            "", // reserved for touch
            "English · Tab",
            "日本語",
            "한국어",
            "Español",
            "Français",
            "Deutsch",
            "Português",
            "Русский",
        ];
        self.methods = Some(MethodMenu {
            selected: modes.iter().position(|m| *m == self.mode).unwrap_or(0),
            labels: modes
                .iter()
                .map(|m| desktop::item(NAMES[*m as usize], 0))
                .collect(),
        });
    }

    fn method_action(&self, key: u32, mods: u32) -> Option<Action> {
        use key::*;
        let menu = self.methods.as_ref()?;
        let (i, n, size) = (menu.selected, menu.labels.len(), self.page_size());
        let pick = |index: usize| Action::Mode(self.options.enabled[index]);
        let position = match key {
            ESCAPE | DELETE | BACKSPACE => return Some(Action::Methods),
            RETURN | 32 => return Some(pick(i)),
            49..=57 => {
                let number = (key - 49) as usize;
                if number < self.page().len() {
                    return Some(pick(self.page_start() + number));
                }
                i
            }
            LEFT | UP | TAB if key != TAB || mods & 1 != 0 => (i + n - 1) % n,
            RIGHT | DOWN | TAB => (i + 1) % n,
            HOME => 0,
            END => n - 1,
            PAGE_UP | 45 => self.page_start().checked_sub(size).unwrap_or(i),
            PAGE_DOWN | 61 if self.page_start() + size < n => self.page_start() + size,
            PAGE_DOWN | 61 => i,
            _ => return None,
        };
        Some(Action::MethodCursor(position))
    }

    fn action(&self, key: u32, mods: u32) -> Option<Action> {
        use key::*;
        if self.privacy == Privacy::Secure {
            return None;
        }
        if !self.touch && ((key == F9 && mods & !16 == 3) || (key == METHODS && mods == 0)) {
            return Some(Action::Methods);
        }
        if self.methods.is_some() && mods & !17 == 0 {
            if let Some(action) = self.method_action(key, mods) {
                return Some(action);
            }
        }
        let active = self.composing();
        let visible = active || !self.choices.is_empty();
        let typing = !self.appended.is_empty();
        // XKB, ToUnicodeEx and NSEvent have already resolved Caps Lock.
        // Predictive alphabetic methods accept Caps-Lock printable input.
        let mods =
            if (self.mode == Mode::EnglishPredict || self.mode.foreign() || self.search.is_some())
                && mods & 16 != 0
                && mods & !17 == 0
            {
                0
            } else {
                mods
            };
        let switchable = |m| {
            self.touch || m == Mode::English || (m != Mode::T9 && self.options.enabled.contains(&m))
        };
        let key = match (key, mods) {
            (71 | 103, 3) if !self.touch => NEXT_MODE, // Ctrl + Shift + G
            (59 | 58, 3) if !self.touch => EXPRESSIONS, // Ctrl + Shift + ;
            (46, 2) => PUNCTUATION,                    // Ctrl+.
            (59, 2) if self.touch => PREDICT,
            (F12, 3) => SCHEME, // Ctrl+Shift+F12
            (69 | 101, 3) => {
                let target = if self.mode == Mode::EnglishPredict {
                    self.before_english
                        .filter(|&mode| switchable(mode))
                        .or_else(|| {
                            std::iter::once(self.options.default)
                                .chain(self.options.enabled.iter().copied())
                                .find(|&m| m != Mode::EnglishPredict)
                        })
                        .unwrap_or(Mode::English)
                } else {
                    Mode::EnglishPredict
                };
                return switchable(target).then_some(Action::Mode(target));
            }
            (PREDICT, _) if !self.touch => return None,
            (_, 0 | 1) => key,
            _ => return None,
        };
        match key {
            TOGGLE => {
                return Some(Action::Mode(if self.mode == Mode::English {
                    self.resume
                } else {
                    Mode::English
                }))
            }
            NEXT_MODE if !self.touch => return Some(Action::Mode(self.options.next(self.mode))),
            EXPRESSIONS if self.search.is_some() => return Some(Action::Cancel),
            EXPRESSIONS
                if !self.touch
                    && self.options.tools
                    && !active
                    && !typing
                    && self.mode != Mode::English =>
            {
                return Some(Action::Expressions)
            }
            SET_PINYIN
            | SET_ENGLISH
            | SET_ENGLISH_PREDICT
            | SET_WUBI
            | SET_T9
            | SCHEME
            | SET_MODE..=311 => {
                let target = match key {
                    SET_PINYIN => Mode::Pinyin,
                    SET_ENGLISH => Mode::English,
                    SET_ENGLISH_PREDICT => Mode::EnglishPredict,
                    SET_WUBI => Mode::Wubi,
                    SET_T9 => Mode::T9,
                    SCHEME => {
                        if self.chinese == Mode::Wubi {
                            Mode::Pinyin
                        } else {
                            Mode::Wubi
                        }
                    }
                    _ => *Mode::ALL.get((key - SET_MODE) as usize)?,
                };
                if self.touch && target.foreign() {
                    return None;
                }
                return switchable(target).then_some(Action::Mode(target));
            }
            FINISH if visible || typing => return Some(Action::Finish),
            CLOSE | SWITCH_OUT if visible || typing => {
                return Some(Action::Boundary {
                    closing: key == CLOSE,
                })
            }
            _ => {}
        }
        if self.mode == Mode::English {
            return None;
        }
        if let Some(query) = &self.search {
            // The panel owns its filter. It must never be learned, converted
            // by the underlying language, or submitted on a focus change.
            return Some(match key {
                BACKSPACE if !query.is_empty() => Action::SearchBack,
                ESCAPE | DELETE | BACKSPACE | PREDICT => Action::Cancel,
                RETURN | 32 if !self.choices.is_empty() => Action::Accept(self.selected),
                RETURN | 32 => Action::Cancel,
                65..=90 | 97..=122 if self.mode == Mode::Korean && mods == 1 => {
                    Action::Search((key as u8 as char).to_ascii_uppercase())
                }
                65..=90 | 97..=122 => Action::Search((key as u8 as char).to_ascii_lowercase()),
                39 | 44 | 46 | 59 | 91 | 93 | 96 if self.mode == Mode::Russian => {
                    Action::Search(key as u8 as char)
                }
                49..=57 if ((key - 49) as usize) < self.page().len() => {
                    Action::Accept(self.page_start() + (key - 49) as usize)
                }
                LEFT | UP => Action::Navigate(-1),
                RIGHT | DOWN => Action::Navigate(1),
                TAB => Action::Navigate(if mods == 1 { -1 } else { 1 }),
                PAGE_UP | 45 => Action::Page(-1),
                PAGE_DOWN | 61 => Action::Page(1),
                _ => return None,
            });
        }
        let letter = char::from_u32(key)?;
        if self.special()
            && key < 128
            && (letter.is_ascii_digit() && !self.input.starts_with("vv")
                || "+-*/%().:=".contains(letter))
        {
            return Some(Action::Type(letter));
        }
        if self.mode.foreign()
            && (letter.is_ascii_alphabetic()
                || self.mode == Mode::Russian && "\x60[];',.".contains(letter)
                || (active && matches!(letter, '\'' | '-')))
        {
            return Some(Action::Type(if mods == 1 {
                letter.to_ascii_uppercase()
            } else {
                letter
            }));
        }
        if self.mode == Mode::EnglishPredict && self.palette.is_none() {
            match key {
                ENGLISH_ERASED | ENGLISH_ERASED_BY_CLIENT
                    if !self.touch
                        && typing
                        && (self.replace_english || key == ENGLISH_ERASED_BY_CLIENT)
                        && self.appended.len() <= 32
                        && mods == 0 =>
                {
                    return Some(Action::EnglishErased)
                }
                65..=90 | 97..=122 => {
                    return Some(Action::Type(if mods == 1 {
                        letter.to_ascii_uppercase()
                    } else {
                        letter
                    }))
                }
                39 if typing && !self.appended.ends_with('\'') => return Some(Action::Type('\'')),
                // Digits and punctuation are literal in English. Selection
                // is always explicit (click or Tab), even with a visible list.
                32..=126
                    if typing
                        || visible
                        || self.touch && key == 32 && self.privacy == Privacy::Normal =>
                {
                    return Some(Action::Literal(letter))
                }
                ESCAPE if typing => return Some(Action::Cancel),
                TAB if mods == 0 && !self.choices.is_empty() => {
                    return Some(Action::Accept(self.selected))
                }
                TAB if !visible || self.choices.is_empty() => return None,
                PUNCTUATION => return None,
                _ => {}
            }
        }
        Some(match key {
            PUNCTUATION => Action::Punctuation,
            PREDICT if !active && !typing && self.privacy == Privacy::Normal => Action::Predict,
            ESCAPE if visible => Action::Cancel,
            BACKSPACE | DELETE if self.palette.is_some() => Action::Cancel,
            RETURN if self.palette.is_some() => Action::Accept(self.selected),
            BACKSPACE if active => Action::Back,
            DELETE if active => Action::Delete,
            RETURN if active => Action::Raw,
            LEFT if active => Action::Move(self.cursor.saturating_sub(1)),
            RIGHT if active => Action::Move((self.cursor + 1).min(self.input.len())),
            HOME if active => Action::Move(0),
            END if active => Action::Move(self.input.len()),
            UP if visible => Action::Navigate(-1),
            DOWN if visible => Action::Navigate(1),
            TAB if visible => Action::Navigate(if mods == 1 { -1 } else { 1 }),
            PAGE_UP | 45 if visible => Action::Page(-1),
            PAGE_DOWN | 61 if visible => Action::Page(1),
            32 if visible && (!self.touch || active) => {
                if self.choices.is_empty() {
                    Action::Raw
                } else {
                    Action::Accept(self.selected)
                }
            }
            39 if active && self.mode != Mode::Wubi => Action::Separate,
            50..=57 if self.mode == Mode::T9 && (!visible || active) => Action::Type(letter),
            49 if self.mode == Mode::T9 && active => Action::Separate,
            49..=57 if visible && !self.touch && ((key - 49) as usize) < self.page().len() => {
                Action::Accept(self.page_start() + (key - 49) as usize)
            }
            97..=122 if self.mode != Mode::T9 && mods != 1 => Action::Type(letter),
            33..=126 if active || self.punctuation(letter).is_some() => Action::Literal(letter),
            _ => return None,
        })
    }

    pub fn test(&self, key: u32, mods: u32) -> bool {
        self.action(key, mods).is_some()
    }

    fn resolve_action(&mut self, key: u32, mods: u32) -> Option<Action> {
        let action = self.action(key, mods)?;
        #[cfg(target_os = "linux")]
        if self.pending() {
            // A newer spelling, raw Enter, Escape or application shortcut
            // never waits. Space and digits must be classified again once
            // the current page is known. The length limit can commit, too.
            match action {
                Action::Type(_) if !self.at_limit() => {}
                Action::Separate
                | Action::Back
                | Action::Delete
                | Action::Move(_)
                | Action::Cancel => {}
                Action::Raw if key == key::RETURN => {}
                _ => {
                    self.collect(true);
                    return self.action(key, mods);
                }
            }
        }
        Some(action)
    }

    pub fn key(&mut self, key: u32, mods: u32) -> bool {
        self.sync();
        let Some(action) = self.resolve_action(key, mods) else {
            return false;
        };
        self.begin();
        if !matches!(action, Action::Methods | Action::MethodCursor(_)) {
            self.methods = None;
        }
        if self.palette.is_some() && matches!(action, Action::Type(_) | Action::Literal(_)) {
            self.clear();
        }
        match action {
            Action::Type(c) => self.type_char(c),
            Action::EnglishErased => {
                if key == key::ENGLISH_ERASED_BY_CLIENT {
                    self.replace_english = false;
                }
                self.appended.pop();
                if self.appended.is_empty() {
                    self.clear();
                } else {
                    self.suggest_english();
                }
            }
            Action::Literal(c) => {
                self.finish(false);
                if let Some(s) = self.punctuation(c) {
                    self.emit(s);
                    if c == '"' {
                        self.quote_open[0] ^= true;
                    }
                    if c == '\'' {
                        self.quote_open[1] ^= true;
                    }
                } else {
                    self.emit(&c.to_string());
                }
                if self.touch && c == ' ' && self.mode == Mode::EnglishPredict {
                    self.predict_touch();
                }
            }
            Action::Separate => {
                let b = self.input.as_bytes();
                if self.cursor > 0
                    && b[self.cursor - 1] != b'\''
                    && b.get(self.cursor) != Some(&b'\'')
                {
                    self.type_char('\'');
                }
            }
            Action::Accept(index) => {
                let space = key == 32
                    && self.mode.foreign()
                    && self.mode != Mode::Japanese
                    && self.palette.is_none()
                    && self
                        .choices
                        .get(index)
                        .is_some_and(|c| c.text.chars().any(char::is_alphabetic));
                self.pick(index);
                if space && !self.commit.is_empty() {
                    self.emit(" ");
                }
            }
            Action::Finish => self.finish(false),
            Action::Boundary { closing } => self.settle(closing),
            Action::Raw => self.finish(true),
            Action::Cancel => self.clear(),
            // An unfinished selection is local. Restore exactly its original
            // keys, including separators, without editing the newer suffix.
            Action::Back
                if !self.segments.is_empty()
                    && self.data.undo_pick.get().is_none_or(|enabled| enabled()) =>
            {
                self.undo_word();
                self.refresh_edit();
            }
            Action::Back | Action::Delete => {
                if matches!(action, Action::Back) {
                    if self.cursor > 0 {
                        self.cursor -= 1;
                        self.input.remove(self.cursor);
                    } else {
                        self.undo_word();
                    }
                } else if self.cursor < self.input.len() {
                    self.input.remove(self.cursor);
                }
                // Removing the last letter of a syllable must not leave a
                // leading or doubled separator that blocks all conversions.
                let raw = self.input.as_bytes();
                if raw.get(self.cursor) == Some(&b'\'')
                    && (self.cursor == 0 || raw[self.cursor - 1] == b'\'')
                {
                    self.input.remove(self.cursor);
                }
                if self.input.is_empty() {
                    self.undo_word();
                }
                self.refresh_edit();
            }
            Action::Move(pos) => self.cursor = pos,
            Action::Navigate(by) => {
                let n = self.choices.len();
                if n > 0 {
                    self.selected = (self.selected as i32 + by).rem_euclid(n as i32) as usize;
                }
            }
            Action::Page(by) => {
                let new = self.page_start() as i32 + by * self.page_size() as i32;
                if (0..self.choices.len() as i32).contains(&new) {
                    self.selected = new as usize;
                }
            }
            Action::Mode(mode) => self.switch(mode),
            Action::Methods => self.toggle_methods(),
            Action::MethodCursor(i) => {
                if let Some(menu) = &mut self.methods {
                    menu.selected = i;
                }
            }
            Action::Punctuation => self.punctuation ^= true,
            Action::Expressions => self.filter(String::new()),
            Action::Search(c) => {
                let mut query = self.search.take().unwrap_or_default();
                if query.len() < 48 {
                    query.push(c);
                }
                self.filter(query);
            }
            Action::SearchBack => {
                let mut query = self.search.take().unwrap_or_default();
                query.pop();
                self.filter(query);
            }
            Action::Predict => {
                if self.choices.is_empty() {
                    self.predict_touch();
                } else {
                    self.clear()
                }
            }
        }
        true
    }
}

impl Session {
    fn filter(&mut self, query: String) {
        let mut values = vec![];
        if !query.is_empty() && self.mode.foreign() {
            if let Some(d) = self.data.desktop.get() {
                values = d.expressions(self.mode, &query);
            }
        }
        let fallback = self.data.assist.lookup(&query);
        if values.is_empty() {
            values = fallback;
        } else {
            let mut seen: std::collections::HashSet<_> = values.iter().cloned().collect();
            values.extend(fallback.into_iter().filter(|s| seen.insert(s.clone())));
        }
        self.panel(values);
        self.search = Some(query);
    }
    fn panel(&mut self, values: Vec<String>) {
        self.clear();
        self.choices = values
            .iter()
            .map(|v| {
                let mut label: String = v
                    .chars()
                    .take(64)
                    .map(|c| if c.is_control() { ' ' } else { c })
                    .collect();
                if v.chars().nth(64).is_some() {
                    label.push('…');
                }
                desktop::item(&label, 0)
            })
            .collect();
        self.palette = Some(values);
    }
    pub(super) fn clipboard_enabled(&self) -> bool {
        self.options.clipboard
            && self.methods.is_none()
            && !self.touch
            && !self.trial
            && self.privacy == Privacy::Normal
            && self.mode != Mode::English
            && !self.composing()
            && self.appended.is_empty()
    }
    pub(super) fn clipboard(&mut self, text: &str) -> bool {
        self.sync();
        if !self.clipboard_enabled() || text.len() > 16384 || text.trim().is_empty() {
            return false;
        }
        self.begin();
        let mut values = Vec::new();
        if self.options.otp {
            if let Some(code) = desktop::otp(text) {
                if code != text {
                    values.push(code.into());
                }
            }
        }
        values.push(text.to_string());
        self.panel(values);
        true
    }
}
