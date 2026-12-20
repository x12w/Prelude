use super::{decode::LIMIT, Choice, Resources};
use std::sync::Arc;

pub const PAGE: usize = 9;

#[derive(Clone, Copy, PartialEq, Debug)]
#[repr(i32)]
pub enum Mode {
    Pinyin,
    English,
    Wubi,
    T9,
    EnglishPredict,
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
}

pub(super) fn tail(s: &str) -> &str {
    &s[s.char_indices().rev().nth(63).map_or(0, |(i, _)| i)..]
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
    Punctuation,
    Predict,
}

pub struct Session {
    data: Arc<Resources>,
    touch: bool,
    auto_next: bool,
    pub(super) passive: bool,
    width: usize,
    privacy: Privacy,
    chinese: Mode,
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
    predicted: Option<Vec<(String, f32)>>,
    // Converted segments stay provisional until all the input is consumed.
    // Preserve exactly the keys they replaced so Backspace can undo a pick.
    segments: Vec<(String, String)>,
    input: String,
    cursor: usize,
    quote_open: [bool; 2],
}

impl Session {
    pub fn new(data: Arc<Resources>, touch: bool, light: bool) -> Self {
        Self {
            data,
            touch,
            auto_next: false,
            passive: false,
            width: if light { 6 } else { 24 },
            privacy: Privacy::Normal,
            chinese: Mode::Pinyin,
            resume: Mode::Pinyin,
            english: Default::default(),
            appended: String::new(),
            replace_english: false,
            english_pick: None,
            mode: Mode::Pinyin,
            punctuation: true,
            revision: 1,
            choices: vec![],
            selected: 0,
            commit: String::new(),
            context: String::new(),
            predicted: None,
            segments: vec![],
            input: String::new(),
            cursor: 0,
            quote_open: [false; 2],
        }
    }

