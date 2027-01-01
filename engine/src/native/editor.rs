//! Policy shared by the desktop input adapters and their private trial editors.
//! A live adapter owns its application's text. Only PRE_TRIAL keeps a document.
use super::{key, Mode, Session};
use std::ffi::{c_char, CString};

const SHIFT: u32 = 1;
const CAPS: u32 = 16;
pub(super) const READ: u32 = 1;
pub(super) const START_ENGLISH: u32 = 2;

impl Session {
    /// Decide before the host asks its application for surrounding text.
    /// Invalidate a stale English anchor even if reading context is disabled.
    pub fn context_request(&self, key: u32, mods: u32) -> u32 {
        if mods & !(SHIFT | CAPS) != 0
            || !(33..=126).contains(&key)
            || self.mode == Mode::English
            || self.composing()
            || !self.appended.is_empty()
        {
            return 0;
        }
        let start = self.mode == Mode::EnglishPredict && (key as u8).is_ascii_alphabetic();
        let read = self.can_context()
            && (start || self.mode != Mode::EnglishPredict && self.page().is_empty())
            && self.test(key, mods);
        (u32::from(read) * READ) | (u32::from(start) * START_ENGLISH)
    }

    /// The PRE_EN_* edit requested by the last event, and the exact typed
    /// prefix that a client must verify before applying it.
    pub fn english_edit(&self) -> (i32, &str) {
        match &self.english_pick {
            Some((prefix, replace)) => (2 + i32::from(*replace), prefix),
            None => (i32::from(!self.appended.is_empty()), &self.appended),
        }
    }
}

/// UTF-16 boundary before the given end, provided by the native text toolkit.
pub(super) type Previous = extern "C" fn(*const c_char, usize) -> usize;

#[derive(Default)]
pub(super) struct Trial {
    text: CString,
    pub previous: Option<Previous>,
}

impl Trial {
    pub fn text(&self) -> &str {
        self.text.to_str().unwrap()
    }

    pub fn c_str(&self) -> *const c_char {
        self.text.as_ptr()
    }

    pub fn clear(&mut self, session: &mut Session) {
        session.reset();
        self.text = CString::default();
    }

    /// Translate a host grapheme boundary to a UTF-8 byte index. Without a
    /// toolkit (or on a bad offset), fall back to an intact Unicode scalar.
    fn boundary(&self, end: usize) -> usize {
        let at = self
            .previous
            .map_or(end, |previous| previous(self.c_str(), end));
        let mut units = 0;
        let mut fallback = 0;
        for (byte, c) in self.text().char_indices() {
            if units >= end {
                break;
            }
            if units == at {
                return byte;
            }
            fallback = byte;
            units += c.len_utf16();
        }
        fallback
    }

    fn append(&mut self, remove: usize, insert: &str) {
        if insert.is_empty() && remove == 0 {
            return;
        }
        let keep = self.text().len() - remove;
        let mut text = std::mem::take(&mut self.text).into_bytes();
        text.truncate(keep);
        text.extend_from_slice(insert.as_bytes());
        self.text = CString::new(text).unwrap();
        let units = self.text().encode_utf16().count();
        if units > 2048 {
            let from = self.boundary(units - 1024 + 1);
            self.text = CString::new(&self.text()[from..]).unwrap();
        }
    }

    fn deliver(&mut self, session: &mut Session) {
        let mut remove = 0;
        if let Some((prefix, replace)) = &session.english_pick {
            if !self.text().ends_with(prefix) {
                session.reset();
                return;
            }
            if *replace {
                remove = prefix.len();
            }
        }
        self.append(remove, &session.commit);
    }

    pub fn choose(&mut self, session: &mut Session, revision: u64, index: i32) -> bool {
        if index < 0 || !session.choose(revision, index as usize) {
            return false;
        }
        self.deliver(session);
        true
    }

