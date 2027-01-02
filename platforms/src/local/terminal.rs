//! A line editor, and a pseudoterminal with an input method over it. No
//! global keyboard access, shell evaluation or terminal input injection.
mod attachment;
mod config;
mod console;
mod display;
mod keys;
mod line;
mod look;
mod pty;
mod reload;
mod screen;
mod session;
mod tokens;
mod tty;

use crate::protocol::{Candidate, Frame, Input};
use crate::theme::Theme;
use keys::Keys;
use line::Line;
pub use look::{Look, Wish};
use look::{Preset, Probe, Style};
use screen::Screen;
use std::{
    ffi::OsString,
    io::{self, IsTerminal, Write},
    process::ExitCode,
};
use unicode_width::UnicodeWidthStr;

/// Called for the first word and again after the service went away.
pub type Opener = Box<dyn FnMut() -> io::Result<Box<dyn Input>>>;

/// Set for the child. A second layer would convert every key twice.
const NESTED: &str = "PRELUDE_TUI";

fn finish(result: ExitCode) -> ExitCode {
    match tty::stopped() {
        0 => result,
        signal => ExitCode::from((128 + signal) as u8),
    }
}

/// How to draw, and what the command line said about it.
#[derive(Default)]
pub struct Window {
    pub ascii: bool,
    pub look: Look,
    pub wish: Wish,
    pub learn: bool,
    /// Tell at the start how to turn the input method on.
    pub greet: bool,
    pub resume: Option<i32>,
}

pub fn nested() -> bool {
    if std::env::var_os(NESTED).is_none() {
        return false;
    }
    // A freshly opened emulator may inherit its launcher's environment,
    // but it has a different controlling terminal. Pipes inside this pane
    // (e.g. config, with redirected output) are still nested.
    // A multiplexer started inside a managed shell allocates new PTYs.
    // They still receive their bytes through the outer TUI.
    if ["ZELLIJ_PANE_ID", "TMUX_PANE"]
        .iter()
        .any(|k| std::env::var_os(k).is_some_and(|v| !v.is_empty()))
    {
        return true;
    }
    match (std::env::var_os("PRELUDE_TUI_TTY"), tty::identity()) {
        (Some(previous), Some(now)) => previous == now.as_str(),
        _ => true,
    }
}

pub fn local_prompt() -> bool {
    use std::env;
    io::stdin().is_terminal() && io::stdout().is_terminal() && io::stderr().is_terminal()
        && env::var("TERM").is_ok_and(|term| !term.is_empty() && term != "dumb")
        && ["SSH_TTY", "SSH_CONNECTION", "SSH_CLIENT", "PRELUDE_NO_TUI"]
            .iter().all(|name| env::var_os(name).is_none_or(|v| v.is_empty()))
        && !nested()
        // SAFETY: both functions only query process group IDs.
        && unsafe { libc::tcgetpgrp(0) == libc::getpgrp() }
        && !untracked_tmux()
}

pub fn tmux_help() -> String {
    let lang = prelude_platform::display_language();
    format!(
        "{}\nprelude tui start -- tmux attach\n{}\nset -s focus-events on",
        crate::settings::label(
            lang,
            "tmux 未开启焦点通知，当前窗格使用桌面输入。请在 tmux 外运行"
        ),
        crate::settings::label(lang, "或在 tmux 配置中加入以下设置并重新连接")
    )
}

/// Without focus reporting, neither a pane switch nor a window switch
/// reaches the PTY. Keep normal GUI input on this display.
pub fn untracked_tmux() -> bool {
    let set = |key| std::env::var_os(key).is_some_and(|v| !v.is_empty());
    set("TMUX")
        && (set("WAYLAND_DISPLAY") || set("DISPLAY"))
        && !set("SSH_TTY")
        && !set("SSH_CONNECTION")
        && !set("SSH_CLIENT")
        && attachment::tmux_focused().is_none()
}

pub fn hot_reload() -> bool {
    if nested() {
        std::env::var_os("PRELUDE_TUI_RELOAD").as_deref() == Some("1".as_ref())
    } else {
        reload::Watch::new().is_some()
    }
}

/// Every option of the input method, in the terminal.
pub fn configure(ascii: bool) -> io::Result<ExitCode> {
    config::run(ascii)?;
    Ok(finish(ExitCode::SUCCESS))
}

pub fn run(open: Opener, window: Window, command: Vec<OsString>) -> io::Result<ExitCode> {
    if nested() {
        return Err(io::Error::other(crate::settings::label(
            prelude_platform::display_language(),
            "此终端已接入闻弦",
        )));
    }
    let saved = window.resume.map(reload::Saved::read).transpose()?;
    let mut raw = tty::Raw::enter(true)?;
    let probe = if let Some(ref saved) = saved {
        saved.restore(&mut raw)
    } else {
        Probe::ask(&mut io::stdout().lock())?
    };
    let mut screen = Screen::new(window.ascii, window.look, window.wish, &probe);
    let mut session = session::Session::new(open, window.learn, window.greet && saved.is_none());
    Ok(finish(pty::run(
        &command,
        &raw.0,
        &mut session,
        &mut screen,
        &probe,
        saved,
    )?))
}

