package com.shurufa.ime;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static com.shurufa.ime.PredictionProbe.check;

/** Consent, persistence, deletion, update format, scoring and personalization tests.
 * All examples are artificial, all files are under run.sh's temporary directory. */
final class PredictionTests {
    static final long DAY = ReviewHistory.DAY, NOW = 1700000000000L;
    static List<String> text(List<Engine.Candidate> list) {
        List<String> s = new ArrayList<>();
        for (Engine.Candidate c : list) s.add(c.text);
        return s;
    }
    static String next(Engine e, String context) {
        e.setContext(context);
        List<Engine.Candidate> list = e.predictNext(12);
        return list.isEmpty() ? "" : list.get(0).text;
    }
    static Engine.Candidate typed(Engine e, String py) {
        List<Engine.Candidate> list = e.query(py);
        check(!list.isEmpty(), "missing typed results " + py);
        return list.get(0);
    }
    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static byte[] pack(String body) {
        return bytes("PreludeWords1\t3\t"+body.split("\n").length+"\t"+WordPack.sha256(bytes(body))+"\n"+body);
    }
    interface Operation { void run() throws IOException; }
    static void reject(String label, Operation op) {
        boolean rejected=false;
        try { op.run(); } catch (IOException expected) { rejected=true; }
        check(rejected,label);
    }
    static void resources(Path p) throws Exception {
        String[] blocked = Files.readAllLines(p.resolve("exclusions.txt")).get(0).split("\\|");
        for (String term : blocked) check(!ReviewHistory.eligible(term + "内容"), "exclusion parity " + term);
        String[] list = Files.readAllLines(p.resolve("syllables.txt")).get(0).split(" ");
        check(Arrays.equals(list, LearningRules.SYLLABLES.split(" ")),
                "offline builder and Java use identical syllables");
        for (String syllable : list)
            check(SpellingMatcher.validReading("字", syllable), "valid dictionary syllable " + syllable);
    }

    static void collisionTest(Engine e) throws Exception {
        StringBuilder body = new StringBuilder();
        for(int i=0; i<WordPack.MAX_TERMS-1; i++)
            body.append("星").append((char)(0x4e00+i)).append("\txing he\t").append(1+i%99).append('\n');
        body.append("星河岸\txing he an\t1\n");
        WordPack pack=WordPack.parse(pack(body.toString()));
        check(pack.terms.size()==WordPack.MAX_TERMS,"maximum pack accepted");
        check(pack.matches("xinghe").size()==WordPack.MATCH_LIMIT && pack.matches("xinghe").get(0).weight==99,
                "bounded homophones retain high weights");
        check(pack.matches("xinghean").size()==1,"rare longer spelling is still reachable");
        check(pack.completions("xing").size()==WordPack.MATCH_LIMIT,"bounded completions");
        check(pack.after("星").size()==WordPack.MATCH_LIMIT,"bounded continuations");
        WordPack phrases=WordPack.parse(pack("动漫周边\tdong man zhou bian\t60\n动作\tdong zuo\t60\n"));
        Map<String,Double> hints=new HashMap<>();
        PredictionModel.addEndings(phrases,"我有什么活动",hints,false);
        check(hints.containsKey("作") && !hints.containsKey("漫周边"),"weak public prefix");
        PredictionModel.addEndings(phrases,"我想买动漫",hints,false);
        check(hints.containsKey("周边"),"long public prefix");
        PredictionModel.addEndings(phrases,"我想买动",hints,true);
        check(hints.containsKey("漫周边"),"explicit local pack");
        hints.clear();
        PredictionModel.addEndings(phrases.markOfficial(),"我有什么活动",hints,true);
        check(!hints.containsKey("漫周边"),"official update also requires two characters");
        e.install(pack); e.setContext("");
        for (String key : new String[]{"xinghe","xing'he","woyongxinghe","xinghexinghexinghe"}) {
            List<Engine.Candidate> c = e.query(key,false);
            check(!c.isEmpty() && c.size()<=e.maxCandidates+Engine.MAX_EXACT_TAIL, "bounded candidate set (scored list + exact-pinyin tail)");
        }
        reject("over 5000",()->WordPack.parse(pack(body.toString()+"越界\tyue jie\t10\n")));
        e.install(WordPack.EMPTY);
    }

