package com.shurufa.ime;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;

import static android.text.InputType.*;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;
import static com.shurufa.ime.PredictionTests.text;

final class DualPredictionTests {
    private static final int PY=KeyPredictor.PINYIN, EN=KeyPredictor.ENGLISH, T9=KeyPredictor.T9;

    private static void resources() throws Exception {
        byte[] index=Files.readAllBytes(Paths.get(System.getProperty("prediction"),"classics.bin"));
        for (int n : new int[]{0,1,9,100,index.length-1,index.length+1}) {
            try {
                Classics.read(new ByteArrayInputStream(Arrays.copyOf(index,n)),ChatPrior.EMPTY);
                throw new AssertionError("bad classic index accepted "+n);
            } catch (IOException ok) { check(true,"corrupt classical index"); }
        }
        byte[] sentence=Files.readAllBytes(Paths.get(System.getProperty("prediction"),"sentence.bin"));
        for (int count : new int[]{0,5,16,100,sentence.length-1,sentence.length+1,-1,-2}) {
            byte[] broken=Arrays.copyOf(sentence,count>=0 ? count : sentence.length);
            if (count<0) broken[count==-1 ? 0 : 4]=(byte)255;
            try {
                new SentencePrior(new ByteArrayInputStream(broken));
                throw new AssertionError("bad sentence index accepted "+count);
            } catch (IOException ok) { check(true,"corrupt sentence index"); }
        }
        SentencePrior prior=new SentencePrior(new ByteArrayInputStream(sentence));
        check(prior.advance(0,"你好!")==0 && prior.advance(0,"你好")!=0,"unknown resets sentence history");
        check(prior.score(prior.advance(0,"我喜"),"欢")>prior.score(0,"欢"),"context changes sentence prior");
        List<String> lex=Arrays.asList("你好","世界");
        String header="PreludeLinks1\t2\t1\n", line="0\t"+"你好".hashCode()+"\t1\t"+"世界".hashCode()+"\t8\n";
        for (String value : new String[]{"",header,header+line+line,header.replace("\t2","\t3")+line,
                header+line.replace("0\t","2\t"),header+line.replace("\t8\n","\t0\n"),
                header+line.replace("\t8\n","\t99999999999\n"),header+line.replace("0\t","-2\t")}) {
            try {
                PredictionModel.readLinks(new ByteArrayInputStream(value.getBytes(StandardCharsets.US_ASCII)),lex,2);
                throw new AssertionError("bad transition accepted");
            } catch (IOException ok) { check(true,"corrupt transition"); }
        }
        PredictionModel links=PredictionModel.readLinks(new ByteArrayInputStream((header+line)
                .getBytes(StandardCharsets.US_ASCII)),lex,2);
        HashMap<String,Double> scores=new HashMap<>();
        links.dialogue("大家你好",scores);
        check(scores.size()==1 && scores.containsKey("世界"), "last dictionary pair");
    }

