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

    private boolean dailyOnly, memory, spokenOnly, nineOnly;
    private Object[] retained;

    // Run separately from the timing trials. Keep the same engines alive before
    // and after collection, including JNI sessions whose last use was earlier.
    private void memory(Bundle result,String stage,Object... engines) {
        if (!memory) return;
        retained=engines;
        Runtime runtime=Runtime.getRuntime();
        long before=(runtime.totalMemory()-runtime.freeMemory())/1024;
        System.gc();
        System.runFinalization();
        System.gc();
        android.os.SystemClock.sleep(150);
        long live=(runtime.totalMemory()-runtime.freeMemory())/1024;
        long nativeHeap=android.os.Debug.getNativeHeapAllocatedSize()/1024;
        android.os.Debug.MemoryInfo info=new android.os.Debug.MemoryInfo();
        android.os.Debug.getMemoryInfo(info);
        result.putString("memory-kib-"+stage,before+" "+live+" "+nativeHeap+" "
                +info.getTotalPss()+" "+info.getTotalPrivateDirty());
    }

    // Also run against previews that predate the bundled asset codec.
    private static InputStream bundled(AssetManager assets, String name) throws IOException {
        InputStream raw = assets.open(name);
        try { return BundledData.open(raw); }
        catch (NoClassDefFoundError oldPreview) { return raw; }
    }

    private static void optional(AssetManager assets,Object engine,String name,String method) throws Exception {
        // A single instrumentation APK must be usable with the preceding preview as well.
        if (!Arrays.asList(assets.list("")).contains(name)) return;
        try (InputStream model=bundled(assets,name)) {
            engine.getClass().getDeclaredMethod(method,InputStream.class).invoke(engine,model);
        }
    }

    private void longCandidates(Engine e, Bundle result) {
        String[] left={
            "昨天你跟我说现在下班回家的路上有很多车，特别是晚上那条路上总是有点暗，过马路的时候一定要",
            "我本来以为今天不需要加班了，临时通知我们晚上还得再开一次会，估计到不了那么早，你能不能再",
            "我们明天还有好多事情要一起做，今天先不聊了，你要是准备明天一大早就出发，记得早点",
            "本来是打算自己坐公交车过去的，不过我刚看到你说车站就在你家附近，你能不能顺路开车送我去",
            "明天你从家里出发的时候给我打个电话，等你到了之后我再安排人去接你，到时候我们就在",
            "不好意思我刚从地铁里出来，刚才一直都没有信号，所以现在才看到你之前发过来的消息，真的非常",
            "我本来以为你今天下午要去参加公司的活动，所以没有提前订票，如果你明天有空的话我们可以一起",
            "今天早上的会议提前结束了，我想先把昨天没有做完的事情处理一下，麻烦你把之前的文件再"
        };
        String[] code={"zyaq","dwyh","huijiaxiuxi","huochezhan","dtzk","gxn","qkdyy","fgwyf"};
        long[] next=new long[120],first=new long[120],rerank=new long[120],total=new long[120];
        for (int i=-32;i<next.length;i++) {
            int j=(i+32)%left.length;
            e.setContext(left[j]);
            long start=System.nanoTime();
            List<Engine.Candidate> words=e.predictNext(12);
            long typed=System.nanoTime();
            List<Engine.Candidate> candidates=e.query(code[j],false);
            long middle=System.nanoTime();
            List<Engine.Candidate> last=e.rerankCopy(candidates);
            long end=System.nanoTime();
            if (words.isEmpty() || candidates.isEmpty() || last==null || last.isEmpty())
                throw new AssertionError("missing long candidate");
            if (i>=0) {
                next[i]=typed-start;
                first[i]=middle-typed;
                rerank[i]=end-middle;
                total[i]=end-typed;
                if (i<left.length) result.putString("typed-"+j,code[j]+" "+last.get(0).text);
            }
        }
        result.putString("p50-p95-zh-40plus",timing(next));
        result.putString("p50-p95-zh-typed-first",timing(first));
        result.putString("p50-p95-zh-typed-rerank",timing(rerank));
        result.putString("p50-p95-zh-typed-total",timing(total));
        compositions(e,left,result);
    }

    /** Separate latency for a long uncommitted string after a long message.
     * Measure the two passes independently, with next-word suggestions warm. */
    private void compositions(Engine e,String[] left,Bundle result) {
        String[] phrases={
            "zhu yi an quan dao le jia gei wo fa ge xiao xi",
            "deng wo yi hui wo ma shang jiu yao xia ban le",
            "hui jia xiu xi ming tian yi zao hai yao qi chuang",
            "huo che zhan wo men ke yi yi qi guo qu",
            "di tie zhan chu kou pang bian na jia ka fei dian jian mian ba",
            "gan xie ni zhe me wan hai zai che zhan deng wo",
            "qu kan dian ying ran hou yi qi chi wan fan",
            "fa gei wo yi fen wo xiang zai kan yi xia you mei you wen ti"
        };
        String[] pinyin=new String[phrases.length], initials=new String[phrases.length];
        for (int i=0;i<phrases.length;i++) {
            pinyin[i]=phrases[i].replace(" ","");
            StringBuilder first=new StringBuilder();
            for (String syllable:phrases[i].split(" ")) first.append(syllable.charAt(0));
            initials[i]=first.toString();
        }
        boolean original=e.t9;
        try {
            for (String group:new String[]{"full","t9","initial","cold-initial"}) {
                boolean cold=group.equals("cold-initial");
                e.t9=group.equals("t9");
                long[] first=new long[96],rerank=new long[96],total=new long[96];
                for (int i=-24;i<total.length;i++) {
                    int j=(i+24)%pinyin.length;
                    e.setContext(cold ? "" : left[j]);
                    if (!cold) e.predictNext(12);
                    String code=e.t9 ? Engine.toT9(pinyin[j]) : group.endsWith("initial") ? initials[j] : pinyin[j];
                    long start=System.nanoTime();
                    List<Engine.Candidate> candidates=e.query(code,false);
                    long middle=System.nanoTime();
                    List<Engine.Candidate> last=e.rerankCopy(candidates);
                    long end=System.nanoTime();
                    if (candidates.isEmpty() || last==null || last.isEmpty())
                        throw new AssertionError("empty composition");
                    if (i>=0) {
                        first[i]=middle-start;
                        rerank[i]=end-middle;
                        total[i]=end-start;
                    }
                }
                result.putString("p50-p95-zh-sentence-"+group+"-first",timing(first));
                result.putString("p50-p95-zh-sentence-"+group+"-rerank",timing(rerank));
                result.putString("p50-p95-zh-sentence-"+group+"-total",timing(total));
            }
        } finally {
            e.t9=original;
        }
    }

    private void daily(Engine e, AssetManager assets, Bundle result) throws Exception {
        String[] contexts={
            "明天下午开完会之后我再给你发个", "路上车很多，过马路的时候一定要注意",
            "今天晚上加班回来我想好好休息", "晚上的电影开场之前我们先去吃",
            "如果明天上午还是一直下雨的话我们就", "现在有点忙，等我到家之后再和你",
            "昨天晚上和同事一起去了附近的一家", "出了地铁以后你在路口等我一"
        };
        String[] english={
            "i am sorry but i will have to", "can you tell me how to get to the",
            "i was wondering if you would like to", "when you get home can you give me a",
            "i forgot to set my alarm for tomorrow", "thank you so much for taking the time to",
            "do you know what time the train will", "i would like to make a reservation for"
        };
        EnglishEngine en=new EnglishEngine();
        try (InputStream words=assets.open("en_words.tsv");InputStream pairs=assets.open("en_bigram.tsv")) {
            en.load(words,pairs);
        }
        optional(assets,en,"daily-en.bin","loadDaily");
        optional(assets,en,"spoken-en.tsv","loadChat");
        memory(result,"english",e,en);
        boolean trained=Arrays.asList(assets.list("")).contains("daily-zh.bin");
        result.putBoolean("daily",trained);
        try (KeyPredictor keys=new KeyPredictor(read(assets,"keys.onnx"))) {
            optional(assets,keys,"daily-initials.bin","loadInitials");
            memory(result,"keys",e,en,keys);
            long[] cn=new long[160], us=new long[160], stroke=new long[160], repeat=new long[160];
            for (int i=-40;i<cn.length;i++) {
                int j=(i+40)%contexts.length;
                e.setContext(contexts[j]);
                long start=System.nanoTime();
                List<Engine.Candidate> next=e.predictNext(12);
                long middle=System.nanoTime();
                String context=trained ? english[j] : english[j].substring(english[j].lastIndexOf(' ')+1);
                List<String> predicted=en.predict(context,10);
                long more=System.nanoTime();
                en.suggest("th",context,10);
                long finish=System.nanoTime();
                float[] prior=keys.next(1+(i+40)%3,"",(i+40)%3==2 ? "926" : "wan");
                long end=System.nanoTime();
                if (next.isEmpty() || predicted.isEmpty() || prior==null) throw new AssertionError("empty predictions");
                if (i>=0) {
                    cn[i]=middle-start; us[i]=more-middle; repeat[i]=finish-more; stroke[i]=end-finish;
                    if (i<contexts.length) result.putString("first-"+i,next.get(0).text+" "+predicted.get(0));
                }
            }
            result.putString("p50-p95-zh-long",timing(cn));
            result.putString("p50-p95-en-long",timing(us));
            result.putString("p50-p95-en-prefix",timing(repeat));
            result.putString("p50-p95-keys",timing(stroke));
            longCandidates(e,result);
            memory(result,"warm",e,en,keys);
            result.putLong("pss-kib",android.os.Debug.getPss());
            retained=null;
        }
    }

    private static void spoken(Engine engine,final AssetManager assets,Bundle result) throws Exception {
        java.lang.reflect.Field field=Engine.class.getDeclaredField("aligned");
        field.setAccessible(true);
        AlignedInitials network=(AlignedInitials)field.get(engine);
        String[] syllables={"wo","ma","shang","jiu","dao"};
        for (boolean nine:new boolean[]{false,true}) for (boolean tail:new boolean[]{false,true}) {
            AlignedInitials.Result r=network.spell("",syllables,nine,tail,java.util.Collections.<String>emptyList());
            if (r==null || r.text.length==0) throw new AssertionError("Extended phonetic encoder");
        }
        for (String[] p:new String[][]{{"yyds","永远的神"},{"xswl","笑死我了"},{"nue","虐"},{"lue","略"},
                {"qingxujiazhi","情绪价值"},{Engine.toT9("qingxujiazhi"),"情绪价值"}}) {
            engine.t9=Character.isDigit(p[0].charAt(0));
            engine.setContext("");
            List<Engine.Candidate> first=engine.query(p[0],false), ranked=engine.rerankCopy(first);
            boolean found=false;
            if (ranked!=null) for (int i=0;i<Math.min(ranked.size(),5);i++) {
                Engine.Candidate c=ranked.get(i);
                if (p[1].equals(c.text) && c.consumed==p[0].length() && !c.completion) found=true;
            }
            if (!found || engine.neural.lastError!=null) throw new AssertionError("device "+p[0]);
        }
        EnglishArchive source=new EnglishArchive(new EnglishArchive.Assets() {
            public InputStream open(String name) throws IOException { return assets.open(name); }
        });
        EnglishEngine en=source.open(true);
        try {
            if (!en.probe() || en.autoCorrect("afk",null)!=null || en.autoCorrect("omw",null)!=null
                    || !"the".equals(en.autoCorrect("teh",null))) throw new AssertionError("English chat");
        } finally { en.loadDaily(null); }
        if (Arrays.asList(assets.list("")).contains("dialogue-zh.bin")) {
            for (String[] p:new String[][]{{"wzaidtshang","我在地铁上"},{"hbl","夯爆了"},
                    {"ciyuan","词元"},{"wozaiditie","我在地铁上","我在地铁"},
                    {Engine.toT9("hd"),"好的"},{Engine.toT9("nan"),"男"},
                    {Engine.toT9("jintianwanshangchi"),"今天晚上吃什么","今天晚上吃"}}) {
                engine.resetSession("example.chat");
                engine.t9=Character.isDigit(p[0].charAt(0));
                List<Engine.Candidate> first=engine.query(p[0],false), ranked=engine.rerankCopy(first);
                if (ranked==null) ranked=first;
                boolean completion=p.length==3;
                if (ranked.isEmpty() || ranked.get(0).completion || completion && !p[2].equals(ranked.get(0).text))
                    throw new AssertionError("automatic choice "+p[0]);
                Engine.Candidate found=null;
                for (int i=0;i<Math.min(5,ranked.size());i++) {
                    Engine.Candidate c=ranked.get(i);
                    if (c.text.equals(p[1]) && c.consumed==p[0].length() && c.completion==completion) found=c;
                }
                if (found==null || !p[1].equals(engine.selectDeferred(p[0],found,false).commit))
                    throw new AssertionError("device tap "+p[0]);
            }
            engine.t9=false;
            engine.setContext("今天晚上");
            boolean found=false;
            for (Engine.Candidate c:engine.predictNext(5)) if ("吃什么".equals(c.text)) found=true;
            if (!found || engine.neural.lastError!=null) throw new AssertionError("device continuation");
            result.putString("dialogue","ok");
        }
        result.putString("spoken","ok");
    }

    // The same fixture runs against the previous APK. Examples exercise the
    // actual Android Runtime, including selection, without opening a user store.
    private void nine(Engine engine,AssetManager assets,Bundle result) throws Exception {
        boolean enabled=Arrays.asList(assets.list("")).contains("nine-initials.bin");
        engine.t9=true;
        engine.setContext("");
        for (String group:new String[]{"short","long"}) {
            String[] codes=group.equals("short")
                    ? new String[]{"wybzd","wmsjd","wzdl","zmyl","zdxxb","nmtykm","whzls","wdjl"}
                    : new String[]{"nsmshhl","wmyqqcfb","jtwscsm","jtwsyqcfb",
                            "dwyhwmsjyxbl","zyaqdljgwfgxx","mtwmyqqcf","wzldwdh"};
            long[] first=new long[96],total=new long[96];
            for (int i=-24;i<total.length;i++) {
                String code=Engine.toT9(codes[(i+24)%codes.length]);
                long t=System.nanoTime();
                List<Engine.Candidate> rows=engine.query(code,false);
                long m=System.nanoTime();
                engine.rerankCopy(rows);
                long end=System.nanoTime();
                if (engine.neural.lastError!=null) throw new AssertionError("nine-key runtime");
                if (i>=0) {
                    first[i]=m-t;
                    total[i]=end-t;
                }
            }
            result.putString("p50-p95-nine-"+group+"-first",timing(first));
            result.putString("p50-p95-nine-"+group+"-total",timing(total));
        }
        if (enabled) {
            for (String[] pair:new String[][]{{"nsmshhl","你什么时候回来"},{"wmyqqcfb","我们一起去吃饭吧"}}) {
                engine.resetSession("chat");
                String code=Engine.toT9(pair[0]);
                List<Engine.Candidate> rows=engine.query(code,false), ranked=engine.rerankCopy(rows);
                if (ranked!=null) rows=ranked;
                boolean found=false;
                for (int i=0;i<Math.min(5,rows.size());i++) {
                    Engine.Candidate c=rows.get(i);
                    if (!c.text.equals(pair[1]) || c.completion || c.consumed!=code.length()) continue;
                    Engine.SelectResult pick=engine.selectDeferred(code,c,false);
                    found=pair[1].equals(pick.commit) && pick.remaining.isEmpty();
                    break;
                }
                if (!found) throw new AssertionError("nine-key selection "+code);
            }
        }
        if (memory) {
            memory(result,"nine-warm",engine);
            if (enabled) {
                engine.getClass().getDeclaredMethod("loadNineInitials",InputStream.class)
                        .invoke(engine,new Object[]{null});
                memory(result,"nine-unloaded",engine);
            }
        }
        result.putString("nine",enabled ? "ok" : "baseline");
    }

    // Public test keystrokes supplied by benchmark/chat_device.py. Never
    // access a live editor or history, and send only timings back to adb.
    private String chatKeys;
    private void timedChat(Engine e, Bundle result) {
        String[] rows=chatKeys.split(",",-1);
        if (rows.length>200) throw new IllegalArgumentException("Too many test rows");
        boolean nine=!chatKeys.isEmpty() && Character.isDigit(chatKeys.charAt(0));
        for (String keys:rows) {
            if (!keys.matches(nine ? "[2-9]{10,14}" : "[a-z]{10,14}"))
                throw new IllegalArgumentException("Expected 10-14 initials per row");
        }
        java.util.zip.CRC32 crc=new java.util.zip.CRC32();
        crc.update(chatKeys.getBytes(StandardCharsets.US_ASCII));
        result.putLong("sample-crc",crc.getValue());
        long totalCpu=0;
        int all=0, measured=0, warmup=Math.min(36,rows.length);
        for (int i=-warmup;i<rows.length;i++) {
            String code=rows[i<0 ? i+warmup : i];
            e.cancelPending();
            e.resetSession("timing"+i);
            e.t9=nine;
            e.setContext("");
            StringBuilder ticks=new StringBuilder();
            long before=android.os.Process.getElapsedCpuTime();
            for (int end=1;end<=code.length();end++) {
                String prefix=code.substring(0,end);
                long start=System.nanoTime();
                List<Engine.Candidate> row=e.query(prefix,false);
                long first=System.nanoTime();
                e.rerankCopy(row);
                long done=System.nanoTime();
                if (e.neural.lastError!=null) throw new AssertionError("Prediction failure");
                if (i>=0 && end>=7) {
                    if (ticks.length()>0) ticks.append(',');
                    ticks.append((first-start)/1000L).append('/').append((done-start)/1000L);
                    measured++;
                }
            }
            if (i>=0) {
                totalCpu+=android.os.Process.getElapsedCpuTime()-before;
                all+=code.length();
                Bundle status=new Bundle();
                status.putString("microseconds",ticks.toString());
                sendStatus(1,status);
            }
        }
        result.putLong("total-cpu-ms",totalCpu);
        result.putInt("long-count",measured);
        result.putInt("all-count",all);
    }

    private void bench(Bundle result) throws Exception {
        AssetManager a = getTargetContext().getAssets();
        Engine e = new Engine();
        long t0 = System.nanoTime();
        List<String> bundled = Arrays.asList(a.list(""));
        try (InputStream lex = bundled(a, "lexicon.tsv"); InputStream grams = a.open("bigram.tsv");
             InputStream usage = bundled.contains("frequency-zh.bin") ? a.open("frequency-zh.bin") : null;
             InputStream common = bundled.contains("common.tsv") ? bundled(a, "common.tsv") : null) {
            // Load the same everyday-word floors as the IME and JVM replay.
            // Keep the test APK usable with older preview packages.
            if (common != null) {
                Engine.class.getDeclaredMethod("load", InputStream.class, InputStream.class,
                        InputStream.class, InputStream.class).invoke(e, lex, grams, usage, common);
            } else if (usage != null) {
                Engine.class.getDeclaredMethod("load", InputStream.class, InputStream.class,
                        InputStream.class).invoke(e, lex, grams, usage);
            } else e.load(lex, grams);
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
        optional(a,e,"rare.tsv","loadRare");
        long t2 = System.nanoTime();
        e.neural = new Neural(read(a, "model.onnx"), new String(read(a, "vocab.txt"), StandardCharsets.UTF_8));
        memory(result,"dictionary",e);
        optional(a,e,"daily-zh.bin","loadDaily");
        optional(a,e,"daily-zh-links.bin","loadDailyLinks");
        optional(a,e,"spoken.bin","loadSpoken");
        optional(a,e,"dialogue-zh.bin","loadDialogue");
        optional(a,e,"fields-zh.bin","loadFields");
        optional(a,e,"exact-zh.bin","loadExact");
        optional(a,e,"dialogue-next.bin","loadContinuations");
        optional(a,e,"chat-spellings.bin","loadChatSpellings");
        optional(a,e,"aligned-zh.bin","loadAligned");
        optional(a,e,"dialogue-split.onnx","loadSegments");
        if (nineOnly) memory(result,"before-nine",e);
        long beforeNine=System.nanoTime();
        optional(a,e,"nine-initials.bin","loadNineInitials");
        optional(a,e,"nine-order.bin","loadNineOrder");
        optional(a,e,"nine-short.bin","loadNineShort");
        optional(a,e,"nine-phrases.bin","loadNinePhrases");
        if (nineOnly) result.putLong("load-nine-ms",(System.nanoTime()-beforeNine)/1000000);
        memory(result,"chinese",e);
        long t3 = System.nanoTime();
        result.putString("load-ms", (t1-t0)/1000000 + " " + (t2-t1)/1000000 + " " + (t3-t2)/1000000);
        if (chatKeys!=null) {
            try { timedChat(e,result); }
            finally { e.loadDaily(null); e.neural.close(); }
            return;
        }
        if (nineOnly) {
            try { nine(e,a,result); }
            finally { e.loadDaily(null); e.neural.close(); }
            return;
        }
        if (spokenOnly) {
            try { spoken(e,a,result); }
            finally { e.loadDaily(null); e.neural.close(); }
            return;
        }
        if (dailyOnly) {
            daily(e,a,result);
            e.neural.close();
            return;
        }
        try (KeyPredictor keys = new KeyPredictor(read(a,"keys.onnx"))) {
            optional(a,keys,"daily-initials.bin","loadInitials");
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

    @Override public void onCreate(Bundle args) {
        chatKeys=args==null ? null : args.getString("chatKeys");
        nineOnly=args!=null && "true".equals(args.getString("nine"));
        spokenOnly=args!=null && "true".equals(args.getString("spoken"));
        memory=args!=null && "true".equals(args.getString("memory"));
        dailyOnly=memory || args!=null && "true".equals(args.getString("daily"));
        start();
    }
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
