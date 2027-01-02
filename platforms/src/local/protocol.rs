//! Versioned line protocol. It contains editor actions, never paths,
//! clipboard contents, network requests or commands to run on the server.
use super::{
    theme::{Source, Theme},
    Host,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use shurufa_engine::native::{key, Privacy, Session};
use std::{
    collections::BTreeMap,
    io::{self, BufRead, Read, Write},
};

/// Version 1 has one input context per connection and strictly ordered replies.
/// Version 2 adds the greeting, several contexts and surrounding text. Both
/// share events, frames and limits, and are accepted on the same endpoint.
const VERSION: u8 = 1;
const VERSION2: u8 = 2;
const CONTEXTS: usize = 64;
pub const CONTEXT_CHARS: usize = 256;
const REQUEST_LIMIT: usize = 4096;
const REPLY_LIMIT: usize = 65536;
/// Both directions of a desktop connection, which can carry pasted text.
const DESKTOP_LIMIT: usize = 131072;

#[derive(Serialize, Deserialize)]
struct Request {
    v: u8,
    #[serde(flatten)]
    event: Event,
}

/// `c` names an input context, 0 is always open. `id` is echoed so that a
/// client can match a reply without counting lines.
#[derive(Serialize, Deserialize)]
struct Envelope {
    v: u8,
    #[serde(default)]
    id: u64,
    #[serde(default)]
    c: u32,
}

#[derive(Serialize, Deserialize, Debug)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
enum Control {
    /// `desktop` asks for what an in-process frontend would query directly:
    /// key tests, verified English edits and pasted text. Older clients never
    /// see these fields.
    Hello {
        #[serde(default)]
        desktop: bool,
    },
    /// Share switches and the resolved system theme at a desktop input
    /// boundary. Surrounding text, privacy and drafts remain per context.
    Seat {
        #[serde(default)]
        dark: Option<bool>,
    },
    Open {},
    Close {},
    /// Text immediately before the caret. Only replaces older context, and is
    /// ignored in a private or secure context.
    Context {
        before: String,
    },
    /// Whether a key would be handled, without applying it. Desktop only, as
    /// are the next two.
    Probe {
        key: u32,
        #[serde(default)]
        mods: u32,
    },
    /// The client can verify and replace the English word that starts here.
    Anchor {},
    /// Text of an explicit paste shortcut, offered for selection.
    Clipboard {
        text: String,
    },
}

/// Follows a frame on a desktop connection. `request` answers a probe with
/// PRE_CONTEXT_* flags, `edit` and `prefix` describe a PRE_EN_* edit.
#[derive(Debug, Default, Serialize, Deserialize)]
pub struct Desktop {
    pub context: bool,
    pub paste: bool,
    pub request: u32,
    pub edit: i32,
    pub prefix: String,
}

#[derive(Debug, Serialize, Deserialize)]
struct Greeting {
    v: u8,
    id: u64,
    versions: [u8; 2],
    contexts: usize,
    learning: bool,
    #[serde(default)]
    seat: bool,
}

#[derive(Serialize, Deserialize, Debug)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum Event {
    View {},
    Key {
        key: u32,
        #[serde(default)]
        mods: u32,
    },
    Select {
        revision: u64,
        index: usize,
    },
    Reset {},
    Privacy {
        level: Level,
    },
    Ack {
        revision: u64,
    },
}

impl Event {
    fn can_commit(&self) -> bool {
        matches!(self, Self::Key { .. } | Self::Select { .. })
    }
}