    private static void typed(Engine e) {
        e.user.clear(); e.resetSession(""); e.privacy=e.t9=false;
        e.offerNext=e.offerEmpty=e.offerStarters=e.offerClassics=e.offerCompletions=true;
        e.preferChat=e.enhanceIncomplete=e.correction=true;
        e.alpha=.3;
        String[] equivalent={"你好","你好吗","你好呀","明","我","家","今天","今夜","你们","你 好呀","你好吗","龘"};
        for (String ctx : Arrays.asList("", "天气", String.join("",Collections.nCopies(25,"新年")))) {
            Neural.BoundaryScores ends=new Neural.BoundaryScores(equivalent.length,ctx.length());
            float[] scores=e.neural.scoreBatch(ctx,equivalent,ends);
            check(scores!=null && e.neural.lastError==null,"batched causal inference");
            for (int i=0; i<equivalent.length; ++i) {
                Neural.BoundaryScores separate=new Neural.BoundaryScores(1,ctx.length());
                float[] single=e.neural.scoreBatch(ctx,new String[]{equivalent[i]},separate);
                check(Math.abs(scores[i]-single[0])<.0005 && Math.abs(ends.last[i]-separate.last[0])<.0005
                        && Math.abs(ends.first[i]-separate.first[0])<.0005,"shared prefix score "+i);
            }
        }
        String sequence=String.join("",Collections.nCopies(10,"今天想和你一起出去吃饭"));
        for (int n : new int[]{31,32,46,47,48,63,64,95}) {
            String a=sequence.substring(0,n-1);
            String[] batch={a+"的",a+"龘",a+"的","", "你好"};
            Neural.BoundaryScores edges=new Neural.BoundaryScores(batch.length,0);
            float[] scores=e.neural.scoreBatch("",batch,edges);
            check(scores!=null && scores[0]==scores[2] && scores[3]==0 && edges.first[0]==edges.first[1],
                    "causal batch and same prefix "+n);
            check(Math.abs(scores[0]-scores[1])>.0001 && Math.abs(scores[0]-scores[1]-edges.last[0]+edges.last[1])<.001,
                    "suffix differentiates long candidates "+n);
            float expected=e.neural.scoreBatch("",new String[]{batch[0].substring(0,31)})[0];
            for (int start=31; start<n; start+=16) {
                int end=Math.min(n,start+16);
                expected+=e.neural.scoreBatch(batch[0].substring(end-31,start),
                        new String[]{batch[0].substring(start,end)})[0];
            }
            check(Math.abs(scores[0]-expected)<.002,"overlap counted once "+n);
        }
        e.t9=true;
        for (String mixed : Arrays.asList("jtwanshangyqchifanma","jintianwanshangyqchifanma")) {
            String code=Engine.toT9(mixed);
            List<Engine.Candidate> first=e.query(code,false);
            List<Engine.Candidate> later=e.rerankCopy(first);
            for (List<Engine.Candidate> row : Arrays.asList(first,later)) {
                check(row!=null && !row.isEmpty() && row.get(0).consumed==code.length()
                        && "今天晚上一起吃饭吗".equals(row.get(0).text),"mixed word in long nine-key input");
            }
            e.enhanceIncomplete=false;
            check(e.query(code).isEmpty(),"mixed fallback disabled");
            e.enhanceIncomplete=true;
        }
        e.t9=false;
        for (String[] pair : new String[][]{
                {"changshengbl","长生不老"},{"xiongzhongcj","胸中柴棘"},
                {"nihaom","你好吗"}, {"xiexien","谢谢你"}, {"zhongguor","中国人"}, {"jintianw","今天我"},
                {"woxihuann","我喜欢你"}, {"nihao'm","你好吗"}, {"nihao","你好"}, {"jintian","今天"},
                {"huashetz","画蛇添足"}, {"hstz","画蛇添足"}, {"cqmyg","床前明月光"},
                {"chuangqianmingyueg","床前明月光"}, {"yisdss","疑是地上霜"}}) {
            List<Engine.Candidate> first=e.query(pair[0],false), later=e.rerankCopy(first);
            Engine.Candidate full=e.query(pair[0]).get(0);
            check(later!=null && later.get(0).text.equals(full.text), "same direct and deferred "+pair[0]);
            check(full.text.equals(pair[1]) && full.consumed==pair[0].length() && !full.completion,
                    "final initial/regular "+pair[0]+" "+text(later));
            if (pair[0].equals("nihaom") || pair[0].equals("xiexien")) {
                for (List<Engine.Candidate> batch : Arrays.asList(first,later)) {
                    String part=pair[1].substring(0,2);
                    int where=text(batch).indexOf(part);
                    check(where>0 && batch.get(where).consumed==pair[0].length()-1, "partial preserves key "+part);
                }
            }
        }
        List<Engine.Candidate> retro=e.query("nihaosh");
        check(retro.get(0).consumed==7 && e.pinyinOf(retro.get(0)).contains("'sh"), "retroflex counts both keys");
        List<Engine.Candidate> doubled = e.rerankCopy(e.query("qianniann",false));
        for (String w : new String[]{"千年", "前年"}) {
            int slot = text(doubled).indexOf(w);
            check(slot>=0 && slot<5 && doubled.get(slot).corrected && doubled.get(slot).consumed==9,
                    "doubled final consonant and homophones "+w);
        }
        e.correction=false;
        check(e.query("jintiann").get(0).text.length()>=3, "disable accidental duplicate override");
        e.correction=true;
        e.t9=true;
        for(String[] pair:new String[][]{{"nh","你好"},{"nhao","你好"},{"nihaom","你好吗"},{"wsm","为什么"},
                {"shenm","什么"},{"woxihuann","我喜欢你"},{"xiexien","谢谢你"},{"nihao","你好"}}) {
            String code=Engine.toT9(pair[0]);
            List<Engine.Candidate> words=e.rerankCopy(e.query(code,false));
            int found=text(words).indexOf(pair[1]);
            check(found>=0 && found<5 && !words.get(found).completion && words.get(found).consumed==code.length(),
                    "T9 incomplete "+pair[0]+" "+text(words));
        }
        // Retain full words when the last two digits are also a retroflex onset.
        for (String[] pair : new String[][]{{"xiexien","谢谢你"}, {"zhende","真的"},
                {"woxiangsh","我想说"}, {"woxiangch","我想吃"}, {"jintiansh","今天是"},
                {"shousi","寿司"}, {"pingbi","屏蔽"}, {"fangqi","放弃"}}) {
            String digits=Engine.toT9(pair[0]);
            List<Engine.Candidate> first=e.query(digits,false);
            Engine.Candidate later=e.rerankCopy(first).get(0);
            check(pair[1].equals(later.text) && !later.completion && later.consumed==digits.length()
                    && later.text.equals(e.query(digits).get(0).text), "T9 onset collision "+digits+" "+later.text);
            if (pair[0].endsWith("ch") || pair[0].endsWith("sh"))
                check(later.finalInitial && later.omitted==1, "T9 retroflex counts as one omitted final");
        }
        List<Engine.Candidate> meal = e.query(Engine.toT9("woxiangch"),false);
        for (List<Engine.Candidate> list : Arrays.asList(meal, e.rerankCopy(meal))) {
            int other = text(list).indexOf("我相此邦");
            check(other>=5 && list.get(other).completion, "ambiguous T9 poetry stays selectable after direct choices");
        }
        check(!text(e.query("mi'426")).contains("你好"),"never reinterpret a locked T9 syllable");
        check(!text(e.query("wo'xiao'24")).contains("我想吃"),"retroflex never rewrites a locked prefix");
        String rawCode=Engine.toT9("nhao");
        List<Engine.Candidate> baseline=e.query(rawCode,false);
        double score=baseline.get(text(baseline).indexOf("你好")).score;
        e.ninePreference=1;
        List<Engine.Candidate> used=e.query(rawCode,false);
        check(used.get(text(used).indexOf("你好")).score>score,"personal T9 preference");
        e.ninePreference=0;
        for(String raw : new String[]{Engine.toT9("huashetianzu"),"hua'"+Engine.toT9("shetianzu")})
            check(text(e.query(raw)).contains("画蛇添足"), "T9 idiom or locked syllable "+raw);
        check(!text(e.query("hu'"+Engine.toT9("shetianzu"))).contains("画蛇添足"),
                "locked T9 syllable cannot match another syllable by prefix");
        e.t9=false;
        List<Engine.Candidate> c=e.query("huashe");
        int pos=text(c).indexOf("画蛇添足");
        check(pos>0 && pos<5 && c.get(pos).completion, "manual completion only");
        e.offerCompletions=false;
        check(!text(e.query("huashe")).contains("画蛇添足") && text(e.query("hstz")).contains("画蛇添足"),
                "completion switch keeps direct recall");
        e.offerCompletions=true;
        Engine.Candidate classic=e.query("cqmyg").get(0);
        check(classic.classic && e.current(classic), "classics origin");
        e.offerClassics=false;
        check(!e.current(classic), "stale result after disabling");
        for(Engine.Candidate item:e.query("cqmyg")) check(!item.classic, "no classical overlay");
        e.offerClassics=true;
        for (String[] pair : new String[][]{
                {"《登幽州台歌》","前不见古人"}, {"《春江花月夜》","春江潮水连海平"},
                {"床前明月光\n","疑是地上霜"}, {"疑是地上霜。\r\n","举头望明月"},
                {"《静夜思》","床前明月光"}, {"床前明月光","疑是地上霜"}, {"床前明月光，","疑是地上霜"},
                {"疑是地上霜。","举头望明月"}, {"画蛇","添足"}, {"白日依山尽，","黄河入海流"},
                {"学而时习之，","不亦说乎"}, {"千里之行，","始于足下"}}) {
            e.setContext(pair[0]);
            List<Engine.Candidate> choices=e.predictNext(12);
            check(text(choices).indexOf(pair[1])>=0 && text(choices).indexOf(pair[1])<3, "context "+pair[0]+text(choices));
        }
        e.setContext("我刚把空调打开了，你出门的时候记得顺手把");
        check(!text(e.predictNext(12)).contains("芙蓉朝玉京"), "avoid incidental mid-clause verse");
        e.setContext("床前");
        check(e.query("myg").get(0).text.equals("明月光"), "resume mid-line");
        e.offerNext=false;
        check(e.predictNext(12).isEmpty(), "next switch");
        e.offerNext=true;
        e.privacy=true;
        check(e.predictNext(12).isEmpty() && !e.query("myg").get(0).text.equals("明月光")
                && e.query("cqmyg").get(0).text.equals("床前明月光"), "private only direct code");
        e.privacy=false; e.resetSession("");
        check(e.query("jintian").get(0).text.equals("今天"), "ordinary full spelling protected");
    }

