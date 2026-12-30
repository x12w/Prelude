package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Regression tests using the same assets and deferred ranking path as the IME. */
public final class AlignedInitialsTest {
    private static int count;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        count++;
    }

    private static String initials(String pinyin) {
        StringBuilder keys=new StringBuilder();
        for (String s:pinyin.split("[ '/]")) if (!s.isEmpty()) keys.append(s.charAt(0));
        return keys.toString();
    }

    private static String signature(List<Engine.Candidate> candidates) {
        StringBuilder s=new StringBuilder();
        for (Engine.Candidate c:candidates)
            s.append(c.text).append(':').append(c.consumed).append(':').append(c.score).append(';');
        return s.toString();
    }

    private static List<Engine.Candidate> deferred(Engine e,String keys) {
        List<Engine.Candidate> before=e.query(keys,false);
        String snapshot=signature(before);
        List<Engine.Candidate> list=e.rerankCopy(before);
        check(snapshot.equals(signature(before)),"deferred pass mutated first page");
        if (list==null) list=before;
        check(!list.isEmpty() && !list.get(0).completion,keys+" automatic result");
        return list;
    }

    private static void conversion(Engine e, String code, String expected) {
        Engine.Candidate c = deferred(e, code).get(0);
        check(c.text.equals(expected) && c.consumed == code.length(), code + " -> " + c.text);
        check(e.query(code).get(0).text.equals(expected), "blocking ranking " + code);
        check(expected.equals(e.selectDeferred(code, c, false).commit), "select " + code);
    }

    private static void verseReadings(Engine e) {
        boolean review = e.reviewFirst;
        try {
            e.reviewFirst = false;
            e.t9 = false;
            e.resetSession("terms");
            // A low-priority line that happens to share all four initials
            // remains selectable immediately after a familiar word.
            conversion(e, "yycx", "应用程序");
            e.resetSession("terms");
            conversion(e, "flxw", "法律行为");
            e.resetSession("terms");
            conversion(e, "yysb", "语音识别");
            e.resetSession("terms");
            conversion(e, "yuanyansibo", "愿言思伯");
            e.resetSession("terms");
            conversion(e, "cqmyg", "床前明月光");
            e.resetSession("terms");
            e.setContext("杲杲出日，");
            conversion(e, "yysb", "愿言思伯");
            e.t9 = true;
            e.resetSession("terms");
            e.setContext("今天辛苦了，今晚");
            conversion(e, "9399", "早点休息");
            e.resetSession("terms");
            e.setContext("洪都新府，");
            conversion(e, "9399", "星分翼轸");
            e.t9 = false;
            e.resetSession("terms");
            List<Engine.Candidate> first = e.query("yysb", false);
            e.preferChat = false;
            check(e.rerankCopy(first).get(0).text.equals("愿言思伯"), "chat switch during verse ranking");
            e.preferChat = true;
            List<Engine.Candidate> list = deferred(e, "yysb");
            check(list.get(1).classic && list.get(1).text.equals("愿言思伯"), "verse retained second");
            Engine.SelectResult picked = e.selectDeferred("yysb", list.get(1), true);
            check("愿言思伯".equals(picked.commit) && picked.remaining.isEmpty(), "select verse");
            e.acknowledge(picked);
            e.resetSession("terms");
            conversion(e, "yysb", "愿言思伯");
        } finally {
            e.t9 = false;
            e.preferChat = true;
            e.reviewFirst = review;
            e.resetSession("terms");
        }
    }

    private static void fullReadings(Engine e) {
        for (boolean nine : new boolean[]{false, true}) {
            e.t9 = nine;
            e.resetSession("terms");
            conversion(e, nine ? Engine.toT9("fenbushixitong") : "fenbushixitong", "分布式系统");
            // Discounting the common-character prior must not force a
            // rare homophone into ordinary conversation. Exercise all
            // three grammatical uses of de and a final question particle.
            for (String[] pair : new String[][]{
                    {"qitacanguan", "其他餐馆"}, {"haiyoushenmeqitajingdian", "还有什么其他景点"},
                    {"mamadeshengri", "妈妈的生日"}, {"qingqingdetuikaimen", "轻轻地推开门"},
                    {"shuodehenhao", "说得很好"}, {"kaifapiaoma", "开发票吗"}}) {
                e.resetSession("literal");
                conversion(e, nine ? Engine.toT9(pair[0]) : pair[0], pair[1]);
            }
            e.resetSession("terms");
            e.setContext("拟录用人员名单现予以");
            conversion(e, nine ? Engine.toT9("gongshi") : "gongshi", "公示");
        }
        for (String[] pair : new String[][]{
                {"yinhanghangzhang", "银行行长"}, {"xinglichaozhongle", "行李超重了"},
                {"huiyituichidaoxiawu", "会议推迟到下午"}, {"wozaizhelizaidengyihui", "我在这里再等一会"},
                {"daojiayihougeiwodagedianhua", "到家以后给我打个电话"}}) {
            e.resetSession("terms");
            conversion(e, Engine.toT9(pair[0]), pair[1]);
        }
        e.t9 = false;
        e.resetSession("terms");
        for (String[] pair : new String[][]{
                {"yddy", "移动电源"}, {"kfpm", "开发票吗"}, {"cnyh", "从那以后"},
                {"dcfs", "电磁辐射"}, {"paodehenkuai", "跑得很快"}, {"manmandezou", "慢慢地走"}}) {
            e.resetSession("terms");
            conversion(e, pair[0], pair[1]);
        }
        e.resetSession("terms");
        List<Engine.Candidate> supplemental = deferred(e, "ffcl");
        boolean kept = false;
        for (Engine.Candidate c : supplemental.subList(0, Math.min(9, supplemental.size())))
            if (c.text.equals("反腐倡廉") && c.consumed == 4 && e.current(c)) kept = true;
        check(kept, "supplemental homophone dropped");
        conversion(e, "bianyiqi", "编译器");
        e.resetSession("terms");
        e.setContext("请先备份服务器上的");
        conversion(e, "sjk", "数据库");
        e.resetSession("terms");
        e.setContext("新手机怕摔，我买了个");
        conversion(e, "sjk", "手机壳");
        e.resetSession("terms");
        conversion(e, "womasangjiudao", "我马上就到");
        e.resetSession("terms");
        conversion(e, "qingwenditiezanzenmezou", "请问地铁站怎么走");
        e.resetSession("terms");
        conversion(e, "wozaizhelizsidengyihui", "我在这里再等一会");
        e.resetSession("terms");
        e.correction = false;
        for (Engine.Candidate item : deferred(e, "womasangjiudao"))
            check(!item.corrected, "disabled repair");
        e.correction = true;
        check(!deferred(e, "wo'ma'sang'jiu'dao").get(0).text.equals("我马上就到"), "explicit syllable");
        conversion(e, "womashangjiudao", "我马上就到");
        e.resetSession("example.chat");
    }

    private static void topThree(Engine e,String keys,String expected) {
        List<Engine.Candidate> cs=deferred(e,keys);
        int found=0;
        for (int i=0;i<Math.min(3,cs.size());i++) {
            Engine.Candidate c=cs.get(i);
            if (!c.completion && c.consumed==keys.length() && expected.equals(c.text)) found++;
        }
        check(found==1,keys+" -> "+expected+" (first "+cs.get(0).text+")");
    }

    private static void sentence(Engine e,String code,String target) {
        e.resetSession("example.chat");
        List<Engine.Candidate> list=deferred(e,code);
        check(list.get(0).text.equals(target),code+" -> "+list.get(0).text);
        check(e.query(code).get(0).text.equals(target),"blocking and deferred rankings agree");
        check(list.size()<=e.maxCandidates+Engine.MAX_EXACT_TAIL,"bounded list");
        HashSet<String> choices=new HashSet<>();
        for (int i=0;i<3;i++) {
            Engine.Candidate c=list.get(i);
            check(e.current(c) && !c.completion && !c.corrected && c.extra==null,"ordinary current candidate");
            check(code.length()==c.consumed && c.text.length()==code.length(),"no lost letter");
            check(code.equals(initials(e.pinyinOf(c))),"reading matches every key");
            check(choices.add(c.text),"no duplicate on first page");
        }
        int rows=e.user.recordCount();
        Engine.SelectResult choice=e.selectDeferred(code,list.get(0),true);
        check(target.equals(choice.commit) && choice.remaining.isEmpty(),"complete commit");
        check(e.user.recordCount()==rows,"no training before editor acknowledgement");
        e.acknowledge(choice);
        check(e.user.recordCount()==rows+1 && code.equals(initials(e.user.records().get(0).reading)),
                "learning uses the confirmed canonical reading");
    }

    private static void load(Engine e,Path p) throws IOException {
        try (InputStream in=Files.newInputStream(p.resolve("aligned-zh.bin"))) { e.loadAligned(in); }
    }

    private static void cacheOrder(Engine e) throws ReflectiveOperationException {
        // Compare a cold list with the same suffix decoded after a mixed
        // spelling and after a change in correction tolerance. Include the
        // deep alternatives used to recover from a wrong first page.
        java.lang.reflect.Field field = Engine.class.getDeclaredField("edgeCache");
        field.setAccessible(true);
        java.util.Map<?, ?> edges = (java.util.Map<?, ?>) field.get(e);
        boolean review = e.reviewFirst;
        double penalty = e.fuzzyPenaltyParsable;
        try {
            e.reviewFirst = false;
            e.t9 = false;
            for (String keys : new String[]{"kanma", "huanjie", "genju", "daxiang", "shushi"}) {
                edges.clear();
                e.resetSession("cold");
                String reference = signature(deferred(e, keys));
                edges.clear();
                e.resetSession("mixed");
                e.query("bq" + keys, false);
                e.resetSession("another");
                check(reference.equals(signature(deferred(e, keys))), "suffix cache order " + keys);
                e.fuzzyPenaltyParsable = e.fuzzyPenaltyBroken;
                String changed = signature(deferred(e, keys));
                edges.clear();
                check(changed.equals(signature(deferred(e, keys))), "changed correction weight " + keys);
                e.fuzzyPenaltyParsable = penalty;
                check(reference.equals(signature(deferred(e, keys))), "restored correction weight " + keys);
            }
            // An 11-letter prefix moves the same alternative ends across a
            // hash bucket boundary. A cached tail must rank like a fresh one.
            String tail = "ltouehaihzail";
            edges.clear();
            e.resetSession("warm");
            e.query("xiagezhoumo" + tail, false);
            e.resetSession("after");
            String cached = signature(deferred(e, tail));
            edges.clear();
            e.resetSession("fresh");
            check(cached.equals(signature(deferred(e, tail))), "mixed tail after a long prefix");
        } finally {
            e.fuzzyPenaltyParsable = penalty;
            e.reviewFirst = review;
            e.resetSession("example.chat");
        }
    }

    private static Engine.Candidate exact(List<Engine.Candidate> row,String text,int used,int limit) {
        Engine.Candidate found = null;
        for (int i=0;i<row.size();i++) {
            Engine.Candidate c = row.get(i);
            if (c.text.equals(text) && c.consumed == used) {
                check(found == null && i < limit, "duplicate or displaced " + text);
                found = c;
            }
        }
        check(found != null, "missing " + text);
        return found;
    }

    private static void offeredEndings(Engine e) {
        e.t9=false;
        for (boolean privacy : new boolean[]{false, true}) {
            for (String code : new String[]{"huafc", "hfc"}) {
                e.resetSession("endings");
                e.privacy=privacy;
                int before=e.user.recordCount();
                for (int pass=0;pass<2;pass++) {
                    List<Engine.Candidate> row=pass==0?deferred(e,code):e.query(code);
                    exact(row, "化粪池",code.length(),36);
                    Engine.Candidate first=exact(row,"化",code.length()-2,row.size());
                    Engine.SelectResult result=e.selectDeferred(code,first,false);
                    check(result.commit==null && result.remaining.equals("fc") && e.pendingText().equals("化"), "kept prefix");
                    Engine.Candidate tail=exact(deferred(e,"fc"), "粪池",2,9);
                    check(e.selectDeferred("fca",tail,false).commit==null && e.pendingText().equals("化"), "edited raw input");
                    if (pass==0) {
                        e.correction = !e.correction;
                        check(!e.current(tail), "new correction setting retires the offer");
                        e.correction = !e.correction;
                        e.undoPendingPick();
                        check(!e.current(tail) && e.pendingText().isEmpty(),"undo retires ending");
                        check(e.selectDeferred("fc",tail,false).commit==null,"ignore old ending");
                    } else {
                        check("化粪池".equals(e.selectDeferred("fc",tail,false).commit),"tap a restored ending");
                    }
                }
                e.privacy=false;
                check(e.user.recordCount()==before,"continuing an input must not teach a word");
            }
        }
        // Short choices beyond the second page must not slip onto the
        // next page just because we restore a few complete alternatives.
        e.resetSession("endings");
        List<Engine.Candidate> start = deferred(e, "dggx");
        Engine.Candidate head = exact(start, "大", 1, start.size());
        Engine.SelectResult picked = e.selectDeferred("dggx", head, false);
        check("ggx".equals(picked.remaining), "keep the remaining three initials");
        exact(deferred(e, "ggx"), "国", 1, 36);
        e.resetSession("endings");
        // A neighbor-key repair for "ren" already on the first page
        // must stay accessible even with newly restored literal endings.
        e.resetSession("endings");
        start = deferred(e, "yijiajikourem");
        head = exact(start, "一家", 5, start.size());
        picked = e.selectDeferred("yijiajikourem", head, false);
        check("jikourem".equals(picked.remaining), "preserve the final raw key");
        Engine.Candidate repair = exact(deferred(e, "jikourem"), "几口人", 8, 9);
        check(repair.corrected, "keep the corrected ending");
        e.resetSession("example.chat");
    }

    private static void prefixBoundaries(Engine e) {
        e.t9=false;
        for (boolean privacy : new boolean[]{false,true}) {
            e.resetSession("boundaries");
            e.privacy=privacy;
            for (String code : new String[]{"gi","fi","ki","wi","au","eu","bv"}) {
                for (Engine.Candidate c : e.query(code))
                    check(c.consumed==2, "unusable suffix "+code+" "+c.text);
                for (Engine.Group g : e.expand(code)) for (Engine.Candidate c : g.items)
                    check(c.consumed==2, "expanded suffix "+code+" "+g.label+" "+c.text);
            }
            for (String code : new String[]{"jvli","qv","xvyao","yv","jve","jvan","jvn","niqvnalvyou"}) {
                String standard=code.replace("jv","ju").replace("qv","qu").replace("xv","xu").replace("yv","yu");
                Engine.Candidate a=deferred(e,code).get(0);
                Engine.Candidate b=deferred(e,standard).get(0);
                check(a.text.equals(b.text) && a.consumed==code.length(),"ü spelling "+code);
                check(e.segmentRaw(code).replace("'","").equals(code),"raw display "+code);
            }
            String raw="niqv";
            Engine.Candidate pick=null;
            for (Engine.Candidate c : deferred(e,raw))
                if (c.text.equals("你") && c.consumed==2) pick=c;
            check(pick!=null, "selectable 你");
            Engine.SelectResult r=e.selectDeferred(raw,pick,false);
            check(r.commit==null && r.remaining.equals("qv") && e.pendingText().equals("你"), "keep typed tail");
            check(deferred(e,r.remaining).get(0).text.equals("去"), "decode preserved tail");
            e.undoPendingPick();
            check(e.pendingText().isEmpty(),"undo alias");
        }
        e.privacy=false;
        e.resetSession("example.chat");
    }

    private static void bypass(Engine e,Path p,String code) throws IOException {
        String on=signature(deferred(e,code));
        e.loadAligned(null);
        check(on.equals(signature(deferred(e,code))),"must use original ranking for "+code);
        load(e,p);
    }

    private static void reject(Engine e,byte[] bytes,boolean aligned) throws IOException {
        try (InputStream in=new ByteArrayInputStream(bytes)) {
            if (aligned) e.loadAligned(in); else e.loadChatSpellings(in);
            throw new AssertionError("accepted corrupt asset");
        } catch (IOException expected) { count++; }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=2) throw new IllegalArgumentException("DATA PREDICTION");
        Path path=Paths.get(args[1]);
        Engine e=PredictionEval.load(new String[]{args[0],"",args[1]});
        try {
            for (boolean aligned:new boolean[]{false,true}) {
                byte[] b=Files.readAllBytes(path.resolve(aligned ? "aligned-zh.bin" : "chat-spellings.bin"));
                reject(e,Arrays.copyOf(b,b.length-1),aligned);
                reject(e,Arrays.copyOf(b,b.length+1),aligned);
                b[4]=0; b[5]=0; b[6]=0; b[7]=0;
                reject(e,b,aligned);
            }
            cacheOrder(e);
            prefixBoundaries(e);
            sentence(e,"njtwscsm","你今天晚上吃什么");
            sentence(e,"wmyqqcfb","我们一起去吃饭吧");
            sentence(e,"wmyqqkdym","我们一起去看电影吗");
            e.resetSession("example.chat");
            String code="wmyqqcfb";
            e.privacy=true;
            int before=e.user.recordCount();
            bypass(e,path,code);
            e.acknowledge(e.selectDeferred(code,deferred(e,code).get(0),true));
            check(e.user.recordCount()==before,"private selection");
            e.privacy=false;
            e.resetSession("example.chat");
            e.preferChat=false;
            bypass(e,path,code);
            e.preferChat=true;
            e.enhanceIncomplete=false;
            bypass(e,path,code);
            e.enhanceIncomplete=true;
            List<Engine.Candidate> pending=e.query(code,false);
            e.offerStarters=false;
            check(signature(e.query(code)).equals(signature(e.rerankCopy(pending))),"switch while ranking");
            bypass(e,path,code);
            e.offerStarters=true;
            e.offerNext=false;
            bypass(e,path,code);
            e.offerNext=true;
            for (String s:new String[]{"nihao","nihaom","wmy'qqcfb","wmyqq","wanshan","woaini"})
                bypass(e,path,s);
            check(ChatSpellings.bounced("shennme","shenme"),"one extra key");
            check(ChatSpellings.bounced("jintiann","jintian"),"trailing repeat");
            check(!ChatSpellings.bounced("shennnme","shenme"),"do not remove two keys");
            check(!ChatSpellings.bounced("shendme","shenme"),"not a repeat");
            check(!ChatSpellings.bounced("shenn'me","shenme"),"explicit separator");
            topThree(e,"shennme","什么");
            topThree(e,"mmingtian","明天");
            topThree(e,"women","我们");
            // An intact syllable plus an edited one must not turn into
            // a sentence simply because a/e/o are legal zero initials.
            topThree(e,"fengshwng","丰盛");
            topThree(e,"gandpng","感动");
            topThree(e,"gongzhng","公众");
            topThree(e,"zhongsgongy","中山公园");
            e.t9=true;
            for (String[] pair:new String[][]{{"shenme","什么"},{"zaijian","再见"},{"nihao","你好"},
                    {"jintian","今天"},{"woaini","我爱你"}})
                topThree(e,Engine.toT9(pair[0]),pair[1]);
            bypass(e,path,"ni'426");
            e.t9=false;
            fullReadings(e);
            offeredEndings(e);
            verseReadings(e);
            e.loadDaily(null);
            topThree(e,"nihao","你好");
            System.out.println("PASS "+count+" aligned initials, repeated key and T9 checks");
        } finally {
            e.loadDaily(null);
            e.neural.close();
        }
    }
}