    static void packs(Engine e, Path p) throws Exception {
        WordPack v1=WordPack.parse(Files.readAllBytes(p.resolve("examples/v1.tsv")));
        WordPack v2=WordPack.parse(Files.readAllBytes(p.resolve("examples/v2.tsv")));
        check(v2.replaces(v1) && !v1.replaces(v1), "monotonic pack version");
        reject("downgrade",()->v1.replaces(v2));
        reject("same version conflict",()->new WordPack(2,"changed",v2.terms).replaces(v2));
        reject("incomplete",()->WordPack.parse(bytes("PreludeWords1")));
        reject("corrupt UTF-8",()->WordPack.parse(new byte[]{(byte)0xff}));
        reject("too large",()->WordPack.readBytes(new ByteArrayInputStream(new byte[WordPack.MAX_BYTES+1])));
        reject("missing stream",()->WordPack.readBytes(null));
        for (String body : new String[]{"单\tdan\t1\n", "重复\tchong fu\t1\n重复\tzhong fu\t1\n",
                "你好\tni hao\t101\n","你好\tni hao\t0\n","你好\tni hiaa\t10\n",
                "你好\tni\t1\n","hello\tni hao\t9\n","你好\tni hao\t4", "你好\tni hao\t4\t1\n"}) {
            reject("invalid term body",()->WordPack.parse(pack(body)));
        }
        byte[] valid=Files.readAllBytes(p.resolve("examples/v2.tsv"));
        valid[valid.length-2]='1';
        reject("checksum",()->WordPack.parse(valid));
        e.setContext("");
        String code="woxiangquxinghegongfang";
        List<String> withoutPack=text(e.query(code));
        e.install(v1);
        for (String form : new String[]{"xinghegongfang","xhgf","xinghgf","xinghegf","xing'he'gong'fang"}) {
            Engine.Candidate first=typed(e,form);
            check(first.text.equals("星河工坊") && first.consumed==form.length(),"extension " + form+" "+first.text);
            check(e.pinyinOf(first).equals("xing'he'gong'fang"), "preview reading");
        }
        check(text(e.query("xinghe")).subList(0,5).contains("星河工坊"),"extension prefix");
        e.setContext("明天早上的安排已经确定了我们先一起去");
        List<Engine.Candidate> pending=e.query("xhgf",false);
        for (List<Engine.Candidate> row:Arrays.asList(pending,e.rerankCopy(pending),e.query("xhgf"))) {
            Engine.Candidate c=row.get(0);
            check("星河工坊".equals(c.text) && !c.completion && c.consumed==4,
                    "long context preserves an installed abbreviation "+c.text);
        }
        check(next(e,"星河").equals("工坊"),"extension next");
        e.setContext("");
        e.t9=true;
        for (String input : new String[]{Engine.toT9("xinghegongfang"),"xing'"+Engine.toT9("hegongfang")}) {
            Engine.Candidate c=typed(e,input);
            check(c.text.equals("星河工坊"), "T9 extension "+input+" "+c.text);
        }
        e.t9=false;
        Engine.Candidate stale=typed(e,"xhgf");
        e.install(v2);
        check(!e.current(stale),"active keyboard pack invalidation");
        check(typed(e,"jiansuozengqiangshengcheng").text.equals("检索增强生成"), "new term after upgrade");
        Engine.Candidate combined=typed(e,code);
        check(combined.text.equals("我想去星河工坊") && e.wordsOf(combined).contains("星河工坊"), "sentence with overlay");
        check(e.select(code,combined).commit.equals(combined.text), "combined commit text");
        check(e.user.records().get(0).reading.endsWith("/xing he gong fang"),"persist real segmentation");
        e.privacy=true;
        check(!text(e.query("xhgf")).contains("星河工坊") && next(e,"星河").isEmpty(), "private overlay disabled");
        e.privacy=false; e.install(WordPack.EMPTY); e.setContext("");
        check(!text(e.query("xhgf")).contains("星河工坊"), "removed extension left a cache entry");
        // The character model can independently compose 星河 + 工坊. Verify the
        // original rankings and actual segment boundaries, not just surface text.
        check(text(e.query(code)).equals(withoutPack), "removed pack restores the original candidate list");
        check(!e.wordsOf(typed(e,code)).contains("星河工坊"), "removed extension is not a word edge");
        e.user.clear();
    }

