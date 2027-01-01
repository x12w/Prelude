//! Explicit opt-in. No keyboard subprocess ever spawns this program.
use prelude_platform::{composition, default_directory, Info, Store, MANIFEST};
use std::{
    env,
    fs::File,
    io::{self, Read},
    path::PathBuf,
    process::{Command, ExitCode, Stdio},
};

const HELP:&str="Usage: prelude-settings switch|close [first|raw|discard]\n\
  first accepts the first candidate. raw keeps the remaining keystrokes.\n\
  discard keeps only words already selected. With no value, show the current choice.\n\
  prelude-settings undo-pick [on|off] (Backspace undoes the last partial choice, on by default)\n\
  prelude-settings panel-preedit [on|off] (keep spelling in the candidate panel until confirmed)\n\
  prelude-settings learn [on|off] (learn from confirmed choices locally, off by default)\n\
  prelude-settings adaptive [on|off] (match variants and prefixes, requires learning)\n\
  prelude-settings review-only [on|off] (use only trained selections for ranking)\n\
  prelude-settings training [status|now|off|daily|weekly|monthly] (only entries approved in settings)\n\
  prelude-settings extension layout|style list|active|check FILE|install FILE|activate ID|pause|remove ID|reset\n\
  prelude-settings prediction set PART FILE BUNDLED_DIRECTORY | unset PART BUNDLED_DIRECTORY\n\
  prelude-settings prediction catalog (PART, title, format, local digest or -)\n\
  prelude-settings prediction status|parts|install DIRECTORY|restore (offline, prepared model and dictionary)\n\
  prelude-settings english status|check|install|restore [--channel stable|beta] [--catalog DIRECTORY]\n\
  prelude-settings languages|interests check|install ID [--channel stable|beta] [--catalog DIRECTORY]\n\
  status and restore are offline. check and install use the official HTTPS catalog\n\
  unless --catalog points to a local copy. All downloads require a signed receipt.";

struct Source {
    folder: Option<PathBuf>,
    channel: String,
    family: String,
}

fn limited(reader: impl Read, cap: usize) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    reader.take(cap as u64 + 1).read_to_end(&mut bytes)?;
    if bytes.len() > cap {
        return Err(io::Error::other("response exceeds size limit"));
    }
    Ok(bytes)
}