#[derive(Clone, Copy, Serialize, Deserialize, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Level {
    Private,
    Secure,
    Profile,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct Candidate {
    pub text: String,
    pub hint: String,
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Frame {
    pub v: u8,
    #[serde(default)]
    pub theme: Theme,
    #[serde(default)]
    pub ui_language: i32,
    pub handled: bool,
    pub revision: u64,
    pub mode: String,
    pub punctuation: bool,
    pub composing: bool,
    pub panel_preedit: bool,
    pub methods: bool,
    pub caret: usize,
    pub preedit: String,
    pub commit: String,
    pub page: usize,
    pub page_size: usize,
    pub total: usize,
    pub highlighted: usize,
    pub candidates: Vec<Candidate>,
}

/// In-process clients do not serialize or need a socket. A connected client
/// uses the same event semantics and never silently replays a failed edit.
pub trait Input {
    fn send(&mut self, event: Event) -> io::Result<Frame>;
    /// A new input host is ready at the original socket. Editors choose
    /// when their current transaction is safe to leave.
    fn replaced(&self) -> bool {
        false
    }
    /// Optional hint. A host that predates version 2 keeps its own history.
    fn context(&mut self, _before: &str) -> io::Result<()> {
        Ok(())
    }
}

#[derive(Default)]
pub(super) struct Seat {
    switches: std::sync::Arc<shurufa_engine::native::InputSeat>,
    system_theme: std::sync::atomic::AtomicU8,
}

pub struct Editor {
    seat: Option<std::sync::Arc<Seat>>,
    session: Session,
    theme: std::sync::Arc<Source>,
    allow_learning: bool,
}

impl Editor {
    pub(super) fn new(host: &Host) -> Self {
        let mut session = host.engine.session(false, false);
        session.set_privacy(Privacy::Private);
        Self {
            session,
            seat: None,
            theme: host.theme.clone(),
            allow_learning: host.allow_learning,
        }
    }
}

impl Input for Editor {
    fn context(&mut self, before: &str) -> io::Result<()> {
        self.session.sync();
        self.session.set_context(before);
        Ok(())
    }

    fn send(&mut self, event: Event) -> io::Result<Frame> {
        let session = &mut self.session;
        let edit = event.can_commit();
        let handled = match event {
            Event::Key { key, mods } => session.key(key, mods),
            Event::Select { revision, index } => session.choose(revision, index),
            Event::Reset {} => {
                session.sync();
                session.reset();
                true
            }
            Event::Privacy {
                level: Level::Profile,
            } if !self.allow_learning => false,
            Event::Privacy { level } => {
                session.set_privacy(match level {
                    Level::Secure => Privacy::Secure,
                    Level::Profile => Privacy::Normal,
                    Level::Private => Privacy::Private,
                });
                true
            }
            Event::Ack { revision } => {
                session.sync();
                self.allow_learning && session.acknowledge(revision)
            }
            Event::View {} => {
                session.sync();
                false
            }
        };
        Ok(self.frame(handled, edit))
    }
}

impl Editor {
    fn frame(&self, handled: bool, edit: bool) -> Frame {
        let session = &self.session;
        let view = session.snapshot();
        let mut theme = self.theme.read(session.appearance());
        if let Some(seat) = &self.seat {
            if theme.theme == 0 {
                theme.theme = seat
                    .system_theme
                    .load(std::sync::atomic::Ordering::Relaxed)
                    .into();
            }
        }
        Frame {
            v: VERSION,
            theme,
            ui_language: session.ui_language(),
            handled,
            revision: view.revision,
            mode: view.mode.code().into(),
            punctuation: view.punctuation,
            composing: view.composing,
            methods: view.methods,
            panel_preedit: view.panel_preedit,
            caret: view.caret,
            preedit: session.preedit(),
            // A view, a rejected key or a stale click cannot duplicate a commit.
            commit: if handled && edit {
                view.commit.into()
            } else {
                String::new()
            },
            page: view.page,
            page_size: view.page_size,
            total: view.total,
            highlighted: view.highlighted,
            candidates: view
                .candidates
                .iter()
                .map(|c| Candidate {
                    text: c.text.clone(),
                    hint: c.hint.clone(),
                })
                .collect(),
        }
    }

    fn probe(&mut self, key: u32, mods: u32) -> (Frame, u32) {
        self.session.sync();
        let request = self.session.context_request(key, mods);
        let handled = self.session.test(key, mods);
        (self.frame(handled, false), request)
    }

    fn desktop(&self, request: u32) -> Desktop {
        let (edit, prefix) = self.session.english_edit();
        Desktop {
            context: self.session.can_context(),
            paste: self.session.clipboard_enabled(),
            request,
            edit,
            prefix: prefix.into(),
        }
    }
}

fn invalid() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid local input frame")
}

fn request(bytes: &[u8]) -> Option<Event> {
    let request: Request = serde_json::from_slice(bytes).ok()?;
    if request.v != VERSION {
        return None;
    }
    valid(request.event)
}

fn valid(event: Event) -> Option<Event> {
    match event {
        Event::Key { key, mods } if !known(key, mods) => None,
        event => Some(event),
    }
}