    private static void personalized(Engine e) {
        e.user.clear(); e.resetSession(""); e.reviewFirst=false;
        List<String> cold=text(e.predictNext(12));
        check(cold.get(0).equals("我") && cold.indexOf("你好")>0,"cold starters");
        long now=System.currentTimeMillis()/1000;
        e.setContext("大家");
        e.select("nihao",e.query("nihao").get(0));
        check(e.user.openingPreference("你好",now)==0,"mid-sentence not an opening");
        e.resetSession("");
        e.select("nihao",e.query("nihao").get(0));
        check(e.user.openingPreference("你好",now)==0 && e.user.followers(PredictionModel.START,now).contains("你好"),
                "one accepted opening does not displace defaults");
        e.unlearnLast("你好");
        check(e.user.followers(PredictionModel.START,now).isEmpty(),"undo opening");
        for(int n=0;n<5;n++) { e.resetSession(""); e.select("nihao",e.query("nihao").get(0)); }
        e.resetSession("");
        check(text(e.predictNext(12)).indexOf("你好")<cold.indexOf("你好"),"personal starter frequency");
        e.reviewFirst=true;
        check(text(e.predictNext(12)).equals(cold),"review-only mode ignores live counts");
        e.reviewFirst=false;
        e.user.forgetWord("你好"); e.resetSession("");
        check(text(e.predictNext(12)).equals(cold),"forget also clears opening bias");
        e.user.clear();
        // Frequent standalone characters must not dominate an unconfirmed
        // suffix on the more ambiguous nine-key layout.
        e.t9=true;
        for (int i=0;i<6;i++) e.user.learnWord(null,"你","",now);
        for (int i=0;i<2;i++) e.user.learnWord(null,"你好","",now);
        String code=Engine.toT9("nihaom");
        List<Engine.Candidate> early=e.query(code,false), ranked=e.rerankCopy(early);
        check(early.get(0).text.equals("你好吗") && ranked.get(0).text.equals("你好吗"),
                "disconnected single character count cannot override the phrase");
        for (int i=0;i<2;i++) {
            int choice=text(ranked).indexOf("你干嘛");
            check(choice>=0,"same nine-key spelling remains selectable");
            e.select(code,ranked.get(choice),true,choice>0);
            e.resetSession("");
            ranked=e.query(code);
        }
        check(ranked.get(0).text.equals("你干嘛"),"actual alternate phrase choice still wins");
        e.t9=false;
        e.user.clear(); e.reviewFirst=true;
    }

