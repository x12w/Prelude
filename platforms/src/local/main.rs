//! Independent input host. The binary is optional and never linked into
//! editors that load the platform library.
#[cfg(target_os = "linux")]
mod manage;
#[cfg(target_os = "linux")]
mod terminal;

#[cfg(windows)]
use prelude_platform::local::pipe;
#[cfg(unix)]
use prelude_platform::local::socket;
#[cfg(target_os = "linux")]
use prelude_platform::local::{settings, theme};
use prelude_platform::{
    default_directory,
    local::{
        protocol::{self, Input},
        Host,
    },
};
use std::{env, ffi::OsString, io, path::PathBuf, process::ExitCode};

fn help() -> String {
    let mut out = String::from(
        "闻弦 Prelude · 本地输入\n\
         \x20 prelude-local stdio [--data DIR] [--isolated | --allow-learning]\n\
         \x20 prelude-local doctor [--data DIR] [--isolated]\n",
    );
    if cfg!(unix) {
        out.push_str(
            "  prelude-local serve [--data DIR] [--socket PATH] [--isolated | --allow-learning]\n\
             \x20 prelude-local stdio|doctor --connect [--socket PATH]\n",
        );
    }
    if cfg!(windows) {
        out.push_str(
            "  prelude-local serve [--data DIR] [--isolated | --allow-learning]\n\
             \x20 prelude-local stdio|doctor --connect\n",
        );
    }
    if cfg!(target_os = "linux") {
        out.push_str(
            "  prelude-local tui [--private] [--ascii] [--connect [--socket PATH]] [-- COMMAND ...]\n\
             \x20 prelude-local tui [--data DIR] [--isolated] [--private] [--ascii] [-- COMMAND ...]\n\
             \x20 prelude-local tui --line [--connect] [--ascii]\n\
             \x20 prelude-local tui --styles | [--preset ID] [--style ID] [--colors ID] ...\n\
             \x20 prelude-local config [--ascii]\n",
        );
    }
    out.push_str("\nstdio reads one UTF-8 JSON request per line.\n");
    if cfg!(unix) {
        out.push_str("serve uses a private Unix socket. --socket overrides PRELUDE_SOCKET.\n");
    }
    if cfg!(windows) {
        out.push_str("serve uses a named pipe of the current user and session.\n");
    }
    if cfg!(target_os = "linux") {
        out.push_str(
            "The TUI runs your shell or COMMAND. Ctrl+Space, or Ctrl+] outside full-screen\n\
             programs, turns the input method on and off. On supported desktops the focused\n\
             TUI handles input until you switch away or exit, preserving the desktop mode.\n\
             It starts the shared service when needed. With --line or a redirected stdout\n\
             it edits one line instead.\n\
             --styles lists the appearances. config changes every option in the terminal,\n\
             in the same files as the desktop settings.\n",
        );
    }
    out.push_str("Learning needs host, editor and profile consent plus an acknowledgement.");
    out
}

#[derive(Default)]
struct Options {
    data: Option<PathBuf>,
    socket: Option<PathBuf>,
    isolated: bool,
    learn: bool,
    connect: bool,
    ascii: bool,
    private: bool,
    line: bool,
    styles: bool,
    #[cfg(target_os = "linux")]
    wish: terminal::Wish,
    #[cfg(target_os = "linux")]
    resume: Option<i32>,
    idle_exit: Option<u64>,
    command: Vec<OsString>,
}

fn usage() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, help())
}