fn known(k: u32, mods: u32) -> bool {
    mods <= 31
        && (matches!(k, 32..=126 | key::BACKSPACE..=key::METHODS)
            || (key::SET_MODE..key::SET_MODE + shurufa_engine::native::Mode::ALL.len() as u32)
                .contains(&k))
}

fn read_line(reader: &mut impl BufRead, limit: usize) -> io::Result<Option<Vec<u8>>> {
    let mut bytes = vec![];
    let size = reader
        .take(limit as u64 + 1)
        .read_until(b'\n', &mut bytes)?;
    match size {
        0 => Ok(None),
        n if n <= limit && bytes.last() == Some(&b'\n') => Ok(Some(bytes)),
        _ => Err(invalid()),
    }
}

fn write_line(writer: &mut impl Write, value: &impl Serialize) -> io::Result<()> {
    write_limited(writer, value, REPLY_LIMIT)
}

fn write_limited(writer: &mut impl Write, value: &impl Serialize, limit: usize) -> io::Result<()> {
    let mut bytes = serde_json::to_vec(value)?;
    bytes.push(b'\n');
    if bytes.len() > limit {
        return Err(invalid());
    }
    writer.write_all(&bytes)?;
    writer.flush()
}

/// One client. Contexts never share drafts, privacy or surrounding text.
pub struct Connection<'a> {
    host: &'a Host,
    editors: BTreeMap<u32, Editor>,
    pub greeted: bool,
    desktop: bool,
}

impl<'a> Connection<'a> {
    #[cfg(unix)]
    pub(super) fn pending_terminal_edit(&self) -> bool {
        self.greeted
            && !self.desktop
            && self.editors.values().any(|editor| {
                if editor.seat.is_some() {
                    return false;
                }
                let view = editor.session.snapshot();
                view.composing || view.methods || !view.candidates.is_empty()
            })
    }

    pub fn new(host: &'a Host) -> Self {
        Self {
            host,
            editors: BTreeMap::from([(0, host.editor())]),
            greeted: false,
            desktop: false,
        }
    }

    fn second(&mut self, bytes: &[u8]) -> Option<Value> {
        let Value::Object(mut body) = serde_json::from_slice(bytes).ok()? else {
            return None;
        };
        let mut head = serde_json::Map::new();
        for key in ["v", "id", "c"] {
            if let Some(value) = body.remove(key) {
                head.insert(key.into(), value);
            }
        }
        let head: Envelope = serde_json::from_value(head.into()).ok()?;
        let op = body.get("op")?.as_str()?;
        let frame = if matches!(op, "hello" | "open" | "close" | "context" | "seat")
            || self.desktop && matches!(op, "probe" | "anchor" | "clipboard")
        {
            match serde_json::from_value(body.into()).ok()? {
                Control::Hello { desktop } => {
                    self.greeted = true;
                    self.desktop |= desktop;
                    return serde_json::to_value(Greeting {
                        v: VERSION2,
                        id: head.id,
                        versions: [VERSION, VERSION2],
                        contexts: CONTEXTS,
                        learning: self.host.allow_learning,
                        seat: true,
                    })
                    .ok();
                }
                Control::Seat { dark } => {
                    let editor = self.editors.get_mut(&head.c)?;
                    if editor.seat.is_none() {
                        editor.session.attach_seat(self.host.seat.switches.clone());
                        editor.seat = Some(self.host.seat.clone());
                    }
                    if let Some(dark) = dark {
                        self.host
                            .seat
                            .system_theme
                            .store(1 + u8::from(dark), std::sync::atomic::Ordering::Relaxed);
                    }
                }
                Control::Open {} => {
                    if self.editors.len() >= CONTEXTS || self.editors.contains_key(&head.c) {
                        return None;
                    }
                    self.editors.insert(head.c, self.host.editor());
                }
                Control::Close {} => {
                    if head.c == 0 {
                        return None;
                    }
                    let mut editor = self.editors.remove(&head.c)?;
                    return reply(&head, editor.send(Event::Reset {}).ok()?, None);
                }
                Control::Context { before } => {
                    if before.chars().count() > CONTEXT_CHARS {
                        return None;
                    }
                    self.editors.get_mut(&head.c)?.context(&before).ok()?;
                }
                Control::Probe { key, mods } => {
                    if !known(key, mods) {
                        return None;
                    }
                    let editor = self.editors.get_mut(&head.c)?;
                    let (frame, flags) = editor.probe(key, mods);
                    return reply(&head, frame, Some(editor.desktop(flags)));
                }
                Control::Anchor {} => self.editors.get_mut(&head.c)?.session.english_anchor(),
                Control::Clipboard { text } => {
                    let editor = self.editors.get_mut(&head.c)?;
                    let handled = editor.session.clipboard(&text);
                    return reply(&head, editor.frame(handled, false), Some(editor.desktop(0)));
                }
            }
            self.editors.get_mut(&head.c)?.send(Event::View {})
        } else {
            let event = serde_json::from_value(body.into()).ok()?;
            self.editors.get_mut(&head.c)?.send(valid(event)?)
        };
        let desktop = self
            .desktop
            .then(|| Some(self.editors.get(&head.c)?.desktop(0)))
            .flatten();
        reply(&head, frame.ok()?, desktop)
    }

