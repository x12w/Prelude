//! 桌面与 iOS 共用的 Rust 引擎。用法：shurufa-bench <资源目录> <desktop|phone>
//! 协议见 benchmark/README.md。逐键驱动真实会话，与用户打字走同一条路径。
use shurufa_engine::native::{key, Resources, Session};
use std::{
    io::{self, BufRead, Write},
    path::Path,
    time::Instant,
};

const PAGE: usize = 9;

struct Typing {
    session: Session,
    revision: u64,
}

impl Typing {
    /// 走到第 n 个候选为止，再回到首页。
    fn list(&mut self, n: usize) -> Vec<(String, i64)> {
        let mut out = vec![];
        let mut pages = 0;
        loop {
            let page = self.session.page();
            let size = page.len();
            let first = page.first().map(|c| (c.text.clone(), c.consumed));
            // hint 非空的是续写或纠错提示，文字仍会原样上屏。
            out.extend(page.iter().map(|c| (c.text.clone(), c.consumed as i64)));
            if size < PAGE || out.len() >= n {
                break;
            }
            self.session.key(key::PAGE_DOWN, 0);
            if self.session.page().first().map(|c| (c.text.clone(), c.consumed)) == first {
                break;
            }
            pages += 1;
        }
        for _ in 0..pages {
            self.session.key(key::PAGE_UP, 0);
        }
        out.truncate(n);
        out
    }

    fn pick(&mut self, index: usize) -> bool {
        for _ in 0..index / PAGE {
            self.session.key(key::PAGE_DOWN, 0);
        }
        // 会话只接受当前版本号，版本号只增不减。
        for r in self.revision..self.revision + 100_000 {
            if self.session.choose(r, index % PAGE) {
                self.revision = r;
                return true;
            }
        }
        false
    }
}

fn main() -> io::Result<()> {
    let args: Vec<String> = std::env::args().collect();
    let data = Resources::load(Path::new(&args[1]))?;
    let phone = args[2] == "phone";
    let mut out = io::stdout().lock();
    let schemes = if phone { "pinyin,t9" } else { "pinyin" };
    writeln!(out, "ready\t{schemes}\tcontext,next")?;
    out.flush()?;
    let start = |nine: bool, context: &str| {
        let mut session = Session::new(data.clone(), phone, phone);
        if nine {
            session.key(key::SET_T9, 0);
        }
        session.set_context(context);
        Typing { session, revision: 0 }
    };
    let mut typing = start(false, "");
    for line in io::stdin().lock().lines() {
        let line = line?;
        let f: Vec<&str> = line.split('\t').collect();
        match f[0] {
            "start" | "time" => {
                typing = start(f[1] == "1", f[2]);
                let mut times = vec![];
                for b in f[3].bytes() {
                    let t = Instant::now();
                    typing.session.key(b as u32, 0);
                    std::hint::black_box(typing.session.page().len());
                    times.push(t.elapsed().as_micros().to_string());
                }
                writeln!(out, "{}", if f[0] == "time" { times.join("\t") } else { "ok".into() })?;
            }
            "list" => {
                let row: Vec<_> = typing
                    .list(f[1].parse().unwrap())
                    .into_iter()
                    .map(|(t, n)| format!("{t}\x1f{n}"))
                    .collect();
                writeln!(out, "{}", row.join("\t"))?;
            }
            "next" => {
                let row: Vec<_> = data.predict(f[1]).into_iter().map(|c| c.text).collect();
                writeln!(out, "{}", row.join("\t"))?;
            }
            "pick" => {
                let ok = typing.pick(f[1].parse().unwrap());
                writeln!(out, "{}", if ok { "ok" } else { "fail" })?;
            }
            _ => writeln!(out, "fail")?,
        }
        out.flush()?;
    }
    Ok(())
}