    pub fn composing(&self) -> bool {
        !self.input.is_empty() || !self.segments.is_empty()
    }
    fn prefix(&self) -> String {
        self.segments
            .iter()
            .map(|(_, word)| word.as_str())
            .collect()
    }
    pub fn preedit(&self) -> String {
        self.prefix() + &self.input
    }
    pub fn caret(&self) -> usize {
        self.segments
            .iter()
            .map(|(_, w)| w.chars().count())
            .sum::<usize>()
            + self.cursor
    }
    fn page_start(&self) -> usize {
        self.selected / PAGE * PAGE
    }
    pub fn page(&self) -> &[Choice] {
        let start = self.page_start();
        &self.choices[start..(start + PAGE).min(self.choices.len())]
    }
    fn begin(&mut self) {
        self.revision = self.revision.wrapping_add(1);
        self.commit.clear();
        self.english_pick = None;
    }
    fn clear(&mut self) {
        self.passive = false;
        self.predicted = None;
        self.english.reset();
        self.appended.clear();
        self.replace_english = false;
        self.input.clear();
        self.segments.clear();
        self.cursor = 0;
        self.selected = 0;
        self.choices.clear();
    }
    pub fn reset(&mut self) {
        self.begin();
        self.clear();
        self.english = Default::default();
        self.context.clear();
        self.quote_open = [false; 2];
    }
    pub fn set_privacy(&mut self, privacy: Privacy) {
        if self.privacy != privacy {
            self.reset();
            self.privacy = privacy;
        }
    }
    /// Desktop next-word previews are clickable, but must leave application
    /// navigation and literal keys alone until the user requests selection.
    pub fn set_auto_next(&mut self, enabled: bool) {
        self.auto_next = enabled && !self.touch;
        if !self.auto_next && self.passive {
            self.begin();
            self.clear();
        }
    }
    pub fn set_context(&mut self, value: &str) {
        if self.privacy != Privacy::Normal || self.composing() || !self.appended.is_empty() {
            return;
        }
        let value = tail(value);
        if value != self.context {
            self.begin();
            self.clear();
            self.context = value.into();
        }
    }
    fn emit(&mut self, text: &str) {
        self.commit.push_str(text);
        self.remember(text);
    }
    fn remember(&mut self, text: &str) {
        if self.privacy == Privacy::Normal {
            self.context.push_str(text);
            self.context = tail(&self.context).into();
        }
    }
    fn refresh(&mut self) {
        self.passive = false;
        self.selected = 0;
        self.choices = if self.input.is_empty() {
            vec![]
        } else if self.mode == Mode::Wubi {
            self.data.wubi(&self.input)
        } else {
            let ctx = self.context.clone() + &self.prefix();
            let predicted = self
                .predicted
                .get_or_insert_with(|| self.data.next_words(&ctx));
            self.data.decode(
                &self.input,
                &ctx,
                self.mode == Mode::T9,
                self.width,
                predicted,
                self.privacy == Privacy::Normal && self.segments.is_empty(),
            )
        };
        if self.mode == Mode::Pinyin && self.privacy == Privacy::Normal && self.segments.is_empty()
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
    fn predict(&mut self) {
        if self.privacy == Privacy::Normal && self.mode != Mode::English && !self.composing() {
            self.selected = 0;
            self.choices = if self.mode == Mode::EnglishPredict {
                self.english
                    .suggest(&self.data.english, &self.context, "", false, false)
            } else {
                self.data.predict(&self.context)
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
    fn accept(&mut self, index: usize) {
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
            self.commit.push(' ');
            self.remember(&c.text);
            self.remember(" ");
            self.english_pick = Some((prefix, replace));
            self.clear();
            return;
        }
        let rest = self.input[c.consumed..].trim_start_matches('\'');
        if rest.is_empty() {
            self.emit(&(self.prefix() + &c.text));
            self.clear();
            if self.touch || self.auto_next {
                self.predict();
                self.passive = self.auto_next && !self.choices.is_empty();
            }
        } else {
            self.predicted = None;
            self.segments
                .push((self.input[..self.input.len() - rest.len()].into(), c.text));
            self.input = rest.into();
            self.cursor = self.input.len();
            self.refresh();
        }
    }
    pub fn choose(&mut self, revision: u64, index: usize) -> bool {
        if revision != self.revision || index >= self.page().len() {
            return false;
        }
        self.begin();
        self.accept(self.page_start() + index);
        true
    }

    fn finish(&mut self, raw: bool) {
        // A boundary commits the selected path once. Predictions must never
        // insert themselves on Space, Enter, mode changes or punctuation.
        if self.mode == Mode::EnglishPredict {
            let word = std::mem::take(&mut self.appended);
            self.remember(&word);
        }
        while self.composing() {
            if raw || self.choices.is_empty() {
                self.emit(&self.preedit());
                break;
            }
            self.accept(self.selected);
        }
        self.clear();
    }

    fn settle(&mut self, closing: bool) {
        if !self.composing() {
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

    fn type_char(&mut self, c: char) {
        if self.mode == Mode::EnglishPredict {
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
        let length = self.input.len() + self.segments.iter().map(|(k, _)| k.len()).sum::<usize>();
        if length >= LIMIT {
            if c == '\'' {
                return;
            }
            self.finish(false);
        }
        if self.mode == Mode::Wubi && self.input.len() >= 4 {
            return;
        }
        self.input.insert(self.cursor, c);
        self.cursor += 1;
        self.refresh();
        if self.mode == Mode::Wubi
            && self.input.len() == 4
            && self.choices.len() == 1
            && self.choices[0].hint.is_empty()
        {
            self.accept(0);
        }
    }

    fn undo_word(&mut self) {
        if let Some((raw, _)) = self.segments.pop() {
            self.predicted = None;
            self.input.insert_str(0, &raw);
            self.cursor += raw.len();
        }
    }

    fn punctuation(&self, c: char) -> Option<&'static str> {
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
            '<' => "《",
            '>' => "》",
            '\\' => "、",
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

    fn action(&self, key: u32, mods: u32) -> Option<Action> {
        use key::*;
        if self.privacy == Privacy::Secure {
            return None;
        }
        let active = self.composing();
        let visible = active || (!self.passive && !self.choices.is_empty());
        let typing = !self.appended.is_empty();
        // XKB, ToUnicodeEx and NSEvent have already resolved Caps Lock.
        // Only predictive English accepts Caps-Lock printable input.
        let mods = if self.mode == Mode::EnglishPredict && mods & 16 != 0 && mods & !17 == 0 {
            0
        } else {
            mods
        };
        let key = match (key, mods) {
            (46, 2) => PUNCTUATION, // Ctrl+.
            (59, 2) => PREDICT,     // Ctrl+;
            (F12, 3) => SCHEME,     // Ctrl+Shift+F12
            (69 | 101, 3) => {
                return Some(Action::Mode(if self.mode == Mode::EnglishPredict {
                    self.chinese
                } else {
                    Mode::EnglishPredict
                }))
            }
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
            SET_PINYIN => return Some(Action::Mode(Mode::Pinyin)),
            SET_ENGLISH => return Some(Action::Mode(Mode::English)),
            SET_ENGLISH_PREDICT => return Some(Action::Mode(Mode::EnglishPredict)),
            SET_WUBI => return Some(Action::Mode(Mode::Wubi)),
            SET_T9 if self.touch => return Some(Action::Mode(Mode::T9)),
            SCHEME => {
                return Some(Action::Mode(if self.chinese == Mode::Wubi {
                    Mode::Pinyin
                } else {
                    Mode::Wubi
                }))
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
        let letter = char::from_u32(key)?;
        if self.mode == Mode::EnglishPredict {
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
                32..=126 if typing || visible || key == 32 && self.privacy == Privacy::Normal => {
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
            ESCAPE if visible || self.passive => Action::Cancel,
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
            50..=57 if self.mode == Mode::T9 => Action::Type(letter),
            49 if self.mode == Mode::T9 && active => Action::Separate,
            49..=57 if visible && !self.touch => {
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

    pub fn key(&mut self, key: u32, mods: u32) -> bool {
        let Some(action) = self.action(key, mods) else {
            return false;
        };
        self.begin();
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
                if c == ' ' && self.mode == Mode::EnglishPredict {
                    self.predict();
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
            Action::Accept(index) => self.accept(index),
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
                self.refresh();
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
                self.refresh();
            }
            Action::Move(pos) => self.cursor = pos,
            Action::Navigate(by) => {
                let n = self.choices.len();
                if n > 0 {
                    self.selected = (self.selected as i32 + by).rem_euclid(n as i32) as usize;
                }
            }
            Action::Page(by) => {
                let new = self.page_start() as i32 + by * PAGE as i32;
                if (0..self.choices.len() as i32).contains(&new) {
                    self.selected = new as usize;
                }
            }
            Action::Mode(mode) => {
                if self.mode == mode {
                    return true;
                }
                self.settle(false);
                if mode != Mode::English {
                    self.resume = mode;
                    if mode != Mode::EnglishPredict {
                        self.chinese = mode;
                    }
                }
                if mode != Mode::EnglishPredict {
                    self.english = Default::default();
                }
                self.mode = mode;
                self.context.clear();
            }
            Action::Punctuation => self.punctuation ^= true,
            Action::Predict => {
                if self.passive {
                    self.passive = false;
                } else if self.choices.is_empty() {
                    self.predict()
                } else {
                    self.clear()
                }
            }
        }
        true
    }
}
