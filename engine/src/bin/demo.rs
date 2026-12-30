//! 交互演示：cargo run --release --bin demo -- ../data [用户状态文件，默认在用户状态目录]
//!
//! 输入拼音回车查看候选。用 :more 翻页或 :more 3 跳到第三页，输入本页序号选择。空行查看联想。
//! 命令：:ctx 文本  设置上文 | :scene 名称 | :privacy on/off | :alpha 0.5 | :history | :approve 序号 | :revoke 序号 | :save | :q

use std::io::{self, BufRead, Write};
use std::path::PathBuf;

use shurufa_engine::{pinyin::normalize, Candidate, Engine, Source};

const PAGE: usize = 9;

fn display(row: &[Candidate], raw: &str) -> String {
    let input = normalize(raw);
    row.iter()
        .take(PAGE)
        .enumerate()
        .map(|(i, c)| {
            let mut label = format!("{}.{}", i + 1, c.text);
            if c.source == Source::Completion {
                label.push_str("[补]");
            } else if c.consumed < input.len() {
                label.push_str(&format!("[{}]", &input[..c.consumed]));
            }
            label
        })
        .collect::<Vec<_>>()
        .join("  ")
}

fn default_state() -> PathBuf {
    let root = std::env::var_os("XDG_STATE_HOME")
        .or_else(|| std::env::var_os("LOCALAPPDATA"))
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".local/state")))
        .expect("请显式指定用户状态文件路径");
    let dir = root.join("prelude");
    std::fs::create_dir_all(&dir).expect("无法创建用户状态目录");
    dir.join("demo.tsv")
}

fn main() {
    let dir = PathBuf::from(std::env::args().nth(1).unwrap_or_else(|| "../data".into()));
    let t = std::time::Instant::now();
    let mut eng = Engine::open(&dir).expect("加载数据失败，先运行 training/build_data.py");
    println!(
        "加载完成 {:.1}s，词条 {}，神经重排: {}",
        t.elapsed().as_secs_f32(),
        eng.lex.entries.len(),
        if eng.has_neural() { "开" } else { "关" }
    );
    // 用户学习状态不写进数据目录（数据目录会被打包分发）；可用第二个参数指定
    let user_path = std::env::args()
        .nth(2)
        .map(PathBuf::from)
        .unwrap_or_else(default_state);
    if let Err(error) = eng.load_user(&user_path) {
        if error.kind() != io::ErrorKind::NotFound {
            eprintln!("无法读取旧记录，保留文件并退出。{error}");
            return;
        }
    }

    let stdin = io::stdin();
    let mut input = String::new();
    let mut cands = Vec::new();
    let mut page = 0usize;
    let mut expanded = false;
    let mut preview = Vec::new();
    loop {
        print!("{}> ", if input.is_empty() { "" } else { &input });
        io::stdout().flush().ok();
        let mut line = String::new();
        if stdin.lock().read_line(&mut line).unwrap_or(0) == 0 {
            break;
        }
        let line = line.trim();
        if let Some(rest) = line.strip_prefix(':') {
            let (cmd, arg) = rest.split_once(' ').unwrap_or((rest, ""));
            if cmd == "more" && !input.is_empty() {
                if !expanded {
                    cands = eng.query_expanded(&input);
                    expanded = true;
                }
                let pages = cands.len().div_ceil(PAGE).max(1);
                page = arg
                    .trim()
                    .parse::<usize>()
                    .map_or(page + 1, |n| n.saturating_sub(1))
                    .min(pages - 1);
                println!(
                    "{}    [第 {}/{} 页]",
                    display(&cands[page * PAGE..], &input),
                    page + 1,
                    pages
                );
                continue;
            }
            page = 0;
            expanded = false;
            cands.clear();
            if matches!(
                cmd,
                "ctx" | "scene" | "privacy" | "approve" | "revoke" | "clear"
            ) {
                input.clear();
            }
            match cmd {
                "q" => break,
                "ctx" => eng.set_context(arg),
                "scene" => eng.set_scene(arg),
                "privacy" => {
                    eng.set_privacy(arg == "on");
                    preview.clear();
                }
                "history" if !eng.config.privacy => {
                    let page = arg.parse::<usize>().unwrap_or(1).saturating_sub(1);
                    preview = eng
                        .user
                        .history
                        .reviewable()
                        .skip(page.saturating_mul(50))
                        .take(50)
                        .cloned()
                        .collect();
                    for (i, row) in preview.iter().enumerate() {
                        let state = if row.approved() {
                            "已使用"
                        } else {
                            "待确认"
                        };
                        println!("{} [{}] {}", i + 1, state, row.text());
                    }
                    println!("使用 :history 页码 翻页，使用 :approve 序号 或 :revoke 序号，处理后需重新查看");
                }
                "approve" | "revoke" if !eng.config.privacy => {
                    let item = arg
                        .parse::<usize>()
                        .ok()
                        .and_then(|i| i.checked_sub(1))
                        .and_then(|i| preview.get(i));
                    let changed = item.is_some_and(|row| eng.review_history(row, cmd == "approve"));
                    if changed {
                        println!(
                            "已更新本机学习范围。保存结果 {:?}",
                            eng.save_user(&user_path)
                        );
                    } else {
                        println!("无效或过期的选择，请先用 :history 查看可用记录");
                    }
                    preview.clear();
                }
                "clear" if !eng.config.privacy => {
                    eng.user.clear();
                    eng.set_context("");
                    preview.clear();
                    println!(
                        "已清空本机历史与个人偏好。保存结果 {:?}",
                        eng.save_user(&user_path)
                    );
                }
                "alpha" => eng.config.alpha = arg.parse().unwrap_or(0.3),
                "save" => println!("{:?}", eng.save_user(&user_path)),
                _ => println!("未知命令"),
            }
            continue;
        }
        if let Ok(k) = line.parse::<usize>() {
            let visible = if expanded {
                &cands[page * PAGE..cands.len().min((page + 1) * PAGE)]
            } else {
                cands.as_slice()
            };
            if let Some(c) = visible.get(k.wrapping_sub(1)).cloned() {
                let r = eng.select(&input, &c);
                if let Some(t) = r.commit {
                    println!("上屏：{t}    （上文：{}）", eng.context());
                }
                input = r.remaining;
            }
        } else if !line.is_empty() {
            input = line.to_string();
        } else if input.is_empty() {
            cands = eng.predict_next(8);
            let s: Vec<String> = cands
                .iter()
                .enumerate()
                .map(|(i, c)| format!("{}.{}", i + 1, c.text))
                .collect();
            println!("联想：{}", s.join("  "));
            continue;
        }
        page = 0;
        expanded = false;
        if input.is_empty() {
            cands.clear();
            continue;
        }
        let t = std::time::Instant::now();
        cands = eng.query(&input);
        let ms = t.elapsed().as_secs_f64() * 1000.0;
        println!("{}    [{ms:.1}ms]  :more 翻页", display(&cands, &input));
    }
    if let Err(error) = eng.save_user(&user_path) {
        eprintln!("本次变更未保存。{error}");
    }
}