    static void review(Engine e, File dir) throws Exception {
        File file=new File(dir,"reviewed.tsv");
        UserModel u=e.user;
        for (String invalid : new String[]{"", "一", "姓名张三", "验证码", "海淀区地址", "电话号码", "密码管理器", "一二三四",
                "哈哈哈哈", "https://local", "你好😀", "邮箱地址", "拼音123", "个人\t电话", "你好\n朋友",
                "今天计划先去跑步然后再去喝一杯咖啡散步"}) check(!ReviewHistory.eligible(invalid),"filter " + invalid);
        check(!ReviewHistory.due(0,0,NOW) && !ReviewHistory.due(NOW,2,NOW+9*DAY), "disabled schedule");
        for (int interval : new int[]{1,7,30}) {
            check(!ReviewHistory.due(NOW,interval,NOW+interval*DAY-1),"not due");
            check(ReviewHistory.due(NOW,interval,NOW+interval*DAY),"due");
            check(ReviewHistory.due(NOW+DAY,interval,NOW),"clock correction");
        }
        u.clear(); e.resetSession("synthetic");
        u.learnSentence("星河工坊","xing he/gong fang");
        ReviewHistory.Row star=u.records().get(0);
        u.learnSentence("密码提示"); u.learnSentence("普通文字");
        check(!u.updateReviewed(file,Arrays.asList(star,u.records().get(1)),true,0,NOW),"mixed invalid selection");
        check(u.reviewed().selected.isEmpty() && !text(e.query("xhgf")).contains(star.text), "pending stays out of index");
        reject("save failure",()->u.updateReviewed(new File(dir,"missing/a.tsv"),Collections.singleton(star),true,0,NOW));
        check(u.reviewed().selected.isEmpty() && u.records().contains(star), "failed write did not publish");
        check(u.updateReviewed(file,Collections.singleton(star),true,0,NOW),"stable row identity");
        check(u.reviewed().selected.size()==1 && u.reviewed().selected.get(0).text.equals(star.text),"only selected");
        check(!u.updateReviewed(file,Collections.singleton(star),true,0,NOW),"stale row cannot repeat");
        check(typed(e,"xhgf").text.equals(star.text) && next(e,"星河").equals("工坊"),"learned typed and next");
        check(next(e,"").equals("星河"),"reviewed starter");
        e.privacy=true;
        check(next(e,"").isEmpty() && !text(e.query("xhgf")).contains(star.text),"no private suggestions");
        e.privacy=false;
        check(!u.updateReviewed(file,null,false,7,NOW+6*DAY),"not yet due");
        int before=PredictionModel.train(u.reviewed(),e).terms.matches("xhgf").get(0).weight;
        check(u.updateReviewed(file,null,false,7,NOW+30*DAY),"scheduled refresh");
        int after=PredictionModel.train(u.reviewed(),e).terms.matches("xhgf").get(0).weight;
        check(before==after*2,"30-day half-life");
        check(!u.updateReviewed(file,null,false,7,NOW+30*DAY),"no duplicate maintenance");
        check(u.updateReviewed(file,null,false,0,NOW+30*DAY),"manual reweight");
        check(PredictionModel.train(u.reviewed(),e).terms.matches("xhgf").get(0).weight==after,"rebuild did not double count");
        u.clear(); u.load(file); u.load(file);
        check(u.reviewed().selected.size()==1 && typed(e,"xhgf").text.equals(star.text),"reload idempotent");
        check(u.updateReviewed(file,u.reviewed().selected,false,0,NOW+30*DAY),"revoke");
        u.load(file); e.setContext("");
        check(u.reviewed().selected.isEmpty() && !text(e.query("xhgf")).contains(star.text),"persisted revocation");
        ReviewHistory.Row changed=u.records().get(0);
        u.editRecord(changed,"更新记录");
        check(!u.updateReviewed(file,Collections.singleton(changed),true,0,NOW),"edited row invalidates review dialog");
        u.updateReviewed(file,Collections.singleton(u.records().get(0)),true,0,NOW);
        u.editRecord(u.reviewed().selected.get(0),"改过记录");
        check(u.reviewed().selected.isEmpty(),"edit revokes grant");
        u.updateReviewed(file,Collections.singleton(u.records().get(0)),true,0,NOW);
        u.editRecord(u.reviewed().selected.get(0),null);
        check(u.reviewed().selected.isEmpty(),"delete revokes grant");
        u.clearHistory(); u.learnSentence("星河工坊");
        u.updateReviewed(file,u.records(),true,0,NOW); u.forgetWord("工坊");
        check(u.reviewed().selected.isEmpty(),"forget revokes dependent grant");
        Files.write(file.toPath(),bytes("H\t旧版记录\nH\t旧版历史\n"));
        u.load(file);
        check(u.records().size()==2 && u.reviewed().selected.isEmpty(),"legacy consent defaults to off");
        u.editHistory(0,"合成\n记录\t内容\\a"); u.save(file); u.clear(); u.load(file);
        check(u.records().get(0).text.equals("合成\n记录\t内容\\a") && u.records().size()==2,"round trip controls");
        u.clear();
        for(int i=0;i<=ReviewHistory.MAX_SELECTED;++i) u.learnSentence("星河试验");
        check(!u.updateReviewed(file,u.records(),true,0,NOW) && u.reviewed().selected.isEmpty(),"authorization limit");
        u.clear(); u.maxHistory=2; u.learnSentence("合成历史"); u.updateReviewed(file,u.records(),true,0,NOW);
        u.learnSentence("另一条"); u.learnSentence("最新一条");
        check(u.reviewed().selected.isEmpty() && u.records().size()==2,"eviction also retracts");
        u.maxHistory=20000; u.clear();
        u.learnSentence("同名记录","tong ming/ji lu");
        u.learnSentence("同名记录","tong ming/ji lu");
        ReviewHistory.Row older=u.records().get(1);
        check(u.updateReviewed(file, Collections.singleton(older), true, 0, NOW), "one duplicate selected");
        check(u.records().get(1).approved() && !u.records().get(0).approved(), "same text independent grants");
        check(!u.changeHistory(file, older, null), "no deletion by obsolete handle");
        final ReviewHistory.Row active = u.records().get(1);
        reject("failed edit", () -> u.changeHistory(new File(dir,"missing/edit.tsv"), active, "替换内容"));
        check(u.reviewed().selected.size()==1 && u.records().get(1)==active, "rollback failed change");
        check(u.changeHistory(file, active, "替换内容"), "committed edit");
        u.load(file);
        check(u.reviewed().selected.isEmpty() && u.records().get(1).text.equals("替换内容"), "durable revocation on edit");
        check(u.changeHistory(file,u.records().get(1),null), "delete");
        check(u.records().size()==1 && u.records().get(0).text.equals("同名记录"),"delete targets one row");
        check(u.changeHistory(file,null,null), "clear through persistence path");
        u.load(file);
        check(u.records().isEmpty(), "reloaded after clear");
        u.clear();
        u.learnSentence("欢迎来到青岚工坊", "huan ying/lai dao/qing lan gong fang");
        u.learnSentence("欢迎来到青岚工坊啊朋友", "huan ying/lai dao/qing lan gong fang/a/peng you");
        check(u.updateReviewed(file, u.records(), true, 0, NOW), "long selections");
        e.setContext(""); e.syncReviewed();
        check(text(e.query("qlgf")).contains("青岚工坊"), "learn interior word");
        check(u.changeHistory(file,null,null), "clear selected entries");
        check(!text(e.query("qlgf")).contains("青岚工坊"),"clear interior word");
        u.clear();
    }
    static void pairs(Engine e,File dir)throws Exception {
        UserModel u=e.user; File f=new File(dir,"pairs.tsv");
        e.resetSession("test");
        for(String code : new String[]{"beijing","kafei"}) e.select(code,typed(e,code));
        check(u.records().size()==2 && u.records().get(0).follows, "contiguous commit relation");
        check(u.updateReviewed(f,Collections.singleton(u.records().get(0)),true,0,NOW), "one authorized");
        check(u.reviewed().preceding.isEmpty() && !next(e,"北京").equals("咖啡"),"no inference from pending context");
        u.updateReviewed(f,Collections.singleton(u.records().get(1)),true,0,NOW);
        u.clear(); u.load(f);
        check(u.reviewed().preceding.size()==1 && next(e,"北京").equals("咖啡"),"pair learned after both approved");
        u.updateReviewed(f,Collections.singleton(u.records().get(1)),false,0,NOW);
        check(!next(e,"北京").equals("咖啡"),"pair revoked");
        u.editRecord(u.records().get(1),null);
        check(!u.records().get(0).follows,"deletion cuts adjacency");
        e.resetSession("new.app");
        e.select("nihao",typed(e,"nihao"));
        check(!u.records().get(0).follows,"new field never joins");
        u.clearHistory();
        check(u.reviewed().selected.isEmpty() && u.reviewed().preceding.isEmpty(),"clear history");
    }