    private static void keys() throws Exception {
        check(Arrays.equals(KeyPredictor.tokens(PY,"ni","ha"),new long[]{1,1+3+13,4+8,1,4+7,4}), "tokens");
        check(Arrays.equals(KeyPredictor.tokens(T9,"23","89"),new long[]{3,30,31,3,36,37}), "nine tokens");
        long[] longPrefix=KeyPredictor.tokens(EN,"previous","abcdefghijklmnopqrstuvwxyz");
        check(longPrefix.length==24 && longPrefix[0]==EN && longPrefix[1]==7, "bounded latest keys");
        InputHabits h=new InputHabits();
        ArrayList<Runnable> queue=new ArrayList<>();
        KeyPredictor.State state=new KeyPredictor.State(queue::add);
        try (KeyPredictor model=new KeyPredictor(Files.readAllBytes(Paths.get(System.getProperty("models"),"keys.onnx")))) {
            for(int mode : new int[]{PY,T9,EN}) {
                String prefix=mode==T9?"64":mode==PY?"ni":"th";
                float[] distribution=model.next(mode,"",prefix);
                double total=0;
                for(float p:distribution) { check(p>0 && p<1,"finite key distribution"); total+=p; }
                check(Math.abs(total-1)<1e-5 && distribution.length==(mode==T9?8:26), "key normalization");
            }
            state.prepare(model,PY,"n",h,null);
            state.prepare(model,PY,"ni",h,null);
            state.prepare(model,PY,"ni",h,null);
            check(queue.size()==2,"do not enqueue unchanged prefix");
            queue.remove(0).run();
            check(state.current(PY,"n")==null && state.current(PY,"ni")==null,"stale prefix dropped");
            state.clear();
            state.prepare(model,PY,"ni",h,null);
            queue.remove(0).run();
            check(state.current(PY,"ni")==null,"editor generation boundary");
            queue.remove(0).run();
            check(state.current(PY,"ni")!=null && state.current(EN,"ni")==null,"exact layout");
            state.accepted(T9,"ni'hao",h);
            state.prepare(model,T9,"6",h,null);
            queue.remove(0).run();
            check(Arrays.equals(state.current(T9,"6"),model.next(T9,"64426","6")),"confirmed previous word");
            check(state.undoLast() && !state.undoLast(),"undo exactly once");
            state.prepare(model,PY,"n",h,null);
            state.prepare(model,0,"",null,null);
            queue.remove(0).run();
            check(state.current(PY,"n")==null,"private clears pending work");
        }
        Properties values=new Properties();
        h.keys.write(values);
        check(values.isEmpty(),"receipt restores all touched rows");
        for(int i=0;i<290;i++) h.keys.observe(PY,"nihao");
        KeyCounts.Receipt old=h.keys.observe(PY,"nihao");
        h.keys.observe(PY,"nihao");
        old.undo();
        float[] a=new float[26], b=new float[26]; Arrays.fill(a,1f/26); Arrays.fill(b,1f/26);
        h.keys.blend(PY,"n",a); h.keys.blend(EN,"n",b);
        check(a['i'-'a']>b['i'-'a'] && a['i'-'a']<.3f && b[0]==b[8],"layout-separated bounded adaptation");
        File f=new File(ime.getFilesDir(),"keys-roundtrip.txt");
        h.save(f);
        InputHabits copy=InputHabits.load(f);
        float[] after=new float[26]; Arrays.fill(after,1f/26);
        copy.keys.blend(PY,"n",after);
        check(Arrays.equals(after,a),"round-trip counts");
        h.keys.write(values);
        check(values.size()==1 && values.getProperty("key_counts_1").matches("[a-f0-9]{1404}")
                && !new String(Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8).contains("nihao"), "counts only");
        values.setProperty("key_counts_1", "oops");
        KeyCounts bad=new KeyCounts(); bad.read(values); values.clear(); bad.write(values);
        check(values.isEmpty(),"bad count row ignored");
    }