impl Options {
    fn parse(action: &str, mut args: impl Iterator<Item = OsString>) -> io::Result<Self> {
        let mut options = Self::default();
        while let Some(arg) = args.next() {
            match arg.to_str() {
                Some("--data") => options.data = Some(args.next().ok_or_else(usage)?.into()),
                Some("--socket") if cfg!(unix) => {
                    options.socket = Some(args.next().ok_or_else(usage)?.into())
                }
                Some("--isolated") => options.isolated = true,
                Some("--allow-learning") if matches!(action, "serve" | "stdio") => {
                    options.learn = true
                }
                Some("--connect") if cfg!(any(unix, windows)) && action != "serve" => {
                    options.connect = true
                }
                Some("--ascii") if matches!(action, "tui" | "config") => options.ascii = true,
                #[cfg(target_os = "linux")]
                Some("--resume-tui-v1") if action == "tui" && options.resume.is_none() => {
                    options.resume = Some(
                        args.next()
                            .and_then(|v| v.to_str()?.parse().ok())
                            .ok_or_else(usage)?,
                    );
                }
                Some("--private") if action == "tui" => options.private = true,
                Some("--line") if action == "tui" => options.line = true,
                Some("--styles") if action == "tui" => options.styles = true,
                #[cfg(target_os = "linux")]
                Some(name @ ("--preset" | "--style" | "--colors")) if action == "tui" => {
                    let value = args.next().and_then(|s| s.into_string().ok());
                    let wish = &mut options.wish;
                    *match name {
                        "--preset" => &mut wish.preset,
                        "--style" => &mut wish.style,
                        _ => &mut wish.colors,
                    } = Some(value.ok_or_else(usage)?);
                }
                Some("--idle-exit") if action == "serve" => {
                    options.idle_exit = Some(
                        args.next()
                            .and_then(|s| s.to_str()?.parse().ok())
                            .ok_or_else(usage)?,
                    )
                }
                Some("--") if action == "tui" => {
                    options.command = args.collect();
                    if options.command.is_empty() {
                        return Err(usage());
                    }
                    break;
                }
                _ => return Err(usage()),
            }
        }
        if options.connect && (options.learn || options.isolated || options.data.is_some())
            || options.socket.is_some() && !options.connect && action != "serve"
            || options.learn && options.isolated
            || options.line && !options.command.is_empty()
        {
            return Err(usage());
        }
        Ok(options)
    }

    fn open(&self, learn: bool) -> io::Result<Host> {
        let data = if let Some(path) = &self.data {
            path.canonicalize()?
        } else {
            // Resolve relative to the installed executable, never the current
            // document or shell directory. Keep moved installations working.
            let mut bin = env::current_exe()?;
            bin.pop();
            [bin.join("../share/prelude"), bin.join("data")]
                .into_iter()
                .chain(option_env!("PRELUDE_DEFAULT_DATA").map(PathBuf::from))
                .find(|dir| dir.join("pinyin.bin").is_file())
                .ok_or_else(|| {
                    io::Error::new(
                        io::ErrorKind::NotFound,
                        "specify --data with the prepared resources directory",
                    )
                })?
        };
        let user = if self.isolated {
            None
        } else {
            default_directory()
        };
        Host::open(&data, user, learn)
    }

    fn input(&self) -> io::Result<Box<dyn Input>> {
        if self.connect {
            #[cfg(unix)]
            {
                let path = socket::path(self.socket.clone(), false)?;
                return socket::connect(&path);
            }
            #[cfg(windows)]
            {
                let mut home = env::current_exe()?;
                home.pop();
                return pipe::connect(&home);
            }
            #[cfg(not(any(unix, windows)))]
            return Err(usage());
        }
        Ok(Box::new(self.open(self.learn)?.editor()))
    }
}

/// With a terminal on both ends, run a shell or the given program with the
/// input method on top. A redirected stdout asks for one edited line.
#[cfg(target_os = "linux")]
fn tui(mut options: Options) -> io::Result<ExitCode> {
    use std::io::IsTerminal;
    let look = terminal::Look::load(&options.wish)?;
    if options.styles {
        return terminal::styles(options.ascii, look);
    }
    // Automatic shell startup already skips these panes. Check manual
    // startup before taking over the TTY or launching a child as well.
    // In particular, do not leave a second IME behind a tmux client that
    // cannot tell us when it has lost focus.
    if options.resume.is_none() && terminal::untracked_tmux() {
        return Err(io::Error::other(terminal::TMUX_HELP));
    }
    if options.line || options.command.is_empty() && !io::stdout().is_terminal() {
        return terminal::line(options.input()?, options.ascii, look);
    }
    let window = terminal::Window {
        ascii: options.ascii,
        look,
        wish: std::mem::take(&mut options.wish),
        learn: !options.private && !options.isolated,
        greet: true,
        resume: options.resume,
    };
    let mut command = std::mem::take(&mut options.command);
    if command.is_empty() {
        command.push(env::var_os("SHELL").unwrap_or_else(|| "/bin/sh".into()));
    }
    let open = opener(options, window.learn)?;
    terminal::run(open, window, command)
}

