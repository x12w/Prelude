//! 交互演示：cargo run --release --bin demo -- ../data [用户状态文件，默认在系统临时目录]
//!
//! 输入拼音回车查看候选；输入数字选择；空行查看联想。
//! 命令：:ctx 文本  设置上文 | :scene 名称 | :privacy on/off | :alpha 0.5 | :save 路径 | :q

use std::io::{self, BufRead, Write};
use std::path::PathBuf;

use shurufa_engine::Engine;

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
        .unwrap_or_else(|| std::env::temp_dir().join("shurufa-demo-user.tsv"));
    let _ = eng.load_user(&user_path);

    let stdin = io::stdin();
    let mut input = String::new();
    let mut cands = Vec::new();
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
            match cmd {
                "q" => break,
                "ctx" => eng.set_context(arg),
                "scene" => eng.set_scene(arg),
                "privacy" => eng.config.privacy = arg == "on",
                "alpha" => eng.config.alpha = arg.parse().unwrap_or(0.3),
                "save" => println!("{:?}", eng.save_user(&user_path)),
                _ => println!("未知命令"),
            }
            continue;
        }
        if let Ok(k) = line.parse::<usize>() {
            if let Some(c) = cands.get(k.wrapping_sub(1)).cloned() {
                let r = eng.select(&input, &c);
                if let Some(t) = r.commit {
                    println!("上屏：{t}    （上文：{}）", eng.context());
                }
                input = r.remaining;
            }
        } else if !line.is_empty() {
            input = line.to_string();
        } else if input.is_empty() {
            let p = eng.predict_next(8);
            let s: Vec<String> = p
                .iter()
                .enumerate()
                .map(|(i, c)| format!("{}.{}", i + 1, c.text))
                .collect();
            println!("联想：{}", s.join("  "));
            continue;
        }
        if input.is_empty() {
            cands.clear();
            continue;
        }
        let t = std::time::Instant::now();
        cands = eng.query(&input);
        let ms = t.elapsed().as_secs_f64() * 1000.0;
        let s: Vec<String> = cands
            .iter()
            .take(9)
            .enumerate()
            .map(|(i, c)| format!("{}.{}", i + 1, c.text))
            .collect();
        println!("{}    [{ms:.1}ms]", s.join("  "));
    }
    let _ = eng.save_user(&user_path);
}