    /// Answer one line, or report the end of the stream.
    pub fn turn(&mut self, reader: &mut impl BufRead, writer: &mut impl Write) -> io::Result<bool> {
        let (request, answer) = if self.desktop {
            (DESKTOP_LIMIT, DESKTOP_LIMIT)
        } else {
            (REQUEST_LIMIT, REPLY_LIMIT)
        };
        let Some(bytes) = read_line(reader, request)? else {
            return Ok(false);
        };
        #[derive(Deserialize)]
        struct Version {
            v: u8,
        }
        if serde_json::from_slice::<Version>(&bytes).is_ok_and(|x| x.v == VERSION2) {
            match self.second(&bytes) {
                Some(value) => write_limited(writer, &value, answer)?,
                None => write_line(writer, &json!({"v": VERSION2, "error": "invalid request"}))?,
            }
        } else if let Some(editor) = self.editors.get_mut(&0) {
            respond(&bytes, writer, editor)?;
        }
        Ok(true)
    }
}

fn reply(head: &Envelope, mut frame: Frame, desktop: Option<Desktop>) -> Option<Value> {
    frame.v = VERSION2;
    let mut value = serde_json::to_value(frame).ok()?;
    let body = value.as_object_mut()?;
    body.insert("id".into(), head.id.into());
    body.insert("c".into(), head.c.into());
    if let Some(desktop) = desktop {
        body.insert("desktop".into(), serde_json::to_value(desktop).ok()?);
    }
    Some(value)
}

pub fn serve(
    mut reader: impl BufRead,
    mut writer: impl Write,
    editor: &mut dyn Input,
) -> io::Result<()> {
    while let Some(bytes) = read_line(&mut reader, REQUEST_LIMIT)? {
        respond(&bytes, &mut writer, editor)?;
    }
    Ok(())
}

fn respond(bytes: &[u8], writer: &mut impl Write, editor: &mut dyn Input) -> io::Result<()> {
    match request(bytes) {
        Some(event) => write_line(writer, &editor.send(event)?),
        None => {
            writer.write_all(b"{\"v\":1,\"error\":\"invalid request\"}\n")?;
            writer.flush()
        }
    }
}

#[cfg(any(unix, windows))]
pub(super) fn exchange(
    event: Event,
    mut reader: impl BufRead,
    mut writer: impl Write,
) -> io::Result<Frame> {
    let can_commit = event.can_commit();
    write_line(&mut writer, &Request { v: VERSION, event })?;
    receive(&mut reader, VERSION, can_commit)
}

/// `None` means a v1 host. A v2 host can optionally share a desktop seat.
#[cfg(unix)]
pub(super) fn greet(
    reader: &mut impl BufRead,
    writer: &mut impl Write,
) -> io::Result<Option<bool>> {
    write_line(writer, &json!({"v": VERSION2, "op": "hello"}))?;
    let bytes = read_line(reader, REPLY_LIMIT)?.ok_or(io::ErrorKind::UnexpectedEof)?;
    Ok(serde_json::from_slice::<Greeting>(&bytes)
        .ok()
        .filter(|g| g.v == VERSION2)
        .map(|g| g.seat))
}

#[cfg(target_os = "linux")]
pub(super) fn join_seat(
    dark: Option<bool>,
    reader: &mut impl BufRead,
    writer: &mut impl Write,
) -> io::Result<()> {
    write_line(writer, &json!({"v": VERSION2, "op": "seat", "dark": dark}))?;
    receive(reader, VERSION2, false).map(drop)
}

