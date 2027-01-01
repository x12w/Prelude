use super::{
    calendar,
    decode::{Keyboard, Predictions, Remainder, Source, Spelling, COMPOSE_LIMIT, LIMIT},
    desktop::{self, Selection, Settings},
    runtime::Binding,
    Choice, PredictionRuntime, Resources,
};
use std::sync::{Arc, Mutex};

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

/// Opt-in sharing between desktop editors. Never transfer a draft,
/// surrounding text, prediction context, privacy or learning state.
#[derive(Default)]
pub struct InputSeat(Mutex<Switches>);

#[derive(Default)]
struct Switches {
    language: Option<Language>,
    punctuation: Option<(bool, bool)>, // configured default, user selection
}

#[derive(Clone, Copy)]
struct Language {
    current: Mode,
    resume: Mode,
    chinese: Mode,
    before_english: Option<Mode>,
    default: Mode,
}

impl InputSeat {
    fn switches(&self) -> std::sync::MutexGuard<'_, Switches> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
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
    // A verified cut can still be useful when the sentence model
    // did not produce a full reading. Keep it local to this composition.
    offered_tails: Option<Arc<OfferedTails>>,
    digits: Option<Arc<super::initials::DigitFrame>>,
}

struct OfferedTails {
    keys: String,
    alternatives: Vec<String>,
}

impl OfferedTails {
    // A prefix may start several replies, including alternatives outside
    // the first page. Keep only their one-digit-per-character endings.
    fn numeric(row: &[Choice], selected: &Choice, rest: &str) -> Self {
        let n = selected.consumed + rest.len();
        let alternatives = row
            .iter()
            .take(36)
            .filter(|c| c.consumed == n && c.hint.is_empty())
            .filter_map(|c| c.text.strip_prefix(&selected.text))
            .filter(|tail| tail.chars().count() == rest.len())
            .take(4)
            .map(str::to_owned)
            .collect();
        Self {
            keys: rest.to_owned(),
            alternatives,
        }
    }

    // When an offered word shares the selected opening but is not the
    // winning sentence, validate both sides of that cut independently.
    fn pinyin(data: &Resources, row: &[Choice], pick: &Choice, code: &str) -> Option<Self> {
        let (head, keys) = code.split_at(pick.consumed);
        if keys.len() < 2 || !pick.is_opening(code) || !data.trie.aligns(&pick.text, head, false) {
            return None;
        }
        let alternatives: Vec<_> = row
            .iter()
            .take(36)
            .filter(|c| c.consumed == code.len() && c.hint.is_empty())
            .filter_map(|c| c.text.strip_prefix(&pick.text))
            .filter(|rest| rest.chars().count() >= 2 && data.trie.aligns(rest, keys, true))
            .take(8)
            .map(str::to_owned)
            .collect();
        (!alternatives.is_empty()).then(|| Self {
            keys: keys.into(),
            alternatives,
        })
    }

    fn restore(&self, choices: &mut Vec<Choice>, nine: bool) {
        if self.alternatives.is_empty() {
            return;
        }
        let n = self.keys.len();
        // Pinyin offers extra endings after page two. Protect a further
        // five pages of short choices (the 45 single-character slots).
        // Reserving every cut can bury endings under hundreds of items.
        const PINYIN_GUARD: usize = 7 * PAGE;
        const _: () = assert!(PINYIN_GUARD <= u64::BITS as usize);
        let guard = if nine { 2 * PAGE } else { PINYIN_GUARD };
        let mut cuts = 0u64;
        for (i, c) in choices.iter().take(guard).enumerate().skip(5) {
            if c.consumed < n {
                cuts |= 1 << i;
            }
        }
        // Do not push a matching ending on page one out of view
        // merely to introduce another possible continuation.
        let mut slot = if nine {
            5
        } else {
            choices
                .iter()
                .take(PAGE)
                .rposition(|c| self.alternatives.contains(&c.text))
                .map_or(5, |pos| (pos + 1).max(5))
        };
        let limit = if nine { PAGE } else { PAGE.min(slot + 2) };
        for text in &self.alternatives {
            if slot == limit {
                slot = 2 * PAGE;
            }
            if let Some(at) = choices.iter().position(|c| c.text == *text) {
                let c = &choices[at];
                if at < slot || c.consumed != n || !c.hint.is_empty() {
                    continue;
                }
                choices.remove(at);
            }
            choices.insert(slot.min(choices.len()), Choice::new(text, n));
            slot += 1;
        }
        while cuts != 0 {
            let at = cuts.trailing_zeros() as usize;
            cuts &= cuts - 1;
            if let Some(next) = choices[at..].iter().position(|c| c.consumed < n) {
                choices[at..=at + next].rotate_right(1);
            }
        }
    }
}