    pub fn key(&mut self, session: &mut Session, code: u32, mods: u32, literal: u32) -> bool {
        session.sync();
        if session.secure() {
            return false;
        }
        let request = session.context_request(code, mods);
        if request & READ != 0 {
            session.set_context(self.text());
            if request & START_ENGLISH != 0 {
                session.english_anchor();
            }
        }
        if code != 0 && session.key(code, mods) {
            self.deliver(session);
            return true;
        }
        if code == key::BACKSPACE && mods == 0 && !self.text().is_empty() {
            let at = self.boundary(self.text().encode_utf16().count());
            let removed = &self.text()[at..];
            let shorten = removed.len() == 1 && session.appended.ends_with(removed);
            self.append(removed.len(), "");
            if !shorten || !session.key(key::ENGLISH_ERASED, 0) {
                session.reset();
            }
            return true;
        }
        // An application shortcut or movement invalidates an English
        // anchor, but it must not swallow the event or discard a live draft.
        if !session.composing() && (!session.appended.is_empty() || !session.page().is_empty()) {
            session.reset();
        }
        if code < key::BACKSPACE && mods & !(SHIFT | CAPS) == 0 {
            if let Some(c) = char::from_u32(literal).filter(|c| !c.is_control()) {
                self.append(0, c.encode_utf8(&mut [0; 4]));
                return true;
            }
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::native::{tests::fixture, Privacy};

    fn setup() -> (Trial, Session) {
        let mut session = Session::new(fixture(), false, false);
        session.as_trial();
        (Trial::default(), session)
    }

    #[test]
    fn document_is_independent_of_composition_and_stale_clicks() {
        let (mut trial, mut s) = setup();
        assert_eq!(s.context_request('n' as u32, 0), READ);
        assert_eq!(s.context_request('n' as u32, 2), 0);
        for c in "nihao".chars() {
            assert!(trial.key(&mut s, c as u32, 0, c as u32));
            assert_eq!(s.context_request('x' as u32, 0), 0);
        }
        let revision = s.revision;
        assert!(!trial.choose(&mut s, revision - 1, 0));
        assert_eq!(trial.text(), "");
        assert!(trial.choose(&mut s, revision, 0));
        assert!(!trial.choose(&mut s, revision, 0));
        s.reset();
        assert_eq!(trial.text(), "你好");
        assert!(trial.key(&mut s, key::BACKSPACE, 0, 0));
        assert_eq!(trial.text(), "你");
        trial.clear(&mut s);
        assert_eq!(trial.text(), "");
        assert!(!trial.key(&mut s, key::BACKSPACE, 0, 0));
    }

    #[test]
    fn anchor_and_fallback_respect_context_and_privacy() {
        let (mut trial, mut s) = setup();
        s.mode = Mode::EnglishPredict;
        let a = 'A' as u32;
        assert_eq!(s.context_request(a, SHIFT | CAPS), READ | START_ENGLISH);
        assert_eq!(s.context_request(' ' as u32, 0), 0);
        assert_eq!(s.context_request('1' as u32, 0), 0);
        s.set_privacy(Privacy::Private);
        assert_eq!(s.context_request(a, 0) & READ, 0);
        s.set_privacy(Privacy::Secure);
        assert!(!trial.key(&mut s, a, 0, a));
        assert!(!trial.key(&mut s, 0, 0, 0x1f642));
        s.set_privacy(Privacy::Normal);
        s.mode = Mode::English;
        assert_eq!(s.context_request(a, 0), 0);
        assert!(!trial.key(&mut s, a, 2, a));
        assert!(!trial.key(&mut s, 0, 0, 0xd800));
        assert!(!trial.key(&mut s, 0, 0, '\n' as u32));
        assert_eq!(trial.text(), "");
        assert!(trial.key(&mut s, a, SHIFT, a));
        assert_eq!(trial.text(), "A");
    }

    #[test]
    fn unhandled_keys_preserve_drafts_but_invalidate_english_anchors() {
        let (mut trial, mut s) = setup();
        assert_eq!(s.context_request('A' as u32, CAPS), 0);
        assert!(trial.key(&mut s, 'n' as u32, 0, 0));
        assert!(trial.key(&mut s, 0, 0, '🙂' as u32));
        assert_eq!(trial.text(), "🙂");
        assert!(s.composing());
        assert!(trial.key(&mut s, key::RETURN, 0, 0));
        assert_eq!(trial.text(), "🙂n");

        trial.clear(&mut s);
        s.mode = Mode::EnglishPredict;
        assert!(trial.key(&mut s, 'h' as u32, 0, 0));
        assert!(!s.appended.is_empty());
        assert!(!trial.key(&mut s, 's' as u32, 2, 's' as u32));
        assert!(s.appended.is_empty());
        assert_eq!(trial.text(), "h");
    }

    #[test]
    fn guard_both_kinds_of_english_completion() {
        let (mut trial, mut s) = setup();
        for replace in [false, true] {
            trial.clear(&mut s);
            trial.append(0, "输入 he");
            for (prefix, expected) in [("ha", "输入 he"), ("he", "输入 hello")] {
                s.english_pick = Some((prefix.into(), replace));
                s.commit = if replace { "hello" } else { "llo" }.into();
                trial.deliver(&mut s);
                assert_eq!(trial.text(), expected);
            }
        }
    }

    #[test]
    fn bounded_unicode_and_grapheme_deletion() {
        let (mut trial, mut s) = setup();
        trial.append(0, &"a".repeat(1024));
        trial.append(0, "🙂");
        trial.append(0, &"b".repeat(1023));
        assert_eq!(trial.text(), format!("🙂{}", "b".repeat(1023)));
        trial.clear(&mut s);
        trial.append(0, "👩‍🚀e\u{301}");
        extern "C" fn previous(_text: *const c_char, end: usize) -> usize {
            if end == 7 {
                5
            } else {
                0
            }
        }
        trial.previous = Some(previous);
        assert!(trial.key(&mut s, key::BACKSPACE, 0, 0));
        assert_eq!(trial.text(), "👩‍🚀");
        assert!(trial.key(&mut s, key::BACKSPACE, 0, 0));
        assert_eq!(trial.text(), "");
    }
}