    static void colloquialSpellings(Engine e) {
        e.setContext("");
        for (String[] pair : new String[][] {
                {"shenmo","什么"}, {"SHEN'MO","什么"}, {"weishenmo","为什么"}, {"shenmoshihou","什么时候"},
                {"nizaiganshenmo","你在干什么"}, {"shenmodongxi","什么东西"}, {"zenmo","怎么"},
                {"zenmole","怎么了"}, {"namo","那么"}, {"duomo","多么"},
                {"en","嗯"}, {"enen","嗯嗯"}, {"en'en","嗯嗯"}, {"enheng","嗯哼"},
                {"enhaode","嗯好的"}, {"enkeyi","嗯可以"}, {"enxiexie","嗯谢谢"}, {"enmeiwenti","嗯没问题"},
                {"enwozhidaole","嗯我知道了"}, {"enenhaode","嗯嗯好的"}, {"enxingba","嗯行吧"}}) {
            String code=pair[0], target=pair[1];
            List<Engine.Candidate> fast=e.query(code,false);
            Engine.Candidate c=typed(e,code);
            check(fast.get(0).text.equals(target) && c.text.equals(target) && c.consumed==code.length()
                    && c.corrected && !c.completion, "full alternate spelling "+code+" → "+c.text);
            check(text(e.rerankCopy(fast)).get(0).equals(target), "deferred ranking "+code);
        }
        for (String[] pair : new String[][] {{"en","嗯"},{"shenmo","什么"},{"zenmo","怎么"}}) {
            List<Engine.Group> groups=e.expand(pair[0]);
            check(groups.size()>1 && groups.get(1).items.get(0).text.equals(pair[1])
                    && groups.get(1).items.get(0).corrected, "expanded alternate "+pair[0]);
        }
        for (String ctx : new String[]{"你", "我知道了", "好的", "真的吗？", "嗯", "你说", "在吗"}) {
            e.setContext(ctx);
            check(typed(e,"en").text.equals("嗯"), "reply with context "+ctx);
        }
        e.setContext("");
        check(!text(e.query("enqing")).contains("嗯") && !text(e.query("enai")).contains("嗯")
                && !text(e.query("enshi")).contains("嗯"), "protected syllable boundaries");
        check(e.pinyinOf(typed(e,"shenmo")).equals("shen'me"),"store dictionary reading, not typo");
        for (String[] pair : new String[][] {{"shenme","什么"},{"shenmi","神秘"},{"gaoshenmoce","高深莫测"},
                {"zhemo","折磨"},{"shenma","神马"},{"ganen","感恩"},{"enqing","恩情"},{"enren","恩人"},
                {"enai","恩爱"},{"duomotai","多模态"},{"nh","你好"}}) {
            Engine.Candidate c=typed(e,pair[0]);
            check(c.text.equals(pair[1]) && !c.corrected,"normal spelling "+pair[0]+" → "+c.text);
        }
        check(text(e.query("shenmo")).indexOf("神魔")==1 && text(e.query("en")).indexOf("恩")==1,
                "original readings still available");
        check(text(e.query("zhemo")).contains("这么") && text(e.query("shenma")).contains("什么"),
                "ambiguous alternates stay selectable");
        List<Engine.Candidate> section=e.query("shenmodongxi");
        int index=text(section).indexOf("什么");
        check(index>=0 && section.get(index).consumed==6,"alternate and abbreviation use different boundaries");
        Engine.SelectResult first=e.select("shenmodongxi",section.get(index),false);
        check(first.commit==null && first.remaining.equals("dongxi"),"partial selection leaves exact suffix");
        check(e.select(first.remaining,typed(e,first.remaining),false).commit.equals("什么东西"),"finish segmented selection");
        e.setContext("");
        e.t9=true;
        for (String code : new String[]{"743666","shen'66","7436'mo"}) {
            Engine.Candidate c=typed(e,code);
            check(c.text.equals("什么") && c.consumed==code.length(),"T9/locked syllable "+code);
        }
        check(typed(e,"36").text.equals("嗯") && typed(e,"743663").text.equals("什么"),"T9 short and canonical");
        e.t9=false;
        e.correction=false;
        check(typed(e,"shenmo").text.equals("神魔") && typed(e,"en").text.equals("恩"),"honor correction switch");
        check(!text(e.expand("en").get(1).items).contains("嗯")
                && !text(e.query("enkeyi")).contains("嗯可以"), "no reply adaptation when switched off");
        e.correction=true;
        e.privacy=true;
        check(typed(e,"en").text.equals("嗯") && typed(e,"shenmo").text.equals("什么"),"available without learning");
        e.privacy=false;
    }

