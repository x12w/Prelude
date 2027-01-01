package com.shurufa.ime;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Fixed, independent tasks. Also compiles against 0.1.20 for direct comparison. */
public final class PredictionEval {
    private static final class Stats {
        int total, top1, top3, top5, shown, chars, edits;
        private static int distance(String a, String b) {
            int[] dp=new int[b.length()+1];
            for (int j=0; j<=b.length(); j++) dp[j]=j;
            for (int i=1; i<=a.length(); i++) {
                int diag=dp[0];
                dp[0]=i;
                for (int j=1; j<=b.length(); j++) {
                    int prev=dp[j];
                    dp[j]=Math.min(1+Math.min(prev,dp[j-1]),diag+(a.charAt(i-1)==b.charAt(j-1)?0:1));
                    diag=prev;
                }
            }
            return dp[b.length()];
        }
        final ArrayList<Long> times = new ArrayList<>();
        int count(List<Engine.Candidate> cs, String code, String target, long elapsed) {
            times.add(elapsed);
            total++;
            if (Boolean.getBoolean("characterMetrics")) {
                chars+=target.length();
                edits+=distance(target,cs.isEmpty() ? "" : cs.get(0).text);
            }
            if (!cs.isEmpty()) shown++;
            for (int i = 0; i < Math.min(cs.size(), 5); ++i) {
                Engine.Candidate c = cs.get(i);
                if (c.text.equals(target) && c.consumed == code.length()) {
                    if (i == 0) ++top1;
                    if (i < 3) ++top3;
                    ++top5;
                    return i+1;
                }
            }
            return 0;
        }
        double percentile(int p) { return times.get((times.size() * p - 1) / 100) / 1e6; }
        void print(String group) {
            Collections.sort(times);
            if (chars>0) System.err.printf(Locale.ROOT,"CER\t%s\t%d\t%d\t%.4f%n",group,chars,edits,edits/(double)chars);
            System.out.printf(Locale.ROOT, "%s\t%d\t%d\t%d\t%d\t%d\t%.3f\t%.3f%n",
                group, total, top1, top3, top5, shown, percentile(50), percentile(95));
        }
    }

    static Engine load(String[] args) throws Exception {
        return load(args,!Boolean.getBoolean("noDaily") && !Boolean.getBoolean("previous"));
    }

