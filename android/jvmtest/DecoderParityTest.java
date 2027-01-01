package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Differential checks against the no-NDK implementation. No live user data. */
public final class DecoderParityTest {
    private final JavaLearning javaLearning = new JavaLearning();
    private final JavaWords java;
    private final RustDecoder rust;
    private final Map<String, Short> syllables = new HashMap<>();
    private int checked, contextualized, abbreviated;

    private DecoderParityTest(Path prediction) throws IOException {
        if (!DecoderBackend.SHARED) throw new AssertionError("Require Rust decoder");
        byte[] bytes = Files.readAllBytes(prediction.resolve("exact-zh.bin"));
        java = new JavaWords(new ByteArrayInputStream(bytes), javaLearning);
        rust = new RustDecoder(new ByteArrayInputStream(bytes));
        for (String part : Files.readAllLines(prediction.resolve("syllables.txt")).get(0).split(" "))
            syllables.put(part, (short)syllables.size());
    }

    private static String describe(ExactWords.Hit h) {
        return h.text + "/" + h.reading + "/" + h.weight + "/" + h.omitted + "/" + h.references
                + "/" + h.familiar + "/" + h.traffic + "/" + h.known + "/" + h.supported + "/" + h.nominal
                + "/" + h.topic + "/" + h.joined + "/" + h.technical + "/" + h.baseScore()
                + "/" + h.termScore() + "/" + h.initialScore() + "/" + h.contextFit;
    }

    private void same(String input, List<ExactWords.Hit> expected, List<ExactWords.Hit> actual) {
        checked++;
        if (expected.size() != actual.size())
            throw new AssertionError(input + " size " + expected.size() + " != " + actual.size());
        for (int i = 0; i < expected.size(); i++) {
            ExactWords.Hit a = expected.get(i), b = actual.get(i);
            if (!describe(a).equals(describe(b)))
                throw new AssertionError(input + " [" + i + "] " + describe(a) + " != " + describe(b));
        }
    }

    private void contextual(String code, String context, List<ExactWords.Hit> a, List<ExactWords.Hit> b,
                            boolean initials, boolean shortDigits) {
        same(code, a, b);
        if (a.isEmpty()) return;
        if (java.contextualize(a, context, initials, shortDigits)
                != rust.contextualize(b, context, initials, shortDigits))
            throw new AssertionError("lead: " + code);
        contextualized++;
        same(code, a, b);
        initialOrder(code, a, b);
    }

    private static final double[] COSTS = {3.1, 3.35, 3.4, 3.5, 3.6, 3.75, 3.8, 3.95, 4, 4.2, 4.65,
            4.8, 5.5, Double.POSITIVE_INFINITY, Double.NaN};
    private static final String[] HEADS = {"测试样本", "我是学生", "这件事情", "吃饭吗", "技术审计"};

    private void initialOrder(String code, List<ExactWords.Hit> a, List<ExactWords.Hit> b) {
        if (a.isEmpty()) return;
        for (ExactWords.Mode mode : ExactWords.Mode.values()) {
            int i = abbreviated++;
            double cost = COSTS[(i / 6 + mode.ordinal()) % COSTS.length];
            if ((i / 6 & 1) != 0) cost = Math.nextUp(cost);
            int keys = 3 + (i / 6 + code.length()) % 6;
            String text = HEADS[i % HEADS.length];
            boolean corrected = i % 7 == 0, onPage = (i / 12 & 1) == 0;
            ExactWords.Order expected = java.initialOrder(a, text, keys, mode, cost, corrected, onPage);
            ExactWords.Order actual = rust.initialOrder(b, text, keys, mode, cost, corrected, onPage);
            if (expected != actual) throw new AssertionError("initial order " + code + " #" + i + " " + mode);
        }
    }

    private void replies() {
        for (String text : Arrays.asList("", "字", "好好休息吧", "有两个人", "今天很好", "我有时间", "给三本书"))
            for (String other : Arrays.asList(null, "有三个人", "有三个字", "今天真好", "今天很冷", "给两本书"))
                if (java.shortReply(text, other) != rust.shortReply(text, other))
                    throw new AssertionError("reply shape: " + text + " vs " + other);
    }

