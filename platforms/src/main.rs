//! Explicit opt-in. No keyboard subprocess ever spawns this program.
use prelude_platform::{composition, default_directory, Info, Store, MANIFEST};
use std::{
    env,
    fs::File,
    io::{self, Read},
    path::PathBuf,
    process::{Command, ExitCode, Stdio},
};

#[cfg(target_os = "linux")]
const PROGRAM: &str = "prelude settings";
#[cfg(not(target_os = "linux"))]
const PROGRAM: &str = "prelude-settings";

fn t(key: &str) -> &str {
    #[cfg(target_os = "linux")]
    let lang = {
        static LANGUAGE: std::sync::OnceLock<i32> = std::sync::OnceLock::new();
        *LANGUAGE.get_or_init(prelude_platform::display_language)
    };
    #[cfg(not(target_os = "linux"))]
    let lang = 1;
    prelude_platform::text(lang, key)
}

fn help() -> String {
    use std::fmt::Write;
    let mut out = format!(
        "{PROGRAM} <topic> [options]    {}\n",
        t("不填参数时显示当前设置")
    );
    for (syntax, key) in [
        ("switch [first|raw|discard]", "切换输入法时"),
        ("close [first|raw|discard]", "关闭输入法时"),
        ("  first", "选中首选项"),
        ("  raw", "保留原始输入"),
        ("  discard", "舍弃剩余输入"),
        ("undo-pick [on|off]", "退格优先撤销部分选词"),
        ("panel-preedit [on|off]", "仅在候选栏显示原始输入"),
        ("learn [on|off]", "学习已确认的选词"),
        ("adaptive [on|off]", "跨拼法与前缀匹配"),
        ("review-only [on|off]", "仅使用已训练的记录"),
        ("training [status|now|off|daily|weekly|monthly]", "自动训练"),
    ] {
        let _ = writeln!(out, "  {syntax:<34} {}", t(key));
    }
    let _ = writeln!(
        out,
        "  {}\n  {}",
        t("学习默认关闭。隐私模式下停用上下文、个人记录、自定义短语和剪贴板建议。"),
        t("只在本机训练已勾选的记录。移出训练后，相关权重立即失效。")
    );
    for (syntax, key) in [
        ("extension layout|style list|active|check FILE|install FILE|activate ID|pause|remove ID|reset", "键盘外观"),
        ("prediction status|parts|catalog|install DIRECTORY|restore\n  prediction set PART FILE BUNDLED_DIRECTORY | unset PART BUNDLED_DIRECTORY", "中文预测资源"),
        ("english status|check|install|restore [--channel stable|beta] [--catalog DIRECTORY]", "英文预测"),
        ("languages|interests check|install ID [--channel stable|beta] [--catalog DIRECTORY]", "语言包与词库"),
    ] {
        let _ = writeln!(out, "\n{}\n  {syntax}", t(key));
    }
    out.push_str(t(
        "检查和安装使用官方目录，也可用 --catalog 指定本地目录。下载的资源须有签名。",
    ));
    out
}

fn usage() -> io::Error {
    io::Error::other(help())
}

struct Source {
    folder: Option<PathBuf>,
    channel: String,
    family: String,
}

fn limited(reader: impl Read, cap: usize) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    reader.take(cap as u64 + 1).read_to_end(&mut bytes)?;
    if bytes.len() > cap {
        return Err(io::Error::other(t("下载内容超出大小限制")));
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
            return Err(io::Error::other(t("无法获取资源目录或安装包")));
        }
        Ok(bytes)
    }
}

fn print_info(info: &Info) {
    let source = if info.current == 1 {
        "内置版"
    } else {
        "已验证的更新"
    };
    println!("{} v{} ({})", t("英文资源"), info.current, t(source));
    if info.damaged {
        eprintln!("{}", t("已下载资源损坏，正在使用离线版"));
    }
    if info.available > 0 {
        println!(
            "{} v{} ({} B){}",
            t("资源目录"),
            info.available,
            info.size,
            if !info.compatible {
                format!(" — {}", t("不兼容或低于已安装版本").trim())
            } else {
                String::new()
            }
        );
    }
}

fn run() -> io::Result<()> {
    let mut args = env::args_os().skip(1);
    let mut op = args.next().unwrap_or_else(|| "status".into());
    // Static command syntax and translatable labels supplied by the Linux
    // launcher. Never feed preference values or candidate text into this path.
    #[cfg(target_os = "linux")]
    if op == "--describe" {
        let lang = prelude_platform::display_language();
        while let Some(syntax) = args.next() {
            let key = args.next().ok_or_else(usage)?;
            let label = prelude_platform::text(lang, key.to_str().ok_or_else(usage)?);
            if syntax.is_empty() {
                println!("{label}");
            } else {
                println!("  {:<34} {label}", syntax.to_string_lossy());
            }
        }
        return Ok(());
    }
    if op == "--help" || op == "-h" {
        println!("{}", help());
        return Ok(());
    }
    let dir = default_directory().ok_or_else(|| io::Error::other(t("找不到用户配置目录")))?;
    if op == "extension" {
        let kind = args.next().ok_or_else(usage)?;
        let action = args.next().unwrap_or_else(|| "list".into());
        let mut arg = args.next().unwrap_or_default();
        if args.next().is_some() {
            return Err(usage());
        }
        if (action == "install" || action == "check") && !arg.is_empty() {
            arg = std::path::absolute(arg)?.into_os_string();
        }
        let utf8 = |s: std::ffi::OsString| s.into_string().map_err(|_| usage());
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
                .ok_or_else(usage)?;
            let mut path = || args.next().ok_or_else(usage).and_then(std::path::absolute);
            let input = if action == "set" { Some(path()?) } else { None };
            let bundled = path()?;
            if args.next().is_some() {
                return Err(usage());
            }
            let result =
                prelude_platform::predictions::component(&dir, &bundled, &key, input.as_deref())?;
            println!("prediction {result}");
            return Ok(());
        }
        let source = args.next();
        if args.next().is_some() {
            return Err(usage());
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
            _ => return Err(usage()),
        };
        println!("prediction {result}");
        return Ok(());
    }
    if op == "training" {
        let action = args.next().unwrap_or_else(|| "status".into());
        if args.next().is_some() {
            return Err(usage());
        }
        let days = match action.to_str() {
            Some("status" | "now") => -1,
            Some("off") => 0,
            Some("daily") => 1,
            Some("weekly") => 7,
            Some("monthly") => 30,
            _ => return Err(usage()),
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
            _ => return Err(usage()),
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
                .ok_or_else(usage)?;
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
                .ok_or_else(usage)?,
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
        let value = args.next().ok_or_else(usage)?;
        if name == "--catalog" {
            source.folder = Some(value.into());
        } else if name == "--channel" && (value == "stable" || value == "beta") {
            source.channel = value.into_string().unwrap();
        } else {
            return Err(usage());
        }
    }
    if let Some(family) = packs {
        if op != "check" && op != "install" {
            return Err(usage());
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
                    println!("{}", t("此频道没有更新。"));
                }
            } else {
                if !info.compatible {
                    return Err(io::Error::other(t(
                        "此频道没有可安全安装的版本，请检查更新。",
                    )));
                }
                let bytes = source.read(&format!("{}.plp", info.sha), info.size)?;
                print_info(&store.update(&source.channel, &raw, Some(&bytes))?);
            }
        }
        _ => return Err(usage()),
    }
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("{PROGRAM}: {e}");
            ExitCode::FAILURE
        }
    }
}