struct Decoded {
    predicted: Predictions,
    choices: Vec<Choice>,
    spelling: Option<Spelling>,
}

// Extra variants of a sentence should not crowd out the shorter word that
// splits its leading phrase. Preserve the top five, hints and single keys.
fn keep_word_boundary(choices: &mut [Choice], keys: usize, data: &Resources) {
    if choices.len() <= PAGE {
        return;
    }
    let best = &choices[0];
    if best.consumed != keys || !best.hint.is_empty() || best.text.chars().nth(4).is_none() {
        return;
    }
    let page = &choices[..PAGE];
    let Some(long) = page.iter().find(|c| {
        c.consumed < keys
            && c.hint.is_empty()
            && c.text.chars().nth(2).is_some()
            && best.text.starts_with(&c.text)
    }) else {
        return;
    };
    let Some(at) = choices.iter().take(2 * PAGE).position(|c| {
        c.consumed < long.consumed
            && c.hint.is_empty()
            && c.text.chars().count() == 2
            && long.text.starts_with(&c.text)
    }) else {
        return;
    };
    if at < PAGE {
        return;
    }
    // Prefer a second guess at the same boundary. Avoid crowding
    // out a different whole reading or a variant of the final word.
    let spare = (5..PAGE).rev().find(|&i| {
        let c = &page[i];
        c.consumed == long.consumed
            && c.hint.is_empty()
            && c.text.chars().nth(2).is_some()
            && !best.text.starts_with(&c.text)
    });
    let slot = spare.or_else(|| {
        let short = &choices[at];
        let length = best.text.chars().count();
        let (last, _) = best.text.char_indices().next_back()?;
        let alternative = |c: &Choice| {
            c.consumed == keys
                && c.hint.is_empty()
                && c.text.chars().count() == length
                && !c.text.starts_with(&best.text[..last])
                && !data.trie.known_word(&c.text)
                && !data.fields.as_ref().is_some_and(|f| f.contains(&c.text))
                && !data.dialogue.as_ref().is_some_and(|d| d.contains(&c.text))
        };
        if length == keys {
            // Only borrow space from a majority of guesses repeating
            // the same phrase, and only for a known two-key word.
            if short.consumed != 2
                || !data.trie.known_word(&short.text)
                || page
                    .iter()
                    .filter(|c| {
                        c.consumed == keys && c.hint.is_empty() && c.text.starts_with(&long.text)
                    })
                    .count()
                    <= PAGE / 2
            {
                return None;
            }
            return (5..PAGE).rev().find(|&i| {
                let c = &page[i];
                alternative(c) && c.text.starts_with(&long.text)
            });
        }
        // For longer spellings, only exchange a weak assembly of the
        // same length and opening. Keep other readings of the first
        // word accessible. Require both a high per-character cost and a
        // clear gap from the best path in the existing character model.
        if short.consumed <= 2 || length > keys {
            return None;
        }
        let cost = |c: &Choice| -data.model.score(Default::default(), &c.text).1 / length as f32;
        let mut threshold = 5.0_f32.max(cost(best) + 2.0);
        let mut weakest = None;
        for (i, c) in page.iter().enumerate().skip(5).rev() {
            if c.text.starts_with(&short.text) && alternative(c) {
                let score = cost(c);
                if score > threshold {
                    weakest = Some(i);
                    threshold = score;
                }
            }
        }
        weakest.or_else(|| {
            // Multiple guesses differing only at the first character
            // repeat the same suffix. Keep the stronger reading and
            // offer a verified two-character split in the spare slot.
            let suffix = &best.text[best.text.chars().next()?.len_utf8()..];
            // The stronger variant may be protected in the first five.
            // Count it there, but only ever exchange a later duplicate.
            let mut repeated = (1..PAGE).rev().filter(|&i| {
                let c = &page[i];
                c.text.ends_with(suffix) && alternative(c)
            });
            let weaker = repeated.next().filter(|&i| i >= 5)?;
            // With only one unprotected slot, another initial may be a
            // valid reading (他 / 她 / 它). Only yield to a frequent word.
            let stronger = repeated.next()?;
            let verified = if stronger < 5 {
                data.trie
                    .frequent_word(&short.text, super::decode::HIGH_FREQUENCY)
            } else {
                data.trie.known_word(&short.text)
            };
            verified.then_some(weaker)
        })
    });
    if let Some(slot) = slot {
        choices.swap(slot, at);
    }
}