    static Engine load(String[] args,boolean daily) throws Exception {
        Path data = Paths.get(args[0]);
        Engine e = new Engine();
        Path usage = Paths.get(args[2], "frequency-zh.bin");
        Path common = Paths.get(args[2], "common.tsv");
        try (InputStream lex = Files.newInputStream(data.resolve("lexicon.tsv"));
             InputStream bi = Files.newInputStream(data.resolve("bigram.tsv"));
             InputStream weights = Files.isRegularFile(usage) && !Boolean.getBoolean("noFrequency")
                     ? Files.newInputStream(usage) : null;
             InputStream everyday = Files.isRegularFile(common) && !Boolean.getBoolean("noCommon")
                     ? Files.newInputStream(common) : null) {
            // Keep the same evaluator usable against releases without PFQ1.
            try {
                Engine.class.getDeclaredMethod("load",InputStream.class,InputStream.class,InputStream.class,InputStream.class)
                        .invoke(e,lex,bi,weights,everyday);
            } catch (NoSuchMethodException older) {
                try {
                    Engine.class.getDeclaredMethod("load",InputStream.class,InputStream.class,InputStream.class)
                            .invoke(e,lex,bi,weights);
                } catch (NoSuchMethodException ignored) { e.load(lex,bi); }
            }
        }
        if (!"-".equals(args[2])) {
            Engine.class.getField("reviewFirst").setBoolean(e, true);
            try (InputStream context = Files.newInputStream(Paths.get(args[2], "context.tsv"));
                 InputStream terms = Files.newInputStream(Paths.get(args[2], "words.tsv"))) {
                Engine.class.getMethod("loadPrediction", InputStream.class, InputStream.class).invoke(e, context, terms);
            }
            // Keep the same harness usable against releases before the specialist existed.
            Path partial = Paths.get(args[2], "incomplete.tsv");
            String route = System.getProperty("incomplete", "blend");
            if (!route.equals("off") && !route.equals("hard") && !route.equals("blend"))
                throw new IllegalArgumentException("incomplete: off, hard or blend");
            if (!route.equals("off") && System.getProperty("incomplete") != null && !Files.isRegularFile(partial))
                throw new FileNotFoundException("requested specialist missing: " + partial);
            if (!route.equals("off") && Files.isRegularFile(partial)) {
                Class<?> cls = Class.forName("com.shurufa.ime.IncompleteRanker");
                try (InputStream in = Files.newInputStream(partial)) {
                    Object weights = cls.getDeclaredMethod("read", InputStream.class, boolean.class)
                            .invoke(null, in, route.equals("hard"));
                    Engine.class.getDeclaredField("incompleteRanker").set(e, weights);
                }
            }
            Path links = Paths.get(args[2], "chat-links.tsv");
            if (Files.isRegularFile(links)) try (InputStream in = Files.newInputStream(links)) {
                Engine.class.getDeclaredMethod("loadLinks", InputStream.class).invoke(e, in);
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path chat = Paths.get(args[2], "chat.tsv");
            if (Files.isRegularFile(chat)) try (InputStream in = Files.newInputStream(chat)) {
                Engine.class.getDeclaredMethod("loadChat", InputStream.class).invoke(e, in);
                Engine.class.getDeclaredField("preferChat").setBoolean(e, !Boolean.getBoolean("formal"));
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path sentence = Paths.get(args[2], "sentence.bin");
            Path spoken=Paths.get(args[2],"spoken.bin");
            if (!Boolean.getBoolean("noSpoken") && Files.isRegularFile(spoken)) try (InputStream in=Files.newInputStream(spoken)) {
                Engine.class.getDeclaredMethod("loadSpoken",InputStream.class).invoke(e,in);
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path phrases=Paths.get(args[2],"dialogue-zh.bin");
            if (!Boolean.getBoolean("noDialogue") && Files.isRegularFile(phrases)) try (InputStream in=Files.newInputStream(phrases)) {
                Engine.class.getDeclaredMethod("loadDialogue",InputStream.class).invoke(e,in);
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path exact=Paths.get(args[2],"exact-zh.bin");
            if (!Boolean.getBoolean("noCommon") && !Boolean.getBoolean("noExact") && Files.isRegularFile(exact))
                try (InputStream in=Files.newInputStream(exact)) {
                    Engine.class.getDeclaredMethod("loadExact",InputStream.class).invoke(e,in);
                } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path fields=Paths.get(args[2],"fields-zh.bin");
            if (!Boolean.getBoolean("noDialogue") && !Boolean.getBoolean("noFields") && Files.isRegularFile(fields))
                try (InputStream in=Files.newInputStream(fields)) {
                    Engine.class.getDeclaredMethod("loadFields",InputStream.class).invoke(e,in);
                } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path spellingPrior=Paths.get(args[2],"chat-spellings.bin");
            if (Files.isRegularFile(spellingPrior)) try (InputStream in=Files.newInputStream(spellingPrior)) {
                Engine.class.getDeclaredMethod("loadChatSpellings",InputStream.class).invoke(e,in);
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            if (Files.isRegularFile(sentence)) try (InputStream in = Files.newInputStream(sentence)) {
                Engine.class.getDeclaredMethod("loadSentencePrior", InputStream.class).invoke(e, in);
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path words = Paths.get(args[2], "daily-zh.bin");
            if (daily && Files.isRegularFile(words)) try (InputStream in = Files.newInputStream(words)) {
                Engine.class.getDeclaredMethod("loadDaily",InputStream.class).invoke(e,in);
                Path aligned=Paths.get(args[2],"aligned-zh.bin");
                if (Files.isRegularFile(aligned)) try (InputStream dataIn=Files.newInputStream(aligned)) {
                    Engine.class.getDeclaredMethod("loadAligned",InputStream.class).invoke(e,dataIn);
                }
                Path segments=Paths.get(args[2],"dialogue-split.onnx");
                if (!Boolean.getBoolean("noDialogue") && !Boolean.getBoolean("noSplit") && Files.isRegularFile(segments))
                    try (InputStream dataIn=Files.newInputStream(segments)) {
                        Engine.class.getDeclaredMethod("loadSegments",InputStream.class).invoke(e,dataIn);
                    } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
                Path semantic=Paths.get(args[2],"semantic-zh.bin");
                if (!Boolean.getBoolean("noSemantics") && Files.isRegularFile(semantic))
                    try (InputStream dataIn=Files.newInputStream(semantic)) {
                        Engine.class.getDeclaredMethod("loadSemantics",InputStream.class).invoke(e,dataIn);
                    } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
                Path topics=Paths.get(args[2],"topics-zh.bin");
                if (!Boolean.getBoolean("noSemantics") && !Boolean.getBoolean("noTopics") && Files.isRegularFile(topics))
                    try (InputStream dataIn=Files.newInputStream(topics)) {
                        Engine.class.getDeclaredMethod("loadTopics",InputStream.class).invoke(e,dataIn);
                    } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
                Path continuation=Paths.get(args[2],"dialogue-next.bin");
                if (!Boolean.getBoolean("noDialogue") && !Boolean.getBoolean("noContinuations")
                        && Files.isRegularFile(continuation)) try (InputStream dataIn=Files.newInputStream(continuation)) {
                    Engine.class.getDeclaredMethod("loadContinuations",InputStream.class).invoke(e,dataIn);
                } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
                Path nine=Paths.get(args[2],"nine-initials.bin");
                if (!Boolean.getBoolean("noNineInitials") && Files.isRegularFile(nine))
                    try (InputStream dataIn=Files.newInputStream(nine)) {
                        Engine.class.getDeclaredMethod("loadNineInitials",InputStream.class).invoke(e,dataIn);
                    }
                Path order=Paths.get(args[2],"nine-order.bin");
                if (Files.isRegularFile(order) && !Boolean.getBoolean("noNineOrder"))
                    try (InputStream dataIn=Files.newInputStream(order)) {
                        Engine.class.getDeclaredMethod("loadNineOrder",InputStream.class).invoke(e,dataIn);
                    }
                Path shortKeys=Paths.get(args[2],"nine-short.bin");
                if (Files.isRegularFile(shortKeys) && !Boolean.getBoolean("noNineOrder"))
                    try (InputStream dataIn=Files.newInputStream(shortKeys)) {
                        Engine.class.getDeclaredMethod("loadNineShort",InputStream.class).invoke(e,dataIn);
                    }
                Path clauses=Paths.get(args[2],"nine-phrases.bin");
                if (Files.isRegularFile(clauses) && !Boolean.getBoolean("noNineOrder"))
                    try (InputStream dataIn=Files.newInputStream(clauses)) {
                        Engine.class.getDeclaredMethod("loadNinePhrases",InputStream.class).invoke(e,dataIn);
                    }
                Path pairs = Paths.get(args[2],"daily-zh-links.bin");
                if (Files.isRegularFile(pairs) && !Boolean.getBoolean("noLinks"))
                    try (InputStream table=Files.newInputStream(pairs)) {
                        Engine.class.getDeclaredMethod("loadDailyLinks",InputStream.class).invoke(e,table);
                    }
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            Path classics = Paths.get(args[2], "classics.bin");
            if (Files.isRegularFile(classics)) try (InputStream in = Files.newInputStream(classics)) {
                Engine.class.getDeclaredMethod("loadClassics", InputStream.class).invoke(e, in);
            } catch (NoSuchMethodException ignored) { /* Older source tree. */ }
            // 固定到 APK 的官方 v2 快照也属于离线默认配置。旧版源码仍可用同一入口对比。
            Path official = Paths.get(args[2], "official.tsv");
            if (Files.isRegularFile(official)) {
                Class<?> cls = Class.forName("com.shurufa.ime.WordPack");
                byte[] bytes = Files.readAllBytes(official);
                int[] version = new int[1];
                Object rows = cls.getDeclaredMethod("rows2", byte[].class, int[].class).invoke(null, bytes, version);
                String sha = (String)cls.getDeclaredMethod("sha256", byte[].class).invoke(null, (Object)bytes);
                Object pack = cls.getDeclaredMethod("fromRows2", int.class, String.class, java.util.TreeMap.class)
                        .invoke(null, version[0], sha, rows);
                Engine.class.getDeclaredMethod("install", cls).invoke(e, pack);
            }
            Path rules = Paths.get(args[2], "spellings.tsv");
            if (Files.isRegularFile(rules)) try (InputStream in = Files.newInputStream(rules)) {
                Engine.class.getDeclaredMethod("loadSpellings", InputStream.class).invoke(e, in);
            }
        }
        // Keep compatibility with 0.1.20, which has no WordPack or install method.
        if (System.getProperty("wordpack") != null) {
            Class<?> pack = Class.forName("com.shurufa.ime.WordPack");
            byte[] bytes = Files.readAllBytes(Paths.get(System.getProperty("wordpack")));
            Object parsed = pack.getDeclaredMethod("parse", byte[].class).invoke(null, (Object)bytes);
            Engine.class.getDeclaredMethod("install", pack).invoke(e, parsed);
        }
        if (!Boolean.getBoolean("basic")) {
            Path model = Paths.get(args[2], "candidates.onnx");
            if (!Files.isRegularFile(model)) model = data.resolve("lm/model.onnx");
            e.neural = new Neural(Files.readAllBytes(model),
                new String(Files.readAllBytes(data.resolve("lm/vocab.txt")), "UTF-8"));
        }
        // 同一份任务分别模拟冷启动和常用简拼。旧版在覆盖足够的简拼样本后
        // 将两项罚分降至 1.2 / 1.1，新版只给声母对齐的整段候选加权。
        if (Boolean.getBoolean("initialsHabit")) {
            try {
                Engine.class.getDeclaredField("initialPreference").setDouble(e, 1.0);
            } catch (NoSuchFieldException previous) {
                Engine.class.getField("abbrevPenalty").setDouble(e, 1.2);
                Engine.class.getField("abbrevPenaltyPure").setDouble(e, 1.1);
            }
        }
        return e;
    }

    // Isolate tap-only insertions. The existing UI switch also controls a
    // separate decoder for partially spelled last syllables (e.g. niha).
    private static void checkTaps(Engine e,List<Engine.Candidate> first,List<Engine.Candidate> ranked) {
        if (first.isEmpty()) return;
        if (first.get(0).completion || ranked.get(0).completion)
            throw new AssertionError("completion displaced the automatic choice");
        ArrayList<Engine.Candidate> direct=new ArrayList<>();
        for (Engine.Candidate c:first) if (!c.completion) direct.add(c);
        if (direct.size()==first.size()) return;
        List<Engine.Candidate> again=e.rerankCopy(direct);
        Engine.Candidate expected=(again==null ? direct : again).get(0);
        if (!expected.text.equals(ranked.get(0).text) || expected.consumed!=ranked.get(0).consumed)
            throw new AssertionError("tap-only insertion affected the automatic choice");
    }

    private static void checkManual(Engine e,String code,List<Engine.Candidate> result) {
        if (!result.isEmpty() && result.get(0).completion) throw new AssertionError("automatic completion");
        boolean offered=false;
        for (Engine.Candidate c:result) offered|=c.completion;
        if (!offered) return;
        e.offerCompletions=false;
        try {
            List<Engine.Candidate> first=e.query(code,false);
            List<Engine.Candidate> second=e.rerankCopy(first);
            List<Engine.Candidate> direct=second==null ? first : second;
            for (Engine.Candidate c:direct) if (c.completion) throw new AssertionError("completion switch");
            if (direct.isEmpty() || !result.get(0).text.equals(direct.get(0).text)
                    || result.get(0).consumed!=direct.get(0).consumed)
                throw new AssertionError("automatic choice changed");
        } finally { e.offerCompletions=true; }
    }

    public static void main(String[] args) throws Exception {
        evaluate(load(args),Paths.get(args[1]),System.getProperty("outcomes"));
    }

    // Compare ordered lists, including the first frame, without exporting
    // public held-out utterances or their predictions.
    private static String digest(List<Engine.Candidate> list,java.security.MessageDigest hash) {
        if (list==null) return "-";
        StringBuilder row=new StringBuilder();
        for (Engine.Candidate c:list)
            row.append(c.consumed).append('/').append(c.completion ? '1' : '0')
                    .append(c.corrected ? '1' : '0').append('/').append(c.text.length()).append(':').append(c.text);
        StringBuilder hex=new StringBuilder();
        for (byte b:hash.digest(row.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            hex.append(Integer.toHexString(256+(b&255)),1,3);
        return hex.toString();
    }

    static void evaluate(Engine e, Path input, String outcomes) throws Exception {
        Map<String, Stats> groups = new LinkedHashMap<>();
        e.query("jintian"); e.predictNext(12);
        boolean deferred = Boolean.getBoolean("deferred");
        boolean edits = Boolean.getBoolean("pairedEdits");
        java.security.MessageDigest hash=Boolean.getBoolean("candidateDigest")
                ? java.security.MessageDigest.getInstance("SHA-256") : null;
        boolean frames = Boolean.getBoolean("firstFrameTiming");
        List<String> ranks = new ArrayList<>();
        int limit = Integer.getInteger("limit", Integer.MAX_VALUE);
        String filter = System.getProperty("tasks", ".*");
        System.out.println("data\ttask\tn\ttop1\ttop3\ttop5\tshown\tms_p50\tms_p95");
        for (String row : Files.readAllLines(input)) {
            String[] p = row.split("\t", -1);
            if (p.length != 5) throw new IllegalArgumentException("expected 5 columns");
            if (!p[1].matches(filter)) continue;
            String key = p[0] + "\t" + p[1];
            Stats s = groups.computeIfAbsent(key, unused -> new Stats());
            if (s.total >= limit) continue;
            e.setContext(p[2]);
            e.t9 = p[1].equals("t9") || p[1].startsWith("t9_");
            String code = e.t9 ? Engine.toT9(p[3]) : p[3];
            long firstElapsed=0, start = System.nanoTime();
            List<Engine.Candidate> result,first=null;
            if (code.isEmpty()) result = e.predictNext(12);
            else if (deferred) {
                // Match the two-stage keyboard path, including completion/symbol reinsertion.
                first = e.query(code, false);
                if (frames) firstElapsed=System.nanoTime()-start;
                List<Engine.Candidate> second = e.rerankCopy(first);
                result = second == null ? first : second;
            } else result = e.query(code);
            int rank = s.count(result, code, p[4], System.nanoTime() - start);
            if (frames && first!=null)
                groups.computeIfAbsent(p[0]+"-first\t"+p[1], unused -> new Stats())
                        .count(first,code,p[4],firstElapsed);
            if (first!=null && Boolean.getBoolean("checkTaps")) checkTaps(e,first,result);
            if (Boolean.getBoolean("checkManual")) checkManual(e,code,result);
            if (outcomes != null) {
                String rowResult=key+"\t"+rank+"\t"+(result.isEmpty() ? "0" : "1");
                if (edits) rowResult+="\t"+Stats.distance(p[4],result.isEmpty() ? "" : result.get(0).text);
                if (hash!=null) {
                    int width=0, exact=0;
                    for (int i=0;i<result.size();i++) {
                        Engine.Candidate c=result.get(i);
                        if (c.consumed==code.length() && c.text.length()==p[4].length()) {
                            ++width;
                            if (c.text.equals(p[4]) && exact==0) exact=i+1;
                        }
                    }
                    rowResult+="\t"+width+"\t"+exact+"\t"+digest(first,hash)+"\t"+digest(result,hash);
                }
                ranks.add(rowResult);
            }
        }
        if (outcomes != null) Files.write(Paths.get(outcomes), ranks, java.nio.charset.StandardCharsets.UTF_8);
        for (Map.Entry<String, Stats> item : groups.entrySet()) item.getValue().print(item.getKey());
        if (e.neural != null && e.neural.lastError != null) throw new IllegalStateException(e.neural.lastError);
    }
}
