package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

/** Five-column PredictionEval inputs, with ranks and competitors for an offline corpus review. */
public final class DialogueProbe {
    private static String display(String s) {
        return s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 4) throw new IllegalArgumentException("data cases prediction outcomes");
        Engine e = PredictionEval.load(args);
        if (e.neural == null || !e.preferChat) throw new IllegalStateException("Expected default chat engine");
        try (BufferedReader in = Files.newBufferedReader(Paths.get(args[1]), StandardCharsets.UTF_8);
             BufferedWriter out = Files.newBufferedWriter(Paths.get(args[3]), StandardCharsets.UTF_8)) {
            String s;
            while ((s = in.readLine()) != null) {
                String[] p = s.split("\\t", -1);
                if (p.length != 5 || p[4].isEmpty()) throw new IllegalArgumentException("test row");
                e.setContext(p[2]);
                e.t9 = p[1].equals("t9") || p[1].startsWith("t9_");
                String code = e.t9 ? Engine.toT9(p[3]) : p[3];
                List<Engine.Candidate> cs;
                if (code.isEmpty()) {
                    cs = e.predictNext(12);
                } else {
                    List<Engine.Candidate> first = e.query(code, false);
                    List<Engine.Candidate> second = e.rerankCopy(first);
                    cs = second == null ? first : second;
                }
                int rank = 0;
                for (int i = 0; i < cs.size(); ++i) {
                    Engine.Candidate c = cs.get(i);
                    if (c.text.equals(p[4]) && c.consumed == code.length()) {
                        rank = i + 1;
                        break;
                    }
                }
                out.write(s);
                out.write("\t"+code+"\t"+rank);
                for (int i = 0; i < 5; ++i) {
                    out.write('\t');
                    if (i >= cs.size()) continue;
                    Engine.Candidate c = cs.get(i);
                    out.write(display(c.text));
                    if (c.consumed != code.length()) out.write("〔"+c.consumed+"键〕");
                }
                out.newLine();
            }
        }
        if (e.neural.lastError != null) throw new IllegalStateException(e.neural.lastError);
    }
}