/// Borrowed view of one editor. Indices are zero-based within the current
/// page and the caret counts Unicode scalar values, as in the C ABI.
pub struct Snapshot<'a> {
    pub revision: u64,
    pub mode: Mode,
    pub punctuation: bool,
    pub composing: bool,
    pub methods: bool,
    pub panel_preedit: bool,
    pub caret: usize,
    pub total: usize,
    pub page: usize,
    pub page_size: usize,
    pub highlighted: usize,
    pub candidates: &'a [Choice],
    /// The last transaction's text. Deliver only for a newly handled edit.
    pub commit: &'a str,
}

pub struct Session {
    data: Arc<super::data::Services>,
    seat: Option<Arc<InputSeat>>,
    models: Binding,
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
        Self::create(data.services.clone(), Binding::Fixed(data), touch, light)
    }

    /// Share updates with other sessions, but pin each unfinished spelling.
    pub fn live(runtime: Arc<PredictionRuntime>, touch: bool, light: bool) -> Self {
        Self::observed(runtime, touch, light, None)
    }

    pub(super) fn observed(
        runtime: Arc<PredictionRuntime>,
        touch: bool,
        light: bool,
        check: Option<super::runtime::Check>,
    ) -> Self {
        Self::create(
            runtime.services.clone(),
            Binding::live(runtime, check),
            touch,
            light,
        )
    }

    fn create(data: Arc<super::data::Services>, models: Binding, touch: bool, light: bool) -> Self {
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
            seat: None,
            models,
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

    pub fn attach_seat(&mut self, seat: Arc<InputSeat>) {
        if !self.touch && self.seat.is_none() {
            self.reset();
            self.seat = Some(seat);
            self.sync();
        }
    }

    // Follow at the next clean input boundary. Invalidate an override when
    // its configured default changes, even when that change is later undone.
    fn follow_seat(&mut self) {
        let Some(seat) = &self.seat else { return };
        if self.secure()
            || self.composing()
            || !self.choices.is_empty()
            || self.methods.is_some()
            || self.palette.is_some()
            || !self.appended.is_empty()
            || self.deferred_default
        {
            return;
        }
        let (language, punctuation) = {
            let mut shared = seat.switches();
            if shared.language.is_some_and(|s| {
                s.default != self.options.default || !self.options.enabled.contains(&s.resume)
            }) {
                shared.language = None;
            }
            if shared
                .punctuation
                .is_some_and(|(default, _)| default != self.options.punctuation)
            {
                shared.punctuation = None;
            }
            (shared.language, shared.punctuation)
        };
        let mut changed = false;
        if let Some(next) = language {
            changed = self.mode != next.current || self.resume != next.resume;
            self.mode = next.current;
            self.resume = next.resume;
            self.chinese = next.chinese;
            self.before_english = next.before_english;
        }
        if let Some((_, value)) = punctuation {
            changed |= self.punctuation != value;
            self.punctuation = value;
        }
        if changed {
            self.reset();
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
    /// The desktop label language. A value of 9 follows the UI process locale.
    pub fn ui_language(&self) -> i32 {
        self.data
            .desktop
            .get()
            .map(|host| host.ui_language())
            .unwrap_or(0)
    }
    pub fn appearance(&self) -> super::desktop::Appearance {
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
    pub fn snapshot(&self) -> Snapshot<'_> {
        let (choices, selected) = self.displayed();
        let page_size = self.page_size();
        Snapshot {
            revision: self.revision,
            mode: self.mode,
            punctuation: self.punctuation,
            composing: self.composing(),
            methods: self.in_methods(),
            panel_preedit: self.panel_preedit(),
            caret: self.caret(),
            total: choices.len(),
            page: selected / page_size,
            page_size,
            highlighted: selected % page_size,
            candidates: self.page(),
            commit: &self.commit,
        }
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
        self.models.release();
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
    pub(super) fn secure(&self) -> bool {
        self.privacy == Privacy::Secure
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
    pub fn sync(&mut self) {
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
        self.follow_seat();
    }
    fn special(&self) -> bool {
        !self.touch
            && self.options.tools
            && self.mode == Mode::Pinyin
            && self.segments.is_empty()
            && self.input.starts_with(['v', 'u'])
    }
    fn special_takes_digit(&self) -> bool {
        let code = &self.input[1..];
        if self.cursor == self.input.len() && code.ends_with('=') {
            return false;
        }
        if self.input.starts_with('u') {
            // Keep numeric strokes and Unicode editable. A hex letter can
            // itself be a stroke (ud) or part of a component name (udada).
            return code.is_empty()
                || code.starts_with('+')
                || code.bytes().any(|b| b.is_ascii_digit())
                || self.choices.len() == 1 && code.bytes().all(|b| b.is_ascii_hexdigit());
        }
        // Named dates/times and vv searches use the normal page shortcuts.
        !code.starts_with(|c: char| c.is_ascii_alphabetic())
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
    pub fn acknowledge(&mut self, rev: u64) -> bool {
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
    pub fn can_context(&self) -> bool {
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
    // Only initials belonging to the current, still uncommitted cuts.
    // A manual full spelling for one character contributes one initial.
    fn picked_initials(&self, numeric: bool) -> String {
        let mut picked = String::new();
        if !numeric
            && !(self.mode == Mode::Pinyin
                && (1..=3).contains(&self.input.len())
                && self
                    .input
                    .bytes()
                    .all(|b| b.is_ascii_lowercase() && !b"aeiouv".contains(&b)))
        {
            return picked;
        }
        for seg in self.segments.iter().rev() {
            if numeric && seg.offered_tails.is_none() || !seg.raw.is_ascii() {
                break;
            }
            let n = seg.word.chars().count();
            if n == seg.raw.len() {
                let from = n.saturating_sub(3 - picked.len());
                picked.insert_str(0, &seg.raw[from..]);
            } else if !numeric
                && n == 1
                && seg
                    .raw
                    .bytes()
                    .next()
                    .is_some_and(|b| b.is_ascii_lowercase())
            {
                picked.insert_str(0, &seg.raw[..1]);
            } else {
                break;
            }
            if picked.len() == 3 {
                break;
            }
        }
        picked
    }
    // Capture only the immutable search inputs. Never let the worker read
    // live editor state, preferences, personal dictionaries or the clipboard.
    fn decoder(&self) -> impl FnOnce() -> Decoded + Send + 'static {
        let data = self.models.get().clone();
        let input = self.input.clone();
        let ctx = self.context.clone() + &self.prefix();
        let prefix_start = self.context.len();
        let spelled_prefix = self.mode == Mode::Pinyin
            && input.len() == 2
            && self.segments.last().is_some_and(|s| {
                s.raw.len() > s.word.chars().count()
                    && s.raw.contains(['a', 'e', 'i', 'o', 'u', 'v'])
            });
        let predicted = self.predicted.clone();
        let suffix = self
            .segments
            .last()
            .and_then(|s| s.remainder.clone())
            .filter(|s| s.keys == input);
        let tails = self
            .segments
            .last()
            .and_then(|s| s.offered_tails.clone())
            .filter(|tails| tails.keys == input);
        let digits = self
            .segments
            .last()
            .filter(|_| self.mode == Mode::T9 && tails.is_some())
            .map(|s| s.raw.clone());
        let chat = self.privacy == Privacy::Normal && self.options.chat;
        let dialogue = self.segments.is_empty() && chat;
        let numeric = digits.is_some();
        let picked = if chat
            && (data.exact.is_some() || data.fields.is_some())
            && !self.segments.is_empty()
            && !crate::review::sensitive(&ctx)
        {
            self.picked_initials(numeric)
        } else {
            String::new()
        };
        let frame = self
            .segments
            .last()
            .filter(|_| chat && digits.is_some() && self.context.is_empty())
            .and_then(|s| s.digits.clone());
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
            let source = if dialogue {
                Source::Dialogue
            } else if prefix_start < ctx.len() {
                Source::Partial {
                    suffix: suffix.as_deref(),
                    digits: digits.as_deref(),
                    selected: &ctx[prefix_start..],
                    spelled_prefix,
                }
            } else {
                Source::Lexicon
            };
            let (mut choices, spelling) =
                data.decode(&input, &ctx, keyboard, width, &mut predicted, source);
            if let Some(tail) = tails {
                tail.restore(&mut choices, digits.is_some());
            }
            if let Some(frame) = frame {
                data.nine
                    .continue_digits(&frame, &data, &ctx, &input, &mut choices);
            }
            if !picked.is_empty() {
                data.offer_picked_terms(
                    &mut choices,
                    &ctx[prefix_start..],
                    &picked,
                    &input,
                    numeric,
                );
            }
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
        if self.mode == Mode::T9 {
            keep_word_boundary(&mut self.choices, self.input.len(), self.models.get());
        }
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
            if self.segments.is_empty() {
                self.predicted = None;
                self.models.release();
            }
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
            self.models.get().wubi(&self.input)
        } else {
            let decode = self.decoder();
            return self.apply_decoded(decode());
        };
        self.decorate();
    }
    fn decorate(&mut self) {
        let n = self.input.len();
        // No desktop shortcuts or single-word learning on a partial window.
        if n > LIMIT && matches!(self.mode, Mode::Pinyin | Mode::T9) {
            return;
        }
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
                data: self.models.get(),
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
                    self.models
                        .get()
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
    pub fn english_anchor(&mut self) {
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
            let predicted = self.predicted.take();
            let cut = self.input.len() - rest.len();
            let remainder = self
                .spelling
                .as_ref()
                .and_then(|s| s.after(&c.text, cut, rest));
            let offered_tails = if self.input.len() > LIMIT {
                None
            } else if self.mode == Mode::Pinyin && cut == c.consumed {
                OfferedTails::pinyin(self.models.get(), &self.choices, &c, &self.input)
                    .map(Arc::new)
            } else {
                (self.mode == Mode::T9
                    && c.is_opening(&self.input)
                    && self.input.bytes().all(|c| (b'2'..=b'9').contains(&c))
                    && self
                        .models
                        .get()
                        .trie
                        .digit_cut(&c.text, &self.input[..cut]))
                .then(|| Arc::new(OfferedTails::numeric(&self.choices, &c, rest)))
            };
            let digits = if offered_tails.is_none() || self.mode != Mode::T9 {
                None
            } else if let Some(segment) = self.segments.last() {
                segment.digits.clone().filter(|_| {
                    segment
                        .offered_tails
                        .as_ref()
                        .is_some_and(|earlier| earlier.keys == self.input)
                })
            } else {
                predicted
                    .and_then(|p| p.digits)
                    .filter(|f| f.accepts(&self.input, ""))
            };
            self.segments.push(Segment {
                offered_tails,
                digits,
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

    fn draft_keys(&self) -> usize {
        self.input.len() + self.segments.iter().map(|s| s.raw.len()).sum::<usize>()
    }

    fn at_limit(&self) -> bool {
        let limit = if matches!(self.mode, Mode::Pinyin | Mode::T9) && !self.special() {
            COMPOSE_LIMIT
        } else {
            LIMIT
        };
        self.draft_keys() >= limit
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
                    .models
                    .get()
                    .wubi
                    .lookup(&format!("{}{c}", self.input), true)
                    .next()
                    .is_none())
        {
            self.finish(false);
        }
        let at_limit = self.at_limit();
        if at_limit {
            if !self.segments.is_empty() && matches!(self.mode, Mode::Pinyin | Mode::T9) {
                // The oldest confirmed piece frees at least one key.
                // Keep newer selections undoable and the unconfirmed
                // suffix editable. This automatic boundary is not a
                // training example, including for the split-off tail.
                let confirmed = self.segments.remove(0);
                self.emit(&confirmed.word);
                self.predicted = None;
                self.learnable = false;
            } else {
                if c == '\'' {
                    return;
                }
                self.finish(false);
            }
        }
        if self.mode == Mode::Wubi && self.input.len() >= 4 {
            return;
        }
        if self.input.is_empty() && self.segments.is_empty() {
            // A displayed touch suggestion still belongs to its original
            // generation. Typing over it starts an independent composition.
            self.models.release();
            self.predicted = None;
            self.learnable = self.can_learn();
        }
        // Only the first LIMIT keys and the separator immediately after
        // them affect the current window. Keep a pending background result
        // valid when typing beyond it, but invalidate the old tap revision.
        let unchanged_window = self.cursor > LIMIT
            && !at_limit
            && matches!(self.mode, Mode::Pinyin | Mode::T9)
            && !self.special();
        self.input.insert(self.cursor, c);
        self.cursor += 1;
        // A long draft can include already selected pieces. Never learn
        // their concatenation as a single word or as a clipped key sequence.
        if self.learnable && self.draft_keys() > LIMIT {
            self.learnable = false;
        }
        if unchanged_window {
            self.selected = 0;
            return;
        }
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
        if let Some(seat) = &self.seat {
            // Only an explicit switch publishes state. Finishing an old
            // composition cannot revert another window's selection.
            seat.switches().language = Some(Language {
                current: mode,
                resume: self.resume,
                chinese: self.chinese,
                before_english: self.before_english,
                default: self.options.default,
            });
        }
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
        if self.secure() {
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
        let special = self.special();
        if special && key < 128 && "+-*/%().:=".contains(letter) {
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
            // The touch strip can still show next-word suggestions after
            // committing a sentence. Only a tap selects one of them.
            50..=57 if self.mode == Mode::T9 => Action::Type(letter),
            49 if self.mode == Mode::T9 && active => Action::Separate,
            49..=57
                if visible
                    && !self.touch
                    && ((key - 49) as usize) < self.page().len()
                    && !(special && self.special_takes_digit()) =>
            {
                Action::Accept(self.page_start() + (key - 49) as usize)
            }
            // Keep unbound digits in the draft instead of committing the raw code.
            48..=57 if special && !self.input.starts_with("vv") => Action::Type(letter),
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
            Action::Punctuation => {
                self.punctuation ^= true;
                if let Some(seat) = &self.seat {
                    seat.switches().punctuation =
                        Some((self.options.punctuation, self.punctuation));
                }
            }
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
    pub fn clipboard_enabled(&self) -> bool {
        self.options.clipboard
            && self.methods.is_none()
            && !self.touch
            && !self.trial
            && self.privacy == Privacy::Normal
            && self.mode != Mode::English
            && !self.composing()
            && self.appended.is_empty()
    }
    pub fn clipboard(&mut self, text: &str) -> bool {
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

#[cfg(test)]
mod ending_tests {
    use super::*;

    #[test]
    fn offered_endings_keep_expanded_prefixes_on_their_pages() {
        let mut row: Vec<Choice> = (0..90)
            .map(|i| Choice::new(&format!("item{i}"), if i < 18 { 3 } else { 1 }))
            .collect();
        let endings = OfferedTails {
            keys: "abc".into(),
            alternatives: vec!["first".into(), "second".into(), "third".into()],
        };
        endings.restore(&mut row, false);
        assert_eq!((&*row[5].text, &*row[6].text), ("first", "second"));
        for i in [18, 26, 35, 44, 53, 62] {
            assert_eq!(row[i].text, format!("item{i}"));
        }
        assert_eq!(row[63].text, "third");
        assert_eq!(row.len(), 93);

        // Repeating a deferred pass cannot introduce duplicates or
        // remove existing short choices.
        endings.restore(&mut row, false);
        assert_eq!(row.len(), 93);
        for name in &endings.alternatives {
            assert_eq!(row.iter().filter(|c| c.text == *name).count(), 1);
        }
    }
}