    private void digits() {
        String context = "蛋白质核糖核酸聚合酶胰岛素受体抑制剂";
        if (!java.fieldContext(context) || !rust.fieldContext(context))
            throw new AssertionError("fixture must exercise technical-context ranking");
        for (int n = 2; n <= 4; n++) {
            for (int number = 0; number < 1 << (3 * n); number++) {
                StringBuilder digits = new StringBuilder();
                for (int i = 0; i < n; i++) digits.append((char)('2' + ((number >> (3*i)) & 7)));
                String code = digits.toString();
                same(code, java.digitOpenings(code,n,40), rust.digitOpenings(code,n,40));
                same(code, java.shortTerms(code), rust.shortTerms(code));
                same(code, java.initials(code,true,1), rust.initials(code,true,1));
                contextual(code, context, java.fieldInitials(code), rust.fieldInitials(code), true, true);
                same(code, java.lookup(code,true), rust.lookup(code,true));
                same(code, java.pickedTerms("中",code,true), rust.pickedTerms("中",code,true));
            }
        }
    }

    private void preference(String code, boolean nine) {
        List<ExactWords.Hit> a = java.lookup(code,nine), b = rust.lookup(code,nine);
        same(code, a, b);
        if (a.isEmpty() || code.length() < 5) return;
        double[] scores = {-8, -5.8, -5, -4.8, -4.3, -4.2, -3};
        for (int i = 0; i < 16; i++) {
            boolean aligned = (i & 1) != 0, assembled = (i & 2) != 0;
            boolean known = (i & 4) != 0, domain = (i & 8) != 0;
            String head = a.size() > 1 && i % 3 == 0 ? a.get(1).text : "今日清晨";
            if (a.get(0).text.equals(head)) continue;
            double score = scores[(i + code.length()) % scores.length];
            boolean expected = java.preferTerm(a,head,code.length(),nine,aligned,score,assembled,known,domain);
            boolean actual = rust.preferTerm(b,head,code.length(),nine,aligned,score,assembled,known,domain);
            if (expected != actual) throw new AssertionError("whole-word lead " + code + " #" + i);
            checked++;
        }
    }

    private void spelling(Path prediction) throws IOException {
        for (String code : Arrays.asList("xi'an", "x'ian", "lvewei", "luewei", "nihao", "lu'24",
                "luci", "lv'24", "58'24", "l'uci", "582'4", "lu''ci", "lu24", "异", "ä", "9a"))
            for (boolean t9 : new boolean[]{false, true})
                same(code, java.lookup(code,t9), rust.lookup(code,t9));
        for (String line : Files.readAllLines(prediction.resolve("words.tsv"))) {
            if (line.startsWith("PreludeWords")) continue;
            String[] fields = line.split("\t"), parts = fields[1].split(" ");
            String code = String.join("", parts), digits = KeyGeometry.toT9(code);
            String context = "蛋白质核糖核酸聚合酶胰岛素受体抑制剂";
            contextual(code, context, java.lookup(code,false), rust.lookup(code,false), false, false);
            preference(code, false);
            preference(digits, true);
            StringBuilder initials = new StringBuilder();
            for (String part : parts) initials.append(part.charAt(0));
            String key = initials.toString();
            same(key, java.initials(key,false,1), rust.initials(key,false,1));
            same(key, java.vowelInitials(key), rust.vowelInitials(key));
            String mixed = parts[0] + key.substring(1);
            same(mixed, java.mixed(mixed,syllables), rust.mixed(mixed,syllables));
            same(mixed, java.initials(mixed,false,parts[0].length()), rust.initials(mixed,false,parts[0].length()));
            Set<String> none = Collections.emptySet();
            same(code, java.compounds(code,false,parts,fields[0],none),
                    rust.compounds(code,false,parts,fields[0],none));
            same(digits, java.compounds(digits,true,parts,fields[0],none),
                    rust.compounds(digits,true,parts,fields[0],none));
        }
        String[] parts = {"yi", "dao", "su", "zhu", "she"};
        String code = String.join("", parts);
        for (String word : new String[]{"无关", "胰岛素", "注射", "胰岛素注射", "无关"}) {
            Set<String> blocked = Collections.singleton(word);
            List<ExactWords.Hit> actual = rust.compounds(code, false, parts, "已到速注射", blocked);
            same(code, java.compounds(code, false, parts, "已到速注射", blocked), actual);
            boolean found = actual.stream().anyMatch(hit -> hit.text.equals("胰岛素注射"));
            if (found != word.equals("无关")) throw new AssertionError("compound exclusion snapshot");
        }
    }