impl Source {
    fn read(&self, name: &str, cap: usize) -> io::Result<Vec<u8>> {
        if let Some(root) = &self.folder {
            return limited(File::open(root.join(name))?, cap);
        }
        let url = format!(
            "https://apps.x12w.com/prelude/{}/v1/{}/{name}",
            self.family, self.channel
        );
        let curl = option_env!("PRELUDE_CURL").unwrap_or(if cfg!(target_os = "macos") {
            "/usr/bin/curl"
        } else {
            "curl"
        });
        let mut child = Command::new(curl)
            .args([
                "--disable",
                "--proto",
                "=https",
                "--fail",
                "--silent",
                "--show-error",
                "--connect-timeout",
                "10",
                "--max-time",
                "90",
                "--max-filesize",
                &cap.to_string(),
                "--url",
                &url,
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .spawn()?;
        let data = limited(child.stdout.take().unwrap(), cap);
        if data.is_err() {
            let _ = child.kill();
        }
        let exit = child.wait()?;
        let bytes = data?;
        if !exit.success() {
            return Err(io::Error::other(
                "could not retrieve the catalog or archive",
            ));
        }
        Ok(bytes)
    }
}

fn print_info(info: &Info) {
    let source = if info.current == 1 {
        "bundled"
    } else {
        "verified update"
    };
    println!("English v{} ({source})", info.current);
    if info.damaged {
        eprintln!("The installed update failed verification. Using bundled data.");
    }
    if info.available > 0 {
        println!(
            "Catalog v{} ({} bytes){}",
            info.available,
            info.size,
            if !info.compatible {
                " — incompatible or older"
            } else {
                ""
            }
        );
    }
}

fn run() -> io::Result<()> {
    let mut args = env::args_os().skip(1);
    let mut op = args.next().unwrap_or_else(|| "status".into());
    if op == "--help" || op == "-h" {
        println!("{HELP}");
        return Ok(());
    }
    let dir = default_directory().ok_or_else(|| io::Error::other("missing per-user directory"))?;
    if op == "extension" {
        let kind = args.next().ok_or_else(|| io::Error::other(HELP))?;
        let action = args.next().unwrap_or_else(|| "list".into());
        let mut arg = args.next().unwrap_or_default();
        if args.next().is_some() {
            return Err(io::Error::other(HELP));
        }
        if (action == "install" || action == "check") && !arg.is_empty() {
            arg = std::path::absolute(arg)?.into_os_string();
        }
        let utf8 = |s: std::ffi::OsString| s.into_string().map_err(|_| io::Error::other(HELP));
        print!(
            "{}",
            prelude_platform::keyboard::command(&dir, &utf8(kind)?, &utf8(action)?, &utf8(arg)?)?
        );
        return Ok(());
    }
    if op == "prediction" {
        let action = args.next().unwrap_or_else(|| "status".into());
        if action == "set" || action == "unset" {
            let key = args
                .next()
                .and_then(|s| s.into_string().ok())
                .ok_or_else(|| io::Error::other(HELP))?;
            let mut path = || {
                args.next()
                    .ok_or_else(|| io::Error::other(HELP))
                    .and_then(std::path::absolute)
            };
            let input = if action == "set" { Some(path()?) } else { None };
            let bundled = path()?;
            if args.next().is_some() {
                return Err(io::Error::other(HELP));
            }
            let result =
                prelude_platform::predictions::component(&dir, &bundled, &key, input.as_deref())?;
            println!("prediction {result}");
            return Ok(());
        }
        let source = args.next();
        if args.next().is_some() {
            return Err(io::Error::other(HELP));
        }
        use prelude_platform::predictions;
        let result = match (action.to_str(), source) {
            (Some("install"), Some(path)) => predictions::install(&dir, &PathBuf::from(path))?,
            (Some("restore"), None) => predictions::restore(&dir)?,
            (Some("catalog"), None) => {
                print!("{}", predictions::inventory(&dir)?);
                return Ok(());
            }
            (Some("parts"), None) => {
                print!("{}", predictions::parts(&dir)?);
                return Ok(());
            }
            (Some("status"), None) => predictions::verified_status(&dir)?,
            _ => return Err(io::Error::other(HELP)),
        };
        println!("prediction {result}");
        return Ok(());
    }
    if op == "training" {
        let action = args.next().unwrap_or_else(|| "status".into());
        if args.next().is_some() {
            return Err(io::Error::other(HELP));
        }
        let days = match action.to_str() {
            Some("status" | "now") => -1,
            Some("off") => 0,
            Some("daily") => 1,
            Some("weekly") => 7,
            Some("monthly") => 30,
            _ => return Err(io::Error::other(HELP)),
        };
        let period = prelude_platform::preference(&dir, "trainDays", days)?;
        let result = prelude_platform::training(&dir, action == "now")?;
        let mut fields = result.split('\t');
        let (approved, trained, last) = (
            fields.next().unwrap_or("0"),
            fields.next().unwrap_or("0"),
            fields.next().unwrap_or("0"),
        );
        println!(
            "training interval_days={period} approved={approved} trained={trained} last={last}"
        );
        return Ok(());
    }
    if matches!(
        op.to_str(),
        Some("undo-pick" | "panel-preedit" | "learn" | "adaptive" | "review-only")
    ) {
        let value = match args.next() {
            None => -1,
            Some(v) if v == "on" && args.next().is_none() => 1,
            Some(v) if v == "off" && args.next().is_none() => 0,
            _ => return Err(io::Error::other(HELP)),
        };
        let enabled = if op == "undo-pick" {
            if value >= 0 {
                composition::set_undo_pick(&dir, value == 1)?;
            }
            composition::undo_pick(&dir)
        } else {
            let key = match op.to_str() {
                Some("learn") => "learn",
                Some("adaptive") => "adaptive",
                Some("review-only") => "reviewOnly",
                _ => "panelPreedit",
            };
            prelude_platform::preference(&dir, key, value)? == 1
        };
        println!(
            "{} {}",
            op.to_string_lossy(),
            if enabled { "on" } else { "off" }
        );
        return Ok(());
    }
    if op == "close" || op == "switch" {
        let closing = op == "close";
        if let Some(value) = args.next() {
            let index = composition::OPTIONS
                .iter()
                .position(|v| value == *v)
                .filter(|_| args.next().is_none())
                .ok_or_else(|| io::Error::other(HELP))?;
            composition::set(&dir, closing, index as i32)?;
        }
        println!(
            "{} {}",
            op.to_string_lossy(),
            composition::OPTIONS[composition::read(&dir, closing) as usize]
        );
        return Ok(());
    }
    let packs = match op.to_str() {
        Some("languages" | "interests") => Some(op.to_string_lossy().into_owned()),
        _ => None,
    };
    if op == "english" || packs.is_some() {
        op = args.next().unwrap_or_else(|| "status".into());
    }
    let install = if packs.is_some() && op == "install" {
        Some(
            args.next()
                .and_then(|s| s.into_string().ok())
                .ok_or_else(|| io::Error::other(HELP))?,
        )
    } else {
        None
    };
    let mut source = Source {
        family: packs.clone().unwrap_or_else(|| "languages".into()),
        folder: None,
        channel: "stable".into(),
    };
    while let Some(name) = args.next() {
        let value = args.next().ok_or_else(|| io::Error::other(HELP))?;
        if name == "--catalog" {
            source.folder = Some(value.into());
        } else if name == "--channel" && (value == "stable" || value == "beta") {
            source.channel = value.into_string().unwrap();
        } else {
            return Err(io::Error::other(HELP));
        }
    }
    if let Some(family) = packs {
        if op != "check" && op != "install" {
            return Err(io::Error::other(HELP));
        }
        let result = prelude_platform::bundles::sync(
            &dir,
            &family,
            &source.channel,
            install.as_deref(),
            |name, cap| source.read(name, cap),
        )?;
        println!("{family} {result}");
        return Ok(());
    }
    let store = Store::new(&dir);
    match op.to_str() {
        Some("status") => print_info(&store.status()?),
        Some("restore") => print_info(&store.restore()?),
        Some("check" | "install") => {
            let raw = source.read("manifest.json", MANIFEST)?;
            let info = store.update(&source.channel, &raw, None)?;
            if op == "check" || !info.damaged && info.current == info.available {
                print_info(&info);
                if info.available == 0 {
                    println!("No English update in this catalog.");
                }
            } else {
                if !info.compatible {
                    return Err(io::Error::other("no compatible English update"));
                }
                let bytes = source.read(&format!("{}.plp", info.sha), info.size)?;
                print_info(&store.update(&source.channel, &raw, Some(&bytes))?);
            }
        }
        _ => return Err(io::Error::other(HELP)),
    }
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("prelude-settings: {e}");
            ExitCode::FAILURE
        }
    }
}