    private static void umlautE(Engine e) throws Exception {
        e.setContext("");
        for (String[] row:new String[][]{
                {"nue","虐"}, {"lue","略"}, {"nüe","虐"}, {"lüe","略"},
                {"nue'dai","虐待"}, {"ce'lue","策略"}, {"qiang'lue","抢掠"},
                {"xiong'cai'da'lue","雄才大略"}, {"zhu'zhou'wei'nue","助纣为虐"},
                {"nu'er","女儿"}, {"lu'en","卢恩"}, {"xue'xi","学习"}, {"yue'liang","月亮"}}) {
            String code=row[0].replace("'","");
            List<Engine.Candidate> list=e.query(code);
            Engine.Candidate top=list.get(0);
            check(top.text.equals(row[1]) && !top.corrected && !top.completion && top.consumed==code.length(),
                    "exact spelling "+code+" → "+top.text);
            check(e.isFullPinyin(code) && e.segmentation(code,list).equals(row[0]), "display "+code);
        }
        List<Engine.Group> groups=e.expand("nuedai");
        check(groups.get(1).label.equals("nue dai") && groups.get(1).items.get(0).text.equals("虐待")
                && groups.get(2).label.equals("nue") && groups.get(2).items.get(0).text.equals("虐"),
                "expanded groups keep typed vowels");
        Engine.SelectResult part=e.select("nuelue",e.expand("nuelue").stream()
                .filter(g->g.label.equals("nue")).findFirst().get().items.get(0),false);
        check(part.commit==null && part.remaining.equals("lue"), "partial selection keeps u");
        check("虐略".equals(e.select("lue",typed(e,"lue"),false).commit), "finish ue selection");
        e.setContext("");
        Engine.Candidate word=typed(e,"gonglue");
        check(e.select("gonglue",word).commit.equals("攻略")
                && e.user.records().get(0).reading.equals("gong lve"), "history keeps dictionary spelling");
        e.user.clear(); e.setContext("");
        InputHabits.Spelling habits=new InputHabits.Spelling();
        habits.add("nuedai","nve'dai",false,false,0);
        habits.add("gonglue","gong'lve",false,false,0);
        check(habits.kind()==InputHabits.KIND_FULL, "ue is not an abbreviation");
        check(WordPack.initialCount("nu'e",new String[]{"nve"})<0, "manual boundary cannot be crossed");
        // 排除 luo、luan 等读音的词频影响，单独比较两个韵母前缀的按键概率。
        Engine prior=Engine.forTrial(new ByteArrayInputStream(bytes("虐\tnve\t100\n略\tlve\t200\n")),
                false,null,WordPack.EMPTY);
        for (String prefix:new String[]{"nu","lu"}) {
            float[] next=prior.nextLetterPrior(prefix);
            check(next['e'-'a']>0.8f && Arrays.equals(next,prior.nextLetterPrior(prefix.replace('u','v'))),
                    "e after "+prefix);
        }

        Path lexicon=Paths.get(System.getProperty("data"),"lexicon.tsv");
        WordPack.Term entry=new WordPack.Term("略星","lve xing",100);
        WordPack pack=new WordPack(1,"ue",Collections.singletonList(entry));
        check(pack.matches("luexing").contains(entry) && pack.completions("lue").contains(entry)
                && pack.starting("lu").contains(entry) && entry.matchFull("lue'xing",0,false)==8,
                "vocabulary overlay accepts ue");
        check(pack.matches(Engine.toT9("luexing")).size()==1 && entry.matchFull("lu'exing",0,false)<0,
                "no duplicate T9 term or match across a manual break");
        try (InputStream in=Files.newInputStream(lexicon)) {
            Engine trial=Engine.forTrial(in,false,null,pack);
            check(typed(trial,"nuedai").text.equals("虐待") && typed(trial,"gonglue").text.equals("攻略"),
                    "trial keyboard with correction disabled");
            check(text(trial.query("luexing")).contains("略星"), "trial keyboard overlay");
            trial.t9=true;
            check(typed(trial,"nue'324").text.equals("虐待"), "locked T9 syllable with numeric suffix");
        }
    }