/// Show every shape in the chosen colors, and the names of the rest.
pub fn styles(ascii: bool, look: Look) -> io::Result<ExitCode> {
    let probe = match tty::Raw::enter(true) {
        Ok(_raw) => Probe::ask(&mut io::stdout().lock())?,
        Err(_) => Probe::default(),
    };
    let cols = usize::from(tty::size().ws_col);
    let mut out = io::stdout().lock();
    let mut screen = Screen::new(ascii, look, Wish::default(), &probe);
    let lang = if screen.ascii { 1 } else { screen.locale };
    let t = |key| crate::settings::label(lang, key);
    // A label can take more cells than its English counterpart, even when
    // shorter in characters. Never let adjacent translated entries touch.
    let pad = |s: &str, cells: usize| " ".repeat(cells.saturating_sub(s.width()).max(2));
    let mut used = 0;
    writeln!(out, "{}", t("配色"))?;
    for (id, name) in Theme::names() {
        let name = t(name);
        let cell = format!("{id}{}{name}{}", pad(id, 15), pad(name, 14));
        let width = cell.width();
        if used + width > cols && used != 0 {
            writeln!(out)?;
            used = 0;
        }
        write!(out, "{cell}")?;
        used += width;
    }
    writeln!(out, "\n\n{}", t("风格预设"))?;
    for preset in Preset::all() {
        let (style, name) = (t(preset.look().style.names().1), t(preset.name()));
        let id = preset.id;
        write!(out, "  {id}{}{name}", pad(id, 15))?;
        if name != style {
            write!(out, "{}{style}", pad(name, 15))?;
        }
        writeln!(out)?;
    }
    writeln!(out, "\n{}", t("外形"))?;
    let sample = sample();
    for (style, id, name) in Style::ALL {
        let mark = if style == look.style { "*" } else { " " };
        writeln!(out, "{mark} {id}  {}\n", t(name))?;
        screen.look.style = style;
        for row in screen.choices(&sample, cols.saturating_sub(4), 6).rows {
            writeln!(out, "    {row}\x1b[0m")?;
        }
        writeln!(out)?;
    }
    writeln!(
        out,
        "--preset ID | --style ID --colors auto|ID\nprelude tui settings   {}",
        t("预览并保存终端外观")
    )?;
    Ok(ExitCode::SUCCESS)
}

fn sample() -> Frame {
    let words = ["你好", "拟好", "你号", "你", "尼", "你好吗", "泥"];
    Frame {
        v: 1,
        theme: Theme::default(),
        ui_language: 0,
        handled: true,
        revision: 0,
        mode: "pinyin".into(),
        punctuation: true,
        composing: true,
        panel_preedit: true,
        methods: false,
        caret: 5,
        preedit: "nihao".into(),
        commit: String::new(),
        page: 0,
        page_size: words.len(),
        total: 21,
        highlighted: 0,
        candidates: words
            .map(|text| Candidate {
                text: text.into(),
                hint: String::new(),
            })
            .into(),
    }
}

pub fn line(mut input: Box<dyn Input>, ascii: bool, look: Look) -> io::Result<ExitCode> {
    let mut screen = Screen::new(ascii, look, Wish::default(), &Probe::default());
    let raw = tty::Raw::enter(false)?;
    let line = compose(input.as_mut(), &mut screen)?;
    drop(raw);
    Ok(finish(if let Some(line) = line {
        let mut out = io::stdout().lock();
        out.write_all(line.as_bytes())?;
        if out.is_terminal() {
            out.write_all(b"\n")?;
        }
        ExitCode::SUCCESS
    } else {
        ExitCode::from(130)
    }))
}

fn compose(input: &mut dyn Input, screen: &mut Screen) -> io::Result<Option<String>> {
    let mut line = Line::new(input)?;
    let mut keys = Keys::default();
    let mut reports = tty::Reports::listen(io::stderr())?;
    let mut panel = tty::Panel::open()?;
    let mut dirty = true;
    while tty::stopped() == 0 {
        dirty |= tty::resized();
        let foreground = reports.as_mut().is_none_or(|r| r.foreground(&mut dirty));
        if dirty {
            screen.refresh();
            let size = tty::size();
            let height = usize::from(size.ws_row.saturating_sub(1)).clamp(1, 14);
            panel.paint(
                screen.rows(&line, size.ws_col.into(), height, foreground),
                height,
            )?;
            dirty = false;
        }
        let mut fds = [libc::pollfd {
            fd: 0,
            events: libc::POLLIN,
            revents: 0,
        }];
        let escaping = keys.waiting_for_escape();
        tty::poll(&mut fds, if escaping { 55 } else { 200 })?;
        let action = if fds[0].revents & libc::POLLIN != 0 {
            let mut b = [0u8; 1];
            if tty::read(&mut b)? == 0 {
                return Ok(None);
            }
            keys.push(b[0])
        } else if fds[0].revents != 0 {
            return Ok(None);
        } else if escaping {
            keys.timed_out()
        } else {
            None
        };
        if let Some(reports) = &mut reports {
            if let Some(focus) = keys.focus.take() {
                reports.consume(focus, false);
            }
        }
        if let Some(action) = action {
            match line.apply(input, action)? {
                line::Result::Continue => {}
                line::Result::Send => return Ok(Some(std::mem::take(&mut line.text))),
                line::Result::Cancel => return Ok(None),
            }
            dirty = true;
        }
    }
    Ok(None)
}
