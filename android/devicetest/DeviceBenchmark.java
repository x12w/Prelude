package com.shurufa.ime;

import android.app.Instrumentation;
import android.content.res.AssetManager;
import android.os.Bundle;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Separate test APK. It touches only target assets, a fresh engine and synthetic in-memory data. */
public final class DeviceBenchmark extends Instrumentation {
    private static final String[] CODES = {"nihao", "bei", "woxianghe", "shurufa", "jintian", "beijing",
        "zhineng", "wx", "mingtian", "rgzn", "zhongguo", "woxiangqubeijing"};
    private static final String[] CONTEXTS = {"", "我想", "今天下午", "这款", "我", "我在",
        "人工", "打开", "我们", "大模型", "我爱", ""};
    private static final String[] NEXT = {"人工", "我想喝", "明天", "天气", "大家好", "我想",
        "这个", "北京", "你在", "更新", "我们", "项目进度"};
    private static final String[] TASKS = {"basic", "rerank", "start", "next", "pack-middle", "pack-repeated"};

    private byte[] read(AssetManager a, String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        try (InputStream in = a.open(name)) {
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private byte[] syntheticPack() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 5000; i++)
            body.append('星').append((char)(0x4e00 + i)).append("\txing he\t").append(1 + i%100).append('\n');
        String digest = WordPack.sha256(body.toString().getBytes(StandardCharsets.UTF_8));
        return ("PreludeWords1\t3\t5000\t" + digest + "\n" + body).getBytes(StandardCharsets.UTF_8);
    }

    /** 同一输入交替先测开启或关闭，减少预热、缓存与执行顺序的影响。单位为毫秒。 */
    private static void incomplete(Engine e, Bundle result) {
        String[] codes = {"hj", "sj", "sji", "wshm", "nhao", "zhgr", "woxh", "zgr", "xuex", "n'ha", "qtia", "xg",
                "zsh", "wsh", "hh", "njh", "niha", "wansha", "mingtia", "zaosha", "nihoa", "zaijain", "shennme", "qinglv"};
        String[] before = {"我想", "程序", "打开", "", "大家", "我是", "所以", "我是", "好好", "", "和世界上", "",
                "", "", "", "", "", "", "", "", "", "", "", ""};
        long[][] first = new long[2][120], total = new long[2][120];
        for (int trial = -24; trial < 120; trial++) {
            int i = (trial + 24) % codes.length;
            for (int step = 0; step < 2; step++) {
                int mode = step ^ (((trial + 24) / codes.length) & 1);
                e.enhanceIncomplete = mode == 1;
                e.setContext(before[i]);
                long start = System.nanoTime();
                List<Engine.Candidate> raw = e.query(codes[i], false);
                long middle = System.nanoTime();
                List<Engine.Candidate> reranked = e.rerankCopy(raw);
                long end = System.nanoTime();
                if (reranked == null || reranked.isEmpty() || e.neural.lastError != null)
                    throw new AssertionError("incomplete " + codes[i]);
                if (trial >= 0) {
                    first[mode][trial] = middle - start;
                    total[mode][trial] = end - start;
                }
                if (trial == 0) result.putString("hj-" + mode, reranked.get(0).text);
            }
        }
        e.enhanceIncomplete = true;
        for (int m = 0; m < 2; m++) {
            Arrays.sort(first[m]);
            Arrays.sort(total[m]);
            result.putString("incomplete-first-total-p50-p95-" + m,
                    String.format(Locale.ROOT, "%.3f %.3f %.3f %.3f",
                            first[m][59]/1e6, first[m][113]/1e6, total[m][59]/1e6, total[m][113]/1e6));
        }
    }

    private static String timing(long[] nanos) {
        Arrays.sort(nanos);
        return String.format(Locale.ROOT, "%.3f %.3f", nanos[nanos.length / 2 - 1]/1e6,
                nanos[nanos.length * 95 / 100 - 1]/1e6);
    }