    static void run(Engine e,File dir,Path p) throws Exception {
        e.reviewFirst=true; e.privacy=false; e.t9=false; e.resetSession("test");
        FrequencyTests.run(e);
        colloquialSpellings(e);
        umlautE(e);
        for (String[] example:new String[][]{{"nihao","你好"},{"nh","你好"},{"rgzn","人工智能"},
                {"damoxing","大模型"},{"shurufa","输入法"},{"weitiao","微调"},{"chonggou","重构"}}) {
            check(typed(e,example[0]).text.equals(example[1]),"typed "+example[0]);
        }
        check(e.inferReading("银行").equals("yin hang") && e.inferReading("重构").equals("chong gou"),
                "word-specific readings for legacy history");
        e.setContext("今天");
        List<Engine.Candidate> q=e.query("xia",false);
        check(text(e.rerankCopy(q)).equals(text(e.query("xia"))),"two-stage and direct ranking");
        check(!q.get(0).completion && text(q).contains("下午"),"explicit completion only");
        e.setContext("人工");
        check(typed(e,"zhineng").text.equals("智能"),"context-sensitive homophone");
        check(next(e,"人工").equals("智能") && next(e,"我想喝").equals("咖啡"),"multiword context");
        Engine.Candidate predicted=e.query("").get(0);
        check(predicted.prediction && predicted.text.equals("咖啡"),"empty query routes to prediction");
        e.setContext("人工");
        check(!e.current(predicted) && e.select("",predicted).commit==null,"expired next-word selection");
        predicted=e.query("").get(0);
        check(e.select("",predicted,false).commit.equals("智能") && e.select("",predicted).commit==null,"one tap, one selection");
        predicted=e.query("").get(0); e.privacy=true;
        check(e.query("").isEmpty() && e.select("",predicted).commit==null,"private stale next-word selection");
        e.privacy=false;
        check(e.query("!!!").isEmpty(), "non-code is not an empty query");
        check(e.predictNext(0).isEmpty() && e.predictNext(-2).isEmpty() && e.predictNext(1).size()==1,"limit");
        e.alpha=0;
        check(!next(e,"生僻字㊣").isEmpty() && !next(e,"").isEmpty(),"offline fallback");
        check(next(e,"我想喝").equals("咖啡"),"no neural next");
        e.alpha=.3;
        check(next(e,"新句。\n    ").equals("我") && next(e,"他说“再见！”").equals("我"),"newlines and closing punctuation");
        resources(p); collisionTest(e); packs(e,p); review(e,dir); pairs(e,dir);
        check(e.neural.lastError==null,"no inference failure");
    }
}