    private static void geometry() {
        for(String name : new String[]{"qwerty","english","t9","wubi"}) {
            KeyboardLayout layout=new KeyboardLayout(name);
            boolean t=name.equals("t9");
            float[] prior=new float[t?8:26];
            Arrays.fill(prior,.0001f); prior[t?1:'w'-'a']=.99f;
            for(Map.Entry<String,KeyboardLayout.Box> entry:layout.cells.entrySet()) {
                String id=entry.getKey(); KeyboardLayout.Box box=entry.getValue();
                check(layout.correctEdge(id,box.x+box.w/2,box.y+box.h/2,prior).equals(id), "protected center "+id);
            }
            KeyboardLayout.Box source=layout.cells.get(t?"T2":"q");
            String hit=t?"T2":"q";
            check(layout.correctEdge(hit,source.right()-1,source.y+50,prior).equals(t?"T3":"w"),"edge adapts "+name);
            check(layout.correctEdge("DEL",1079,t?5:295,prior).equals("DEL"),"function key never moves");
            if(!t) {
                check(layout.touchAt(0,150,true).equals("a") && layout.touchAt(1079,150,true).equals("l")
                        && layout.touchAt(0,150,false)==null, "only stock half gaps");
                KeyboardLayout.Box w=layout.cells.get("w");
                layout.cells.put("w",new KeyboardLayout.Box(w.x+1,w.y,w.w-1,w.h));
                check(layout.correctEdge("q",107,50,prior).equals("q"),"no correction across intentional gap");
            }
        }
    }