    private static void extended(Engine e, KeyPredictor keys, Bundle result) {
        String[] codes = {"nihaom", "zhongguor", "woxihuann", "xiexien", "nihaosh", "jintianw",
                "huashetz", "hstz", "cqmyg", "chuangqianmingyueguang", "myg", "yisdss"};
        long[] keyTime = new long[360], raw = new long[120], total = new long[120];
        for (int i=-24; i<keyTime.length; i++) {
            int mode = 1+(i+24)%3;
            String prefix = mode==1 ? "woxihua" : mode==2 ? "morn" : "964454";
            long now = System.nanoTime();
            float[] values = keys.next(mode, mode==3 ? "64426" : "hello", prefix);
            if (i>=0) keyTime[i]=System.nanoTime()-now;
            if (values==null || values.length!=(mode==3 ? 8 : 26)) throw new AssertionError("key model");
        }
        result.putString("p50-p95-keys",timing(keyTime));
        for (int round=0; round<3; round++) {
            e.t9 = round==2;
            for (int i=-24; i<raw.length; i++) {
                int j=e.t9 ? (i+24)%codes.length : round*6+(i+24)%6;
                String input=e.t9 ? Engine.toT9(codes[j]) : codes[j];
                e.setContext(j==10 ? "床前" : j==11 ? "床前明月光，" : "");
                long now = System.nanoTime();
                List<Engine.Candidate> first = e.query(input,false);
                long next = System.nanoTime();
                List<Engine.Candidate> last = e.rerankCopy(first);
                if (i>=0) {
                    raw[i]=next-now;
                    total[i]=System.nanoTime()-now;
                }
                if (last==null || last.isEmpty() || e.neural.lastError!=null)
                    throw new AssertionError(codes[j]);
                if (i>=0 && i<(e.t9 ? codes.length : 6)) {
                    String winner = last.get(0).text;
                    result.putString("first-"+input,winner);
                    if (j==0 && !"你好吗".equals(winner) || j==7 && !"画蛇添足".equals(winner)
                            || j==8 && !"床前明月光".equals(winner))
                        throw new AssertionError(input+" -> "+winner);
                }
            }
            String name = round==0 ? "last-initial" : round==1 ? "classic" : "t9";
            result.putString(name+"-first-total",timing(raw)+" "+timing(total));
        }
        e.t9=false;
    }

    private static void sentences(Engine engine, Bundle result) {
        String[] sentences={"jintianwanshangyiqichifanma","woxiangmingtianquchaoshi",
                "mingtianzaoshangwoyaoshangban","woxiangzhidaozhegeshiqingshizenmehuishi",
                "jtwanshangyqchifanma","womenmingtianqunayigecanting",
                "wodepengyoumenshuotamenyidinghuilaide","mashangjiuyaodaolezaidengyixia",
                "jintiantianqihenhaoshihechuquwan","buyaowangjilemingtianzaoshangbadianjian"};
        int count=60;
        long[] raw=new long[count], total=new long[count];
        for (int round=0;round<2;round++) {
            engine.t9=round==1;
            for (int i=-10;i<count;i++) {
                String code=sentences[(i+10)%sentences.length];
                if (engine.t9) code=Engine.toT9(code);
                engine.setContext("");
                long at=System.nanoTime();
                List<Engine.Candidate> initial=engine.query(code,false);
                long middle=System.nanoTime();
                List<Engine.Candidate> finalList=engine.rerankCopy(initial);
                long end=System.nanoTime();
                if (i>=0) { raw[i]=middle-at; total[i]=end-at; }
                if (initial.isEmpty() || finalList==null || finalList.isEmpty() || engine.neural.lastError!=null)
                    throw new AssertionError("long query "+code);
            }
            result.putString("sentence-"+(engine.t9 ? "nine" : "full")+"-first-total",timing(raw)+" "+timing(total));
        }
        engine.t9=false;
    }

