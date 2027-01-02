//! Scriptable access to the same preferences as both interactive editors.
use super::{settings::Settings, terminal, usage};
use prelude_platform::local::tui;
use std::{collections::BTreeMap, ffi::OsString, io, process::ExitCode};

fn value(key: &str, text: &str) -> io::Result<i32> {
    match text {
        "on" | "true" => Ok(1),
        "off" | "false" => Ok(0),
        _ => text.parse().map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "{key}: {}",
                    crate::settings::label(
                        prelude_platform::display_language(),
                        "值应为 on、off 或整数"
                    )
                ),
            )
        }),
    }
}

fn config(args: &[&str]) -> io::Result<()> {
    match args {
        ["set", key, text] => {
            if let Some(name) = key.strip_prefix("tui.") {
                return tui::change(name, text);
            }
            Settings::open()?.set(key, value(key, text)?)?;
        }
        ["get", key] => {
            if let Some(name) = key.strip_prefix("tui.") {
                let status = tui::Profile::load()?.summary();
                let v = status.get(name).ok_or_else(usage)?;
                if let Some(text) = v.as_str() {
                    println!("{text}");
                } else {
                    println!("{v}");
                }
            } else {
                let values = Settings::open()?.values()?;
                let v = values.get(*key).ok_or_else(|| {
                    io::Error::new(
                        io::ErrorKind::InvalidInput,
                        format!(
                            "{} (prelude config list)",
                            crate::settings::label(
                                prelude_platform::display_language(),
                                "未知配置项"
                            )
                        ),
                    )
                })?;
                println!("{v}");
            }
        }
        ["list"] => {
            let mut values: BTreeMap<_, _> = Settings::open()?
                .values()?
                .into_iter()
                .map(|(k, v)| (k, v.to_string()))
                .collect();
            let p = tui::Profile::load()?;
            for key in ["style", "layout", "colors", "preset"] {
                values.insert(format!("tui.{key}"), p.look.value(key).to_owned());
            }
            values.insert("tui.enabled".to_owned(), p.enabled.to_string());
            for (key, value) in values {
                println!("{key}={value}");
            }
        }
        _ => return Err(usage()),
    }
    Ok(())
}

pub fn run(action: &str, args: impl Iterator<Item = OsString>) -> io::Result<ExitCode> {
    let words = args.collect::<Vec<_>>();
    let args = words
        .iter()
        .map(|s| s.to_str().ok_or_else(usage))
        .collect::<io::Result<Vec<_>>>()?;
    if action == "config" {
        config(&args)?;
    } else {
        match args.as_slice() {
            ["should-start"] => {
                return Ok(
                    if tui::Profile::load().is_ok_and(|p| p.enabled) && terminal::local_prompt() {
                        ExitCode::SUCCESS
                    } else {
                        ExitCode::FAILURE
                    },
                )
            }
            ["enable"] => tui::change("enabled", "on")?,
            ["disable"] => tui::change("enabled", "off")?,
            ["set", key, value] => tui::change(key, value)?,
            ["status", "--json"] => {
                let mut report = tui::Profile::load()?.summary();
                report["inside"] = terminal::nested().into();
                report["hotReload"] = terminal::hot_reload().into();
                report["tmuxNeedsFocus"] = terminal::untracked_tmux().into();
                println!("{report}");
            }
            ["status"] => {
                let p = tui::Profile::load()?;
                let lang = prelude_platform::display_language();
                let t = |key| crate::settings::label(lang, key);
                let state = |on| t(if on { "已开启" } else { "已关闭" });
                println!("{}   {}", t("自动启用终端输入"), state(p.enabled));
                println!(
                    "{}   {}",
                    t("当前终端"),
                    if terminal::nested() { "TUI" } else { "—" }
                );
                println!("{}   {}", t("版本热重载"), state(terminal::hot_reload()));
                for (key, label) in [
                    ("preset", "风格预设"),
                    ("style", "外形"),
                    ("colors", "配色"),
                    ("layout", "排列方式"),
                ] {
                    let id = p.look.value(key);
                    let name = t(p.look.name(key));
                    if name == id {
                        println!("  {}   {id}", t(label));
                    } else {
                        println!("  {}   {name} ({id})", t(label));
                    }
                }
                if terminal::nested() {
                    println!("Ctrl+Space / Ctrl+]   {}", t("切换中文"));
                } else if terminal::untracked_tmux() {
                    println!("{}", terminal::tmux_help());
                } else {
                    println!("prelude tui start      {}", t("当前终端"));
                }
                println!("prelude tui settings   {}", t("打开闻弦设置"));
            }
            _ => return Err(usage()),
        }
    }
    Ok(ExitCode::SUCCESS)
}