    private static Properties savedKeys() {
        Properties data=new Properties();
        InputHabits.load(ShurufaIME.habitsFile(ime)).keys.write(data);
        return data;
    }

    private static void service() throws Exception {
        ime.prefs.putLong("habit_clear_epoch",101).putBoolean("instant_learning",true)
                .putBoolean("habit_adapt",true).putBoolean("touch_prior",true).putString("mode","qwerty");
        normal(); type("nihaom"); settled();
        int ix=view.candidates.indexOf("你好");
        check(ix>0, "selectable stem "+view.candidates);
        ime.onCandidate(ix); settled();
        check(view.composing.endsWith("m") && ime.editor.fixed.isEmpty(),"partial choice preserves m "+view.composing);
        type("a"); settled();
        int ma=view.candidates.indexOf("吗");
        check(ma>=0,"remaining m can become 吗");
        ime.onCandidate(ma); settled();
        check(ime.editor.fixed.equals("你好吗"),"pending composition committed once");
        finish();
        check(savedKeys().containsKey("key_counts_1"),"accepted code counted");
        ime.prefs.putLong("habit_clear_epoch",102); settled();
        normal(); enter("nihao"); ime.onKey("DEL"); settled(); finish();
        check(savedKeys().isEmpty(),"immediate correction undoes key history");
        normal(); ime.editor.accepts=false; enter("nihao"); finish();
        check(savedKeys().isEmpty(),"editor rejection not counted");
        normal();
        CountDownLatch gate=pause();
        try { type("nihao"); ime.onKey("SPACE"); ime.prefs.putBoolean("touch_prior",false); }
        finally { gate.countDown(); }
        settled(); check(ime.keyPrior()==null,"disabled hit prediction");
        finish(); check(savedKeys().isEmpty(),"queued edit lost authorization");
        ime.prefs.putBoolean("touch_prior",true).putBoolean("instant_learning",false);
        normal(); enter("nihao"); finish();
        check(savedKeys().isEmpty(),"no personal transitions with review-only learning");
        ime.prefs.putBoolean("instant_learning",true);
        start(TYPE_CLASS_TEXT,PRIVATE); enter("nihao"); finish();
        check(savedKeys().isEmpty(),"private mode never learns");
        WubiTable wb=ShurufaIME.loadWubi(ime);
        check(wb.nextLetterPrior("")==null && wb.nextLetterPrior("wqvb")==null
                && wb.nextLetterPrior("?")==null, "no shape prior without a usable prefix");
        float[] distribution=wb.nextLetterPrior("wqv");
        double total=0;
        for(float v:distribution) total+=v;
        check(distribution.length==26 && Math.abs(total-1)<1e-5
                && distribution[1]>distribution[25],"Wubi code prior");
        ime.prefs.putString("mode","wubi");
        normal(); type("lk"); settled();
        check(first().equals("加") && view.candidates.get(1).equals("+"), "Wubi symbol next to word "+view.candidates);
        ime.prefs.putBoolean("symbol_cand",false); settled();
        check(!view.candidates.contains("+"),"Wubi scoped switch off");
        ime.prefs.putBoolean("symbol_cand",true); settled();
        ime.onCandidate(1); settled(); finish();
        check(ime.editor.fixed.equals("+") && savedKeys().isEmpty(),"Wubi literal avoids key learning");
        normal(); type("g"); settled();
        ime.editor.accepts=false;
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.isEmpty() && first().equals("一"), "a rejected Wubi commit stays editable");
        ime.editor.accepts=true;
        ime.onKey("SPACE"); settled();
        check(ime.editor.fixed.equals("一"), "Wubi retry once");
        ime.onKey("DEL"); settled(); finish();
        check(savedKeys().isEmpty(),"Wubi rejected and corrected entries are not learned");
        normal(); type("wqvb"); settled();
        if (ime.editor.fixed.isEmpty()) { ime.onKey("SPACE"); settled(); }
        check(ime.editor.fixed.equals("你好"), "Wubi full code");
        finish();
        check(savedKeys().size()==1 && savedKeys().containsKey("key_counts_4"),"separate Wubi counts");
        ime.prefs.putLong("habit_clear_epoch",103).putString("mode","qwerty").putBoolean("instant_learning",false);
        normal(); type("cqmyg"); settled();
        ime.onKey("SPACE"); ime.onKey("，"); settled();
        check(ime.editor.fixed.equals("床前明月光，") && first().equals("疑是地上霜"), "poem punctuation");
        ime.prefs.putBoolean("predict_classics",false); settled();
        check(!view.candidates.contains("疑是地上霜"), "disable poem suggestions immediately");
        ime.prefs.putBoolean("predict_classics",true); settled();
        check(first().equals("疑是地上霜"), "resume poem suggestions");
        ime.onCandidate(0); settled();
        check(ime.editor.fixed.equals("床前明月光，疑是地上霜"),"poem editor workflow");
        finish(); ShurufaIME.engine().user.clear();

        InputHabits h=new InputHabits();
        h.commit(InputHabits.KIND_FULL,0,false,2,false,false,true);
        h.keys.observe(KeyPredictor.ENGLISH,"hello");
        h.keys.observe(KeyPredictor.PINYIN,"nihao");
        h.clearLanguage(true);
        Properties counts=new Properties();
        h.keys.write(counts);
        check(h.events==1 && counts.size()==1 && counts.containsKey("key_counts_1"),"English reset preserves Chinese statistics");
        h.keys.observe(KeyPredictor.ENGLISH,"hello");
        h.clearLanguage(false);
        counts.clear(); h.keys.write(counts);
        check(h.events==0 && counts.size()==1 && counts.containsKey("key_counts_2"),"Chinese reset preserves English keyboard");
    }

    static void run() throws Exception {
        int before=checks;
        resources(); typed(ShurufaIME.engine()); personalized(ShurufaIME.engine()); keys(); geometry(); service();
        System.out.println("Dual prediction and classics "+(checks-before)+" assertions");
    }
}