    // Force the cleanup path during a callback, without relying on GC timing
    // or exposing a public close operation for shared snapshots.
    private void retireWhileScoring(Path prediction, String text, String keys, String[] parts,
                                    byte[] edges, ExactWords.Scorer model, List<ExactWords.Hit> expected)
            throws Exception {
        RustDecoder old = new RustDecoder(Files.readAllBytes(prediction.resolve("exact-zh.bin")));
        Field token = RustDecoder.class.getDeclaredField("token");
        Method release = RustDecoder.class.getDeclaredMethod("release", long.class);
        token.setAccessible(true);
        release.setAccessible(true);
        CountDownLatch scoring = new CountDownLatch(1), resume = new CountDownLatch(1);
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try {
            Future<List<ExactWords.Hit>> pending = reader.submit(() ->
                old.embedded(text, keys, parts, edges, (joined, start, end) -> {
                    scoring.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS))
                            throw new AssertionError("index registry locked during scoring");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    return model.delta(joined, start, end);
                }));
            if (!scoring.await(10, TimeUnit.SECONDS)) throw new AssertionError("missing score callback");
            release.invoke(null, token.getLong(old));
            try {
                old.lookup("lu'24", true);
                throw new AssertionError("retired index accepted a new query");
            } catch (IllegalStateException retired) {
                // The pending query still owns its index. Only new readers are rejected.
            }
            if (rust.lookup("lu'24", true).isEmpty()) throw new AssertionError("unrelated index retired");
            resume.countDown();
            same(keys, expected, pending.get(10, TimeUnit.SECONDS));
        } finally {
            resume.countDown();
            reader.shutdownNow();
        }
    }

    private void embedded(Path prediction) throws Exception {
        int exercised = 0;
        final RuntimeException failure = new RuntimeException("model error");
        for (String line : Files.readAllLines(prediction.resolve("words.tsv"))) {
            if (line.startsWith("PreludeWords")) continue;
            String[] parts = (line.split("\t")[1] + " ren").split(" ");
            String keys = String.join("", parts);
            if (parts.length < 4 || parts.length > 7 || keys.length() < 8) continue;
            String text = "甲乙丙丁戊己".substring(0, parts.length - 1) + "人";
            byte[] edges = new byte[parts.length + 1];
            Arrays.fill(edges, (byte)1);
            for (double change : new double[]{-3, 1, Double.NEGATIVE_INFINITY}) {
                ExactWords.Scorer model = (joined, start, end) -> change;
                List<ExactWords.Hit> expected = java.embedded(text,keys,parts,edges,model);
                same(keys, expected, rust.embedded(text,keys,parts,edges,model));
                if (expected.isEmpty()) continue;
                if (exercised++ == 0) {
                    retireWhileScoring(prediction, text, keys, parts, edges, model, expected);
                    try {
                        rust.embedded(text,keys,parts,edges,(joined,start,end) -> { throw failure; });
                        throw new AssertionError("sentence exception was swallowed");
                    } catch (RuntimeException caught) {
                        if (caught != failure) throw caught;
                    }
                }
            }
        }
        if (exercised == 0) throw new AssertionError("no eligible embedded examples");
    }

    private static Map<String, Integer> terms(PredictionModel model) {
        Map<String, Integer> terms = new HashMap<>();
        for (WordPack.Term t : model.terms.terms) terms.put(t.word + "|" + t.reading, t.weight);
        return terms;
    }

    private static List<String> samples(LearningPolicy policy, String text, String reading,
                                        long at, String prev, long before, long now) {
        List<String> events = new java.util.ArrayList<>();
        policy.examples(text, reading, at, prev, before, now, new LearningPolicy.Samples() {
            @Override public void phrase(String word, String spelling, int count) {
                events.add("P " + word + " " + spelling + " " + count);
            }
            @Override public void next(String context, String word, int count) {
                events.add("N " + context + " " + word + " " + count);
            }
        });
        Collections.sort(events);
        return events;
    }

    private void rules() {
        LearningPolicy shared = DecoderBackend.LEARNING;
        for (String text : new String[]{null, "", "你", "你好", "我在上班", "卫生间", "回家", "怎么了？",
                "验证码", "口令", "一二三", "听我说", "aaa", "呜呜呜", "🍎🍎", "🚲🚲🚲", "甲\0乙", "\n\n\n", "\r\r\r",
                "开始测试今天下午大家还有什么新的安排", "这个句子可以用来测试个人词条最大长度吗"}) {
            if (javaLearning.sensitive(text) != shared.sensitive(text)
                    || javaLearning.eligible(text) != shared.eligible(text))
                throw new AssertionError("filter parity");
            checked++;
        }
        for (String excluded : LearningRules.EXCLUSIONS.split("\\|")) {
            for (String text : new String[]{excluded, "前" + excluded, "甲" + excluded + "乙"}) {
                if (!javaLearning.sensitive(text) || !shared.sensitive(text)
                        || javaLearning.eligible(text) || shared.eligible(text))
                    throw new AssertionError("filter omission");
                checked++;
            }
        }
        long now = 500 * ReviewHistory.DAY;
        String[][] examples = {{"今天", "jin tian"}, {"今天开会", "jin tian/kai hui"},
                {"今天开会", ""}, {"今天开会", "jin tian/bad hui"}, {"晚上好", "wan shang/hao"},
                {"下午开会讨论明天计划", "xia wu/kai hui/tao lun/ming tian/ji hua"},
                {"下午开会讨论明天计划", "xia wu kai hui tao lun ming tian ji hua"},
                {"验证码", "yan zheng ma"}, {"哈哈哈", "ha ha ha"}};
        for (String[] row : examples) for (String previous : new String[]{null, "星期天", "验证码"})
            for (int age : new int[]{0, 30, 60, 180, 210, 211, 241, 500})
                for (int priorAge : new int[]{0, 90, 500}) {
                    long at = now - age * ReviewHistory.DAY, before = now - priorAge * ReviewHistory.DAY;
                    List<String> ref = samples(javaLearning, row[0], row[1], at, previous, before, now);
                    List<String> actual = samples(shared, row[0], row[1], at, previous, before, now);
                    if (!ref.equals(actual)) throw new AssertionError("training samples " + age + " " + priorAge);
                    checked++;
                }
    }

    private static void scoring(LearningPolicy policy) {
        LearningPolicy.Scoring scores = policy.new Scoring();
        java.util.Random random = new java.util.Random(731);
        for (int i = 0; i < 4096; i++) {
            // Reuse a distribution, then change just one input or switch
            // between a missing word and a personally observed transition.
            double u = i % 3 == 0 ? 0 : .5;
            double b = i % 7 == 0 ? .25 : 0;
            double s = i % 11 == 0 ? .75 : 0;
            double wordTotal = i / 23 + 1, pairTotal = (i / 31) % 8 + 1, sceneTotal = (i / 17) % 13 + 1;
            LearningPolicy.Evidence p = scores.sample(u, wordTotal, b, pairTotal, s, sceneTotal);
            if (p.word != u || p.wordTotal != wordTotal || p.pair != b || p.pairTotal != pairTotal
                    || p.scene != s || p.sceneTotal != sceneTotal) throw new AssertionError("evidence");
            for (int t = 0; t < 6; t++) {
                double lm = t == 5 ? -1000 : -100 * random.nextDouble();
                double half = t == 1 ? 5 : 20;
                double word = t == 2 ? .01 : .15, pair = t == 3 ? .25 : .35, scene = t == 4 ? 0 : .1;
                boolean digit = (t & 1) != 0, tail = (i & 2) != 0;
                double expected = policy.gain(p, lm, half, word, pair, scene, 1, digit, tail);
                double actual = scores.score(p, lm, half, word, pair, scene, 1, digit, tail);
                if (Double.doubleToLongBits(expected) != Double.doubleToLongBits(actual))
                    throw new AssertionError("score " + i + "/" + t + " " + expected + " " + actual);
            }
            if (i % 19 == 0) scores.clear();
        }
        // Repeat identical queries, change a single distribution, then
        // return to the original one. Distinct language scores can differ
        // by only one bit, even when the personal probability is zero.
        for (int i = 0; i < 3; i++) {
            double total = i == 1 ? 17 : 18;
            LearningPolicy.Evidence p = scores.sample(0, total, 0, 0, 0, 0);
            for (double lm : new double[]{-11, Math.nextDown(-11.0), -11, -31.5, -7.1, -31.5}) {
                for (double weight : new double[]{.15, .15, .22, .22, .15}) {
                    double expected = policy.gain(p, lm, 20, weight, .35, .1, 1, false, false);
                    double actual = scores.score(p, lm, 20, weight, .35, .1, 1, false, false);
                    if (Double.doubleToLongBits(actual) != Double.doubleToLongBits(expected))
                        throw new AssertionError("cached score changed an exact input");
                }
            }
            if (i == 1) scores.clear();
        }
        for (long age : new long[]{0, 5, 6, 5, 1024}) {
            for (double count : new double[]{2, 2, 1, .25, 0, .25}) {
                for (double half : new double[]{2, 2, 5, 10}) {
                    double expected = age == 0 ? count : policy.decay(count, age, half);
                    if (scores.words.read(count, age, half) != expected) throw new AssertionError("decay");
                }
            }
        }
    }

    private static void liveEvidence() {
        UserModel model = new UserModel();
        LearningPolicy.Scoring scores = DecoderBackend.LEARNING.new Scoring();
        long now = 1000;
        model.halfLife = 100;
        model.learnWord("今天", "开会", "test.editor", now);
        LearningPolicy.Evidence p = model.evidence("今天", "开会", "test.editor", now + 100, scores);
        if (p.word != 1 || p.wordTotal != .5 || p.pair != 1 || p.pairTotal != .5
                || p.scene != 1 || p.sceneTotal != .5) throw new AssertionError("known transition");
        p = model.evidence("新词", "开会", "other.editor", now + 100, scores);
        if (p.pair != 0 || p.pairTotal != 0 || p.scene != 0 || p.sceneTotal != 0 || p.word != 1)
            throw new AssertionError("old scene");
        model.learnWord(null, "讨论", "", now);
        p = model.evidence(null, "开会", "", now + 100, scores);
        if (p.wordTotal != 1 || p.word != .5) throw new AssertionError("same second");
        model.unlearnWord(null, "讨论", "", now);
        model.halfLife = 50;
        p = model.evidence(null, "讨论", "", now + 100, scores);
        if (p.wordTotal != .25 || p.word != 0) throw new AssertionError("undo or half-life");
        // A direct transition can exist without a matching unigram.
        model.link("今天", "讨论", now, true);
        p = model.evidence("今天", "讨论", "test.editor", now + 100, scores);
        if (p.word != 0 || p.pair != .5 || p.pairTotal != .5 || p.scene != 0 || p.sceneTotal != .25)
            throw new AssertionError("pair without word");
        model.clear();
        p = model.evidence("今天", "开会", "test.editor", now + 100, scores);
        if (p.wordTotal != 0 || p.pairTotal != 0 || p.sceneTotal != 0)
            throw new AssertionError("cleared profile");
    }


    private void learning() {
        java.util.Random random = new java.util.Random(28);
        for (int i = 0; i < 5000; i++) {
            LearningPolicy.Evidence p = new LearningPolicy.Evidence(random.nextDouble(), random.nextInt(30),
                    i % 2 == 0 ? 0 : random.nextDouble(), random.nextInt(10),
                    random.nextDouble(), random.nextInt(22));
            double lm = -18 * random.nextDouble();
            boolean digit = (i & 2) != 0, tail = (i & 4) != 0;
            double a = javaLearning.gain(p, lm, 20, .15, .35, .1, 1., digit, tail);
            double b = DecoderBackend.LEARNING.gain(p, lm, 20, .15, .35, .1, 1., digit, tail);
            if (!(Math.abs(a-b) < 1.e-12)) throw new AssertionError("gain " + i);
            checked++;
        }
        long now = 500 * ReviewHistory.DAY;
        ReviewHistory.Row a = new ReviewHistory.Row("下午", "xia wu", now - 30 * ReviewHistory.DAY);
        ReviewHistory.Row b = new ReviewHistory.Row("今天开会", "jin tian/kai hui", now, true);
        ReviewHistory.Row c = new ReviewHistory.Row("开会讨论", "kai hui/tao lun", 0);
        ReviewHistory.Row d = new ReviewHistory.Row("会议结束", "hui yi/jie shu", now, true);
        ReviewHistory.Row old = new ReviewHistory.Row("撤销", "che xiao", now);
        Map<ReviewHistory.Row, ReviewHistory.Row> stale = new HashMap<>();
        stale.put(b, old);
        stale.put(a, d);
        stale.put(d, d);
        List<ReviewHistory.Row> grant = new java.util.ArrayList<>(Arrays.asList(a, b, d));
        ReviewHistory.Snapshot snapshotBeforeEdit = new ReviewHistory.Snapshot(grant, now, stale);
        grant.add(old);
        stale.put(b, a);
        if (!snapshotBeforeEdit.preceding.isEmpty() || snapshotBeforeEdit.selected.size() != 3)
            throw new AssertionError("unauthorized or mutable adjacency");
        checked++;
        for (int days : new int[]{0, 30, 60, 90, 210, 241}) {
            Map<ReviewHistory.Row, ReviewHistory.Row> edges = new HashMap<>();
            edges.put(b, a);
            edges.put(d, c); // A stale edge to a revoked row must contribute nothing.
            ReviewHistory.Snapshot snapshot = new ReviewHistory.Snapshot(Arrays.asList(a,b,c,d),
                    now + days * ReviewHistory.DAY, edges);
            PredictionModel ref = PredictionModel.train(snapshot, null, javaLearning);
            PredictionModel model = PredictionModel.train(snapshot, null, DecoderBackend.LEARNING);
            if (!terms(ref).equals(terms(model))) throw new AssertionError("trained terms " + days);
            for (String context : Arrays.asList("", "下午", "午", "今天", "天", "今天开", "会议", "开会讨论")) {
                Map<String, Double> expected = new HashMap<>(), actual = new HashMap<>();
                ref.hints(context,expected,true,true);
                model.hints(context,actual,true,true);
                if (!expected.equals(actual) || context.equals("开会讨论") && !actual.isEmpty())
                    throw new AssertionError("reviewed links " + days);
                checked++;
            }
        }
    }

    private void paths() {
        String[] pool = {"zhang","chang","hang","shi","shang","jin","yi","a","an","ou","er",
                "nve","lve","lv","nv","lu","nu","ci","fan","jian","shui","hua","xue","qiu"};
        java.util.Random random = new java.util.Random(1729);
        for (int trial = 0; trial < 30000; trial++) {
            boolean nine = random.nextBoolean();
            boolean tail = random.nextBoolean();
            boolean prefix = random.nextInt(3) == 0;
            boolean cuts = !prefix && random.nextBoolean();
            String[] parts = new String[1 + random.nextInt(8)];
            int from = prefix ? random.nextInt(parts.length) : 0;
            StringBuilder keys = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i] = pool[random.nextInt(pool.length)];
                if (i < from) continue;
                if (p.endsWith("ve") && random.nextBoolean()) p = p.replace('v', 'u');
                if (nine && random.nextBoolean()) p = KeyGeometry.toT9(p);
                int len = random.nextInt(4);
                keys.append(p, 0, len == 0 ? 1 : len == 1 ? Math.min(2,p.length()) : p.length());
                if (random.nextInt(4) == 0) keys.append(nine && random.nextBoolean() ? '1' : '\'');
            }
            if (random.nextInt(4) == 0) keys.setLength(1 + random.nextInt(keys.length()));
            String code = keys.toString();
            int[] a = cuts ? new int[parts.length] : null;
            int[] b = cuts ? new int[parts.length] : null;
            int expected = JavaSpelling.INSTANCE.path(code, parts, tail, nine, a, from, prefix);
            int actual = DecoderBackend.SPELLING.path(code, parts, tail, nine, b, from, prefix);
            if (expected != actual || expected >= 0 && !Arrays.equals(a,b))
                throw new AssertionError(code + " " + Arrays.toString(parts) + " " + from + " " + nine
                        + " " + prefix + " " + tail + " " + expected + " != " + actual);
            checked++;
        }
    }

    private void abbreviationBatches() {
        // Empty rows, nonmatches and fully spelled readings must keep their
        // slots across batches. Only omitted endings contribute a bonus.
        for (String code : new String[]{"sh", "shh", "zha'h", "luew", "jh", "zhangh", "zhanghang"}) {
            String[][] pool = { null, {"shi", "hui"}, {"shang","hai"}, {"zhang","hang"},
                    {"zha","hua"}, {"ji","hua"}, {"lve","wei"}, {"zhang"}, {""}, null };
            String[][] rows = new String[WordPack.MATCH_LIMIT * 2 + 5][];
            for (int i = 0; i < rows.length; i++) rows[i] = pool[i % pool.length];
            for (int n : new int[]{0, 1, 2, 9, 10, WordPack.MATCH_LIMIT, rows.length}) {
                char[] values = DecoderBackend.SPELLING.abbreviations(code, rows, n);
                if (values.length != n) throw new AssertionError("lost batch rows");
                for (int i = 0; i < n; i++) {
                    int count = rows[i] == null ? 0 : JavaSpelling.INSTANCE.path(code, rows[i], false, false, null, 0, false);
                    if (values[i] != Math.max(0, count)) throw new AssertionError("abbreviation " + i);
                    checked++;
                }
            }
        }
        // Competing spellings deliberately span several first-letter batches.
        // Only the second bucket has matches and the result hits its quota.
        List<WordPack.Term> terms = new java.util.ArrayList<>();
        for (int i = 0; i < 300; i++)
            terms.add(new WordPack.Term("甲" + (char)('一' + i), i < 100 ? "jia mi" : "jia hua", 500 - i));
        WordPack pack = new WordPack(1, "", terms);
        List<WordPack.Term> mixed = pack.mixedMatches("jhua");
        if (mixed.size() != WordPack.MATCH_LIMIT) throw new AssertionError("batch limit");
        for (int i = 0; i < mixed.size(); i++) {
            if (mixed.get(i) != terms.get(i + 100)) throw new AssertionError("mixed order " + i);
            checked++;
        }
    }

    private void concurrent() throws Exception {
        ExecutorService jobs = Executors.newFixedThreadPool(3);
        try {
            String[] parts = {"yi", "dao", "su", "zhu", "she"};
            Callable<Boolean> task = () -> {
                for (int i = 0; i < 256; i++) {
                    List<ExactWords.Hit> hits = rust.fieldInitials("942");
                    rust.contextualize(hits,"蛋白质核糖核酸聚合酶胰岛素受体抑制剂",true,true);
                    if (rust.lookup("lu'24",true).isEmpty()) return false;
                    boolean hide = (i & 1) == 0;
                    Set<String> blocked = hide ? Collections.singleton("注射") : Collections.emptySet();
                    for (ExactWords index : new ExactWords[]{java, rust}) {
                        boolean found = index.compounds("yidaosuzhushe", false, parts, "已到速注射", blocked)
                                .stream().anyMatch(hit -> hit.text.equals("胰岛素注射"));
                        if (hide == found) return false;
                    }
                }
                return true;
            };
            for (Future<Boolean> result : jobs.invokeAll(Arrays.asList(task,task,task)))
                if (!result.get()) throw new AssertionError("concurrent read");
        } finally {
            jobs.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        Path prediction = Paths.get(args[0]);
        DecoderParityTest test = new DecoderParityTest(prediction);
        test.embedded(prediction);
        test.rules();
        test.learning();
        scoring(test.javaLearning);
        scoring(DecoderBackend.LEARNING);
        liveEvidence();
        System.out.println("PASS 49332 score comparisons, 240 decay comparisons and profile edits");
        test.paths();
        test.abbreviationBatches();
        test.spelling(prediction);
        test.digits();
        test.replies();
        if (test.abbreviated < 1000) throw new AssertionError("Missing abbreviation fixtures");
        test.concurrent();
        System.out.println("PASS " + test.checked + " index comparisons, " + test.contextualized + " rankings, "
                + test.abbreviated + " initial decisions");
    }
}
