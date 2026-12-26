package com.shurufa.ime;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** 安卓引擎。参数：<data> <prediction>。协议见 benchmark/README.md。
 *  走键盘的两段流程：先查询，再重排；翻到底后接上展开面板里的分组候选。 */
public final class AndroidBench {
    private static List<Engine.Candidate> ask(Engine e, String code) {
        List<Engine.Candidate> first = e.query(code, false);
        List<Engine.Candidate> ranked = e.rerankCopy(first);
        return ranked == null ? first : ranked;
    }

    public static void main(String[] args) throws Exception {
        boolean privateField = args.length == 3 && "--private-field".equals(args[2]);
        if (args.length != 2 && !privateField)
            throw new IllegalArgumentException("AndroidBench <data> <prediction> [--private-field]");
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), false, "UTF-8");
        System.setOut(System.err);
        Engine e = PredictionEval.load(new String[]{args[0], "", args[1]});
        try (InputStream in = Files.newInputStream(Paths.get(args[1], "rare.tsv"))) { e.loadRare(in); }
        // 学习功能的“先确认再记住”与预测无关，按安装后的初始状态关闭。
        e.reviewFirst = false;
        // 测试编辑器声明 IME_FLAG_NO_PERSONALIZED_LEARNING。ShurufaIME 还会设置隐私模式，
        // 它会改变候选召回与重排，不能只依靠清空历史来模拟。
        e.privacy = privateField;
        out.println("ready\tpinyin,t9\t" + (privateField ? "private_field" : "context,next"));
        out.flush();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String rest = "";
        List<Engine.Candidate> row = new ArrayList<>(), shown = new ArrayList<>();
        int serial = 0;
        for (String line; (line = in.readLine()) != null; out.flush()) {
            String[] f = line.split("\t", -1);
            if (f[0].equals("start") || f[0].equals("time")) {
                e.cancelPending();
                e.resetSession("bench" + serial++);
                e.t9 = f[1].equals("1");
                e.setContext(f[2]);
                rest = f[3];
                if (f[0].equals("start")) {
                    row = ask(e, rest);
                    out.println("ok");
                } else {
                    StringJoiner times = new StringJoiner("\t");
                    for (int i = 1; i <= rest.length(); i++) {
                        long t = System.nanoTime();
                        row = ask(e, rest.substring(0, i));
                        times.add(Long.toString((System.nanoTime() - t) / 1000));
                    }
                    out.println(times);
                }
            } else if (f[0].equals("list")) {
                int n = Integer.parseInt(f[1]);
                shown = new ArrayList<>(row);
                // KeyboardView.moreW() 在候选栏为空时隐藏展开按钮。
                // 这时 expandPrefixes 仍可能返回分组，不能当成可点选的候选。
                if (!shown.isEmpty() && shown.size() < n) {
                    Set<String> seen = new HashSet<>();
                    for (Engine.Candidate c : shown) seen.add(c.text + "/" + c.consumed);
                    for (Engine.Group g : e.expandPrefixes(rest, row))
                        for (Engine.Candidate c : g.items) if (seen.add(c.text + "/" + c.consumed)) shown.add(c);
                }
                StringJoiner cells = new StringJoiner("\t");
                for (Engine.Candidate c : shown.subList(0, Math.min(n, shown.size())))
                    cells.add(c.text + "\u001f" + (c.isSymbol() ? rest.length() : c.consumed));
                out.println(cells);
            } else if (f[0].equals("next")) {
                e.cancelPending();
                e.resetSession("bench" + serial++);
                e.t9 = false;
                e.setContext(f[1]);
                StringJoiner words = new StringJoiner("\t");
                for (Engine.Candidate c : e.predictNext(12)) words.add(c.text);
                out.println(words);
            } else if (f[0].equals("pick")) {
                Engine.SelectResult s = e.select(rest, shown.get(Integer.parseInt(f[1])), false);
                rest = s.commit == null ? s.remaining : "";
                row = rest.isEmpty() ? new ArrayList<>() : ask(e, rest);
                out.println(rest.length());
            } else out.println("fail");
        }
        out.flush();
        System.exit(0);
    }
}
