//! The host owns the line being edited. Only the input engine knows how
//! to convert, switch methods, page, move a spelling caret or undo a pick.
use super::keys::{Action, MAX_TEXT};
use crate::protocol::{Event, Frame, Input};
use shurufa_engine::native::key;
use std::io;

pub struct Line {
    pub text: String,
    pub frame: Frame,
    pub help: bool,
    pub full: bool,
}

pub enum Result {
    Continue,
    Send,
    Cancel,
}

pub fn safe(c: char) -> bool {
    !c.is_control() && !matches!(c, '\u{2028}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
}

impl Line {
    pub fn new(input: &mut dyn Input) -> io::Result<Self> {
        Ok(Self {
            text: String::new(),
            frame: input.send(Event::Reset {})?,
            help: false,
            full: false,
        })
    }

    fn append(&mut self, literal: &str) {
        let clean: String = literal.chars().filter(|&c| safe(c)).collect();
        if clean.len() <= MAX_TEXT - self.text.len() {
            self.text.push_str(&clean);
        } else {
            self.full = true;
        }
    }

    fn key(&mut self, input: &mut dyn Input, code: u32, mods: u32) -> io::Result<bool> {
        let frame = input.send(Event::Key { key: code, mods })?;
        self.append(&frame.commit);
        self.frame = frame;
        Ok(self.frame.handled)
    }

    pub fn apply(&mut self, input: &mut dyn Input, action: Action) -> io::Result<Result> {
        if self.help {
            self.help = false;
            if matches!(action, Action::Escape | Action::Help) {
                return Ok(Result::Continue);
            }
        }
        self.full = false;
        match action {
            Action::Abort => return Ok(Result::Cancel),
            Action::Escape => {
                if !self.key(input, key::ESCAPE, 0)? {
                    return Ok(Result::Cancel);
                }
            }
            Action::Help => self.help = true,
            Action::Mouse(..) => {}
            Action::Accept if self.frame.methods => {
                self.key(input, key::RETURN, 0)?;
            }
            Action::Accept => {
                if self.frame.composing {
                    self.key(input, key::FINISH, 0)?;
                }
                if !self.full {
                    return Ok(Result::Send);
                }
            }
            Action::Text(text) => {
                self.key(input, key::FINISH, 0)?;
                self.append(&text);
            }
            Action::Key(code, mods) => {
                if !self.key(input, code, mods)? {
                    match code {
                        key::BACKSPACE => {
                            if self.text.pop().is_some() {
                                self.key(input, key::ENGLISH_ERASED_BY_CLIENT, 0)?;
                            }
                        }
                        32..=126 => self.append(&(code as u8 as char).to_string()),
                        _ => {}
                    }
                }
            }
        }
        Ok(Result::Continue)
    }
}