    private void bench(Bundle result) throws Exception {
        AssetManager a = getTargetContext().getAssets();
        Engine e = new Engine();
        long t0 = System.nanoTime();
        try (InputStream lex = a.open("lexicon.tsv"); InputStream grams = a.open("bigram.tsv")) {
            e.load(lex, grams);
        }
        long t1 = System.nanoTime();
        try (InputStream context = a.open("context.tsv"); InputStream words = a.open("words.tsv");
             InputStream rules = a.open("spellings.tsv"); InputStream partial = a.open("incomplete.tsv")) {
            e.loadPrediction(context, words);
            e.loadSpellings(rules);
            e.incompleteRanker = IncompleteRanker.read(partial, false);
            try (InputStream chat = a.open("chat.tsv")) { e.loadChat(chat); }
            try (InputStream pairs = a.open("chat-links.tsv")) { e.loadLinks(pairs); }
            try (InputStream prior = a.open("sentence.bin")) { e.loadSentencePrior(prior); }
            try (InputStream text = a.open("classics.bin")) { e.loadClassics(text); }
            try (InputStream shapes = a.open("shapes.tsv")) { ShapeIndex.load(shapes); }
        }
        long t2 = System.nanoTime();
        e.neural = new Neural(read(a, "model.onnx"), new String(read(a, "vocab.txt"), StandardCharsets.UTF_8));
        long t3 = System.nanoTime();
        result.putString("load-ms", (t1-t0)/1000000 + " " + (t2-t1)/1000000 + " " + (t3-t2)/1000000);
        try (KeyPredictor keys = new KeyPredictor(read(a,"keys.onnx"))) {
            result.putLong("load-keys-ms",(System.nanoTime()-t3)/1000000);
            extended(e, keys, result);
        }
        sentences(e, result);
        incomplete(e, result);
        for (int mode = 0; mode < TASKS.length; ++mode) {
            if (mode == 4) {
                byte[] pack = syntheticPack();
                long start = System.nanoTime();
                e.install(WordPack.parse(pack));
                result.putLong("pack-5000-ms", (System.nanoTime() - start)/1000000);
            }
            long[] elapsed = new long[120];
            for (int j = -24; j < elapsed.length; ++j) {
                int i = (j+24) % CODES.length;
                e.setContext(mode >= 4 ? "星" : mode == 3 ? NEXT[i] : mode == 2 ? "" : CONTEXTS[i]);
                long start = System.nanoTime();
                List<Engine.Candidate> list;
                if (mode < 2) list = e.query(CODES[i], mode == 1);
                else if (mode < 4) list = e.predictNext(12);
                else list = e.query(mode == 4 ? "woyongxinghe" : "xinghexinghexinghe", false);
                long delta = System.nanoTime() - start;
                if (list.isEmpty() || e.neural.lastError != null) throw new AssertionError(TASKS[mode]);
                if (j >= 0) elapsed[j] = delta;
            }
            Arrays.sort(elapsed);
            result.putString("p50-p95-" + TASKS[mode],
                    String.format(Locale.ROOT, "%.3f %.3f", elapsed[59]/1e6, elapsed[113]/1e6));
        }
        List<ReviewHistory.Row> approved = new ArrayList<>();
        for (int i = 0; i < 512; ++i) {
            String w = "星河" + (char)(0x4e00 + i) + "云";
            approved.add(new ReviewHistory.Row(w, "xing he/gong yun", 10000));
        }
        ReviewHistory.Snapshot data = new ReviewHistory.Snapshot(approved, 10000 + 7*ReviewHistory.DAY);
        long start = System.nanoTime();
        PredictionModel model = PredictionModel.train(data, e);
        result.putLong("recalculate-512-ms", (System.nanoTime() - start)/1000000);
        if (model.terms.terms.isEmpty()) throw new AssertionError("No personal terms");
    }

    @Override public void onCreate(Bundle args) { start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            bench(result);
            finish(-1, result);
        } catch (Throwable e) {
            result.putString("failure", e.toString());
            finish(0, result);
        }
    }
}