#[cfg(unix)]
pub(super) fn describe(
    before: &str,
    reader: &mut impl BufRead,
    writer: &mut impl Write,
) -> io::Result<Frame> {
    let skip = before.chars().count().saturating_sub(CONTEXT_CHARS);
    let before: String = before.chars().skip(skip).collect();
    write_line(
        writer,
        &json!({"v": VERSION2, "op": "context", "before": before}),
    )?;
    receive(reader, VERSION2, false)
}

#[cfg(any(unix, windows))]
fn receive(reader: &mut impl BufRead, version: u8, can_commit: bool) -> io::Result<Frame> {
    let bytes = read_line(reader, REPLY_LIMIT)?.ok_or_else(|| {
        io::Error::new(io::ErrorKind::UnexpectedEof, "input service disconnected")
    })?;
    let frame: Frame = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    if !sound(&frame, version, can_commit) || frame.commit.chars().any(char::is_control) {
        return Err(invalid());
    }
    Ok(frame)
}

/// One request of a desktop frontend, which may paste several lines. Every
/// other reply is checked as strictly as on the shared socket.
#[cfg(any(windows, target_os = "linux", test))]
pub(super) fn ask(
    op: Value,
    reader: &mut impl BufRead,
    writer: &mut impl Write,
) -> io::Result<(Frame, Desktop)> {
    #[derive(Deserialize)]
    struct Answer {
        #[serde(flatten)]
        frame: Frame,
        desktop: Desktop,
    }
    let can_commit = matches!(op["op"].as_str(), Some("key" | "select"));
    let mut op = op;
    op["v"] = VERSION2.into();
    write_limited(writer, &op, DESKTOP_LIMIT)?;
    let bytes = read_line(reader, DESKTOP_LIMIT)?.ok_or(io::ErrorKind::UnexpectedEof)?;
    let Answer { frame, desktop } = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    if !sound(&frame, VERSION2, can_commit)
        || desktop.request > 3
        || !(0..=3).contains(&desktop.edit)
        || !desktop.prefix.is_ascii()
    {
        return Err(invalid());
    }
    Ok((frame, desktop))
}

/// Whether the host accepts a desktop connection.
#[cfg(any(windows, target_os = "linux", test))]
pub(super) fn greet_desktop(reader: &mut impl BufRead, writer: &mut impl Write) -> io::Result<()> {
    write_line(
        writer,
        &json!({"v": VERSION2, "op": "hello", "desktop": true}),
    )?;
    let bytes = read_line(reader, REPLY_LIMIT)?.ok_or(io::ErrorKind::UnexpectedEof)?;
    let greeting: Greeting = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    if greeting.v != VERSION2 {
        return Err(invalid());
    }
    Ok(())
}

#[cfg(any(unix, windows))]
fn sound(frame: &Frame, version: u8, can_commit: bool) -> bool {
    !(frame.v != version
        || !frame.theme.valid()
        || !(0..=9).contains(&frame.ui_language)
        || shurufa_engine::native::Mode::from_code(&frame.mode).is_none()
        || !(3..=shurufa_engine::native::PAGE).contains(&frame.page_size)
        || frame.candidates.len() > frame.page_size
        || frame.highlighted >= frame.candidates.len().max(1)
        || frame.page > frame.total.saturating_sub(1) / frame.page_size
        || frame.total > i32::MAX as usize
        || frame.caret > frame.preedit.chars().count()
        || (!frame.commit.is_empty() && (!frame.handled || !can_commit)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_and_key_domain() {
        assert!(request(br#"{"v":1,"op":"key","key":110}"#).is_some());
        for invalid in [
            r#"{"v":2,"op":"key","key":110}"#,
            r#"{"v":1,"op":"key","key":2222}"#,
            r#"{"v":1,"op":"key","key":110,"mods":64}"#,
            r#"{"v":1,"op":"view","path":"x"}"#,
            r#"{"v":1,"op":"reset","op":"view"}"#,
            r#"{"op":"view"}"#,
        ] {
            assert!(request(invalid.as_bytes()).is_none(), "{invalid}");
        }
    }

    #[test]
    fn unterminated_or_long_frames_are_never_processed() {
        let mut reader = b"one\ntwo\nthree".as_slice();
        assert_eq!(read_line(&mut reader, 4).unwrap().unwrap(), b"one\n");
        assert!(read_line(&mut reader, 3).is_err());
        assert!(read_line(&mut reader, 9).is_err());
    }
}