/// Under the input method, so that a phrase can be typed on a bare console.
#[cfg(target_os = "linux")]
fn config(options: Options) -> io::Result<ExitCode> {
    if terminal::nested() || terminal::untracked_tmux() {
        return terminal::configure(options.ascii);
    }
    let mut command = vec![env::current_exe()?.into(), OsString::from("config")];
    if options.ascii {
        command.push("--ascii".into());
    }
    let window = terminal::Window {
        ascii: options.ascii,
        look: terminal::Look::load(&options.wish)?,
        ..Default::default()
    };
    terminal::run(opener(options, false)?, window, command)
}

#[cfg(target_os = "linux")]
fn opener(options: Options, learn: bool) -> io::Result<terminal::Opener> {
    // Share one service between terminals. A private copy is for explicit
    // resources, or a login without a runtime directory for the socket.
    let embedded = options.data.is_some() || options.isolated;
    let path = match socket::path(options.socket.clone(), !options.connect) {
        Ok(path) => Some(path),
        Err(e) if options.connect => return Err(e),
        Err(_) => None,
    };
    let start = !options.connect;
    Ok(match path.filter(|_| !embedded) {
        Some(path) => Box::new(move || socket::attach(&path, start)),
        None => {
            let host = std::sync::OnceLock::new();
            Box::new(move || {
                if host.get().is_none() {
                    let _ = host.set(options.open(learn)?);
                }
                let host = host.get().expect("just opened");
                Ok(Box::new(host.editor()) as Box<dyn Input>)
            })
        }
    })
}

fn run() -> io::Result<ExitCode> {
    let mut args = env::args_os().skip(1).peekable();
    let action = args.next().unwrap_or_default();
    let action = action.to_str().ok_or_else(usage)?;
    #[cfg(target_os = "linux")]
    if action == "--tui-protocol" {
        // Validate the old frontend's flags without starting a shell,
        // loading a model or touching the caller's tty.
        let options = Options::parse("tui", args)?;
        terminal::Look::default().wish(&options.wish)?;
        println!("prelude-tui-v1");
        return Ok(ExitCode::SUCCESS);
    }
    #[cfg(target_os = "linux")]
    if action == "tui" && args.peek().is_none() && terminal::nested() {
        return manage::run(action, [OsString::from("status")].into_iter());
    }
    #[cfg(target_os = "linux")]
    if matches!(action, "config" | "tui")
        && args
            .peek()
            .is_some_and(|a| !a.as_encoded_bytes().starts_with(b"-"))
    {
        return manage::run(action, args);
    }
    let options = Options::parse(action, args)?;
    match action {
        "-h" | "--help" | "help" | "" => println!("{}", help()),
        "stdio" if !options.connect => {
            let host = options.open(options.learn)?;
            let mut client = protocol::Connection::new(&host);
            let (mut input, mut output) = (io::stdin().lock(), io::stdout().lock());
            while client.turn(&mut input, &mut output)? {}
        }
        "stdio" => protocol::serve(
            io::stdin().lock(),
            io::stdout().lock(),
            options.input()?.as_mut(),
        )?,
        #[cfg(unix)]
        "serve" => {
            let path = socket::path(options.socket.clone(), true)?;
            let idle = options.idle_exit.map(std::time::Duration::from_secs);
            socket::serve(&path, options.open(options.learn)?, idle)?;
        }
        #[cfg(windows)]
        "serve" => {
            let lease = pipe::Lease::take()?;
            let idle = options.idle_exit.map(std::time::Duration::from_secs);
            pipe::serve(lease, options.open(options.learn)?, idle)?;
        }
        #[cfg(target_os = "linux")]
        "tui" => return tui(options),
        #[cfg(target_os = "linux")]
        "config" => return config(options),
        "doctor" => {
            let frame = options.input()?.send(protocol::Event::View {})?;
            let transport = if options.connect {
                if cfg!(windows) {
                    "pipe"
                } else {
                    "socket"
                }
            } else {
                "embedded"
            };
            println!(
                "Prelude v{} · {} · {} · page size {}",
                frame.v, transport, frame.mode, frame.page_size
            );
        }
        _ => return Err(usage()),
    }
    Ok(ExitCode::SUCCESS)
}

fn main() -> ExitCode {
    match run() {
        Ok(status) => status,
        Err(e) => {
            eprintln!("prelude-local: {e}");
            ExitCode::FAILURE
        }
    }
}
