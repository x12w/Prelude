package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

/** Local integration tests for phrase paths, the boundary model and the next-word expert. */
public final class DialogueModelTest {
    private static int checks;

    private static void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static String snapshot(List<Engine.Candidate> list) {
        StringBuilder s=new StringBuilder();
        for (Engine.Candidate c:list) s.append(c.text).append('/').append(c.consumed).append('/')
                .append(c.score).append(c.completion ? '+' : '-').append(' ');
        return s.toString();
    }

    private static List<Engine.Candidate> ranked(Engine e,String input) {
        List<Engine.Candidate> first=e.query(input,false);
        String before=snapshot(first);
        List<Engine.Candidate> out=e.rerankCopy(first);
        check(before.equals(snapshot(first)),"mutated first frame "+input);
        if (out==null) out=first;
        check(!out.isEmpty() && !out.get(0).completion && !out.get(0).isSymbol(),"automatic choice "+input);
        HashSet<String> seen=new HashSet<>();
        for (int i=0;i<Math.min(5,out.size());i++) {
            Engine.Candidate c=out.get(i);
            check(seen.add(c.text) && e.current(c),"duplicate or stale "+input+" "+c.text);
        }
        return out;
    }

    private static Engine.Candidate find(List<Engine.Candidate> list,String text,int limit) {
        for (int i=0;i<Math.min(limit,list.size());i++) if (text.equals(list.get(i).text)) return list.get(i);
        throw new AssertionError(text+" missing from "+snapshot(list));
    }

    private interface Loader { void read(InputStream in) throws IOException; }

    private static void reject(Loader loader,byte[] bytes) {
        try {
            loader.read(new ByteArrayInputStream(bytes));
            throw new AssertionError("accepted corrupt model");
        } catch (IOException expected) { checks++; }
    }

    private static void corrupt(Engine e,Path models) throws IOException {
        byte[] p=Files.readAllBytes(models.resolve("dialogue-zh.bin"));
        byte[] next=Files.readAllBytes(models.resolve("dialogue-next.bin"));
        reject(e::loadDialogue,Arrays.copyOf(p,p.length-1));
        reject(e::loadDialogue,Arrays.copyOf(p,p.length+1));
        for (int offset:new int[]{0,4,8,12,16,20,24,26,27,p.length-2}) {
            byte[] changed=p.clone();
            changed[offset]=(byte)0xff;
            if (offset>=20) {
                CRC32 crc=new CRC32();
                crc.update(changed,20,changed.length-20);
                for (int i=0;i<4;i++) changed[16+i]=(byte)(crc.getValue()>>>(8*(3-i)));
            }
            reject(e::loadDialogue,changed);
        }
        byte[] fields=Files.readAllBytes(models.resolve("fields-zh.bin"));
        reject(e::loadDialogue,fields);
        reject(e::loadFields,p);
        reject(e::loadFields,Arrays.copyOf(fields,fields.length-1));
        reject(e::loadFields,Arrays.copyOf(fields,fields.length+1));
        int rows=20;
        for (int i=java.nio.ByteBuffer.wrap(fields).getInt(8);i>0;i--) rows+=7+(fields[rows+6]&255);
        for (int offset:new int[]{0,4,8,12,16,20,24,26,27,rows,rows+12,fields.length-2}) {
            byte[] changed=fields.clone();
            changed[offset]=(byte)0xff;
            if (offset>=20) {
                CRC32 crc=new CRC32();
                crc.update(changed,20,changed.length-20);
                java.nio.ByteBuffer.wrap(changed).putInt(16,(int)crc.getValue());
            }
            reject(e::loadFields,changed);
        }
        reject(e::loadContinuations,Arrays.copyOf(next,next.length-1));
        reject(e::loadContinuations,Arrays.copyOf(next,next.length+1));
        for (int offset:new int[]{0,4,8,12,next.length-1}) {
            byte[] changed=next.clone();
            changed[offset]^=0x40;
            reject(e::loadContinuations,changed);
        }
        reject(e::loadSegments,new byte[0]);
        reject(e::loadSegments,new byte[1024*1024+1]);
        ContinuationModel model=new ContinuationModel(new ByteArrayInputStream(next));
        for (String s:new String[]{"","我","今天晚上。","今天，晚","今天晚上abc","验证码今天晚上"})
            check(model.next(s)==null,"bad continuation context");
        ContinuationModel.Result a=model.next("今天晚上"),b=model.next("明天早上"),c=model.next("今天晚上");
        check(a!=null && b!=null && c!=null && a.mass[0]>0 && Arrays.equals(a.mass,c.mass)
                && Arrays.equals(a.text,c.text),"recurrent state crossed queries");
        for (int j=1;j<a.mass.length;j++)
            check(a.mass[j]>0 && a.mass[j]<=a.mass[j-1],"unsorted probabilities");
    }

    private static void conversions(Engine e) {
        for (String[] t:new String[][]{
                {"wzdts","我在地铁上","wo'zai'di'tie'shang"},
                {"wzaidtshang","我在地铁上","wo'zai'di'tie'shang"},
                {"wozaiditieshang","我在地铁上","wo'zai'di'tie'shang"},
                {"hbl","夯爆了","hang'bao'le"},{"hyw","何意味","he'yi'wei"},
                {"laoji","老己","lao'ji"},{"shoucuo","手搓","shou'cuo"},{"ciyuan","词元","ci'yuan"}}) {
            e.resetSession("example.chat");
            Engine.Candidate c=find(ranked(e,t[0]),t[1],5);
            find(e.query(t[0]),t[1],5);
            check(c.consumed==t[0].length() && !c.completion && !c.corrected,"bad path "+t[0]);
            check(e.pinyinOf(c).equals(t[2]),"unexpected reading "+e.pinyinOf(c));
            Engine.SelectResult r=e.selectDeferred(t[0],c,false);
            check(t[1].equals(r.commit) && r.remaining.isEmpty(),"incomplete commit");
        }
        for (String[] p:new String[][]{{"ciyuan","次元"},{"shoucuo","受挫"},{"laoji","牢记"},
                {"hbl","回不来"},{"hyw","还以为"},{"dwyh","等我一会"},{"ddw","等等我"}}) {
            e.resetSession("example.chat");
            find(ranked(e,p[0]),p[1],1);
        }
        e.resetSession("example.chat");
        Engine.Candidate reply=find(ranked(e,"dwyh"),"等我一会",1);
        check(!reply.completion && reply.consumed==4 && !reply.corrected,"ordinary reply");
        e.setContext("现在");
        check(!e.current(reply) && e.selectDeferred("dwyh",reply,true).commit==null,"stale preferred reply");
        e.resetSession("example.chat");
        e.setContext("我下楼");
        Engine.Candidate tail=find(ranked(e,"jn"),"接你",1);
        check(tail.consumed==2 && "接你".equals(e.selectDeferred("jn",tail,false).commit),"duplicated prefix");
        e.setContext("今天晚上");
        tail=find(e.predictNext(12),"吃什么",5);
        check(tail.prediction && tail.consumed==0,"next-word consumption");
        e.setContext("今天晚上。");
        check(!e.current(tail) && e.selectDeferred("",tail,false).commit==null,"stale next word");
        e.setContext("我下楼");
        e.offerNext=false;
        check(e.predictNext(12).isEmpty(),"next disabled");
        e.offerNext=true;
    }

    private static void inContext(Engine e) {
        // The old character path remains available, but a short phrase is
        // preferred when its spelling and the committed prefix agree.
        for (String[] p:new String[][]{
                {"能不能再","dwyh","等我一会","等我以后"},
                {"我在","dts","地铁上","地图上"},
                {"外面","xyl","下雨了","吸引力"},
                {"周末","qnw","去哪玩","去那玩"},
                {"晚会名单上","hyw","还有我","还以为"}}) {
            e.resetSession("example.chat");
            e.setContext(p[0]);
            List<Engine.Candidate> list=ranked(e,p[1]);
            Engine.Candidate hit=find(list,p[2],1);
            find(list,p[3],5);
            check(hit.consumed==p[1].length() && !hit.completion && !hit.corrected,"context conversion");
            Engine.SelectResult result=e.selectDeferred(p[1],hit,false);
            check(p[2].equals(result.commit) && result.remaining.isEmpty(),"committed prefix repeated");
        }
        e.resetSession("example.chat");
        e.setContext("能不能再");
        Engine.Candidate hit=find(ranked(e,"dwyh"),"等我一会",1);
        e.offerNext=false;
        check(!e.current(hit) && e.selectDeferred("dwyh",hit,false).commit==null,"stale context choice");
        e.offerNext=true;
        e.setContext("外面");
        hit=find(ranked(e,"xyl"),"下雨了",1);
        e.setContext("外面。");
        check(!e.current(hit) && e.selectDeferred("xyl",hit,false).commit==null,"stale three-key choice");
        e.resetSession("example.chat");
        find(ranked(e,"jsj"),"计算机",1);
        find(ranked(e,"yhk"),"银行卡",1);
        find(ranked(e,"khz"),"开会中",5);
    }

    private static void finalPaths(Engine e) {
        // Multiple segmentations and even different endings in one bucket
        // cannot establish that the sentence or repair window is full.
        Engine.EndScores scores = new Engine.EndScores(6, 2);
        scores.startCut();
        for (int i = 0; i < 32; i++)
            scores.sample(String.valueOf((char) (0x4e00 + (i % 8) + (i / 8) * 128)), -2);
        check(scores.retain(0, -2, false) && scores.retain(0, -8, false), "colliding endings");
        for (int i = 0; i < 32; i++) scores.sample(String.valueOf((char) (0x4e00 + i)), -2);
        check(scores.retain(0, -2, false), "equal scores keep stable order");
        check(!scores.retain(0, -3, false), "strictly dominated path");
        check(scores.retain(0, -4, true), "linked ending beyond the quota");
        check(scores.retain(1, -5, false), "independent opening");
        scores.startCut();
        check(scores.retain(0, -6, false), "new predecessor at the next cut");

        for (String[] item : new String[][]{{"ni'hao'w", "你好我"}, {"xie'xie'n", "谢谢你"},
                {"64'426'9", "你好我"}, {"64426'74", "你好是"}, {"644266", "你好吗"}}) {
            String code = item[0];
            e.resetSession("");
            e.t9 = Character.isDigit(code.charAt(0));
            Engine.Candidate hit = find(ranked(e, code), item[1], 9);
            check(hit.consumed == code.length() && !hit.completion && !hit.corrected, "last initial " + code);
            check(item[1].equals(e.selectDeferred(code, hit, false).commit), "last initial commit " + code);
        }
        e.t9 = false;
        e.resetSession("");
    }

    private static void prefixChoices(Engine e) {
        check(Arrays.equals(WordPack.syllableEnds("xi'anrenm",new String[]{"xi","an","ren","min"},false),
                new int[]{3,5,8,9}),"explicit split with final initial");
        check(Arrays.equals(WordPack.syllableEnds("ni'426744543",new String[]{"ni","hao","shi","jie"},true),
                new int[]{3,6,9,12}),"locked nine-key syllable");
        check(Arrays.equals(WordPack.syllableEnds("nuexinjiag",new String[]{"nve","xin","jia","gou"},false),
                new int[]{3,6,9,10}),"ue aliases");
        check(Arrays.equals(WordPack.syllableEnds("976347443532",
                new String[]{"wan","shang","mei","shi","er","le","a"},true),
                new int[]{1,2,5,8,9,11,12}),"mixed T9 with a vowel initial");
        check(Arrays.equals(WordPack.literalPrefixEnds("jintianwagnshang",
                new String[]{"jin","tian","wan","shang"},false),new int[]{3,7,0,0}),
                "a later typo does not change a verified opening");
        check(WordPack.syllableEnds("x'ianren",new String[]{"xian","ren"},false)==null,
                "never cross an explicit boundary");
        for (boolean nine : new boolean[]{false,true}) {
            e.t9=nine;
            for (String[] test : new String[][]{
                    {"jintianwanshangchishenme","今天晚上吃什么","今天晚上","chishenme","今天","wanshangchishenme"},
                    {"zhonghuarenmingongheguo","中华人民共和国","中华人民","gongheguo","中华","renmingongheguo"},
                    {"gongbaojiding","宫保鸡丁","宫保","jiding","宫","baojiding"},
                    {"wmyqqcfb","我们一起去吃饭吧","我们一起","qcfb","我们","yqqcfb","我","myqqcfb"},
                    {"jtwscsm","今天晚上吃什么","今天晚上","csm","今天","wscsm"},
                    {"ni'hao'shi'jie","你好世界","你好","shi'jie","你","hao'shi'jie"}}) {
                e.resetSession("example.chat");
                String code=nine ? Engine.toT9(test[0]) : test[0];
                List<Engine.Candidate> out=ranked(e,code);
                find(out,test[1],3);
                for (int i=2;i<test.length;i+=2) {
                    Engine.Candidate c=find(out,test[i],12);
                    check(!c.completion && !c.isSymbol() && !c.prediction && c.entries.length>0,
                            "prefix must be a real selectable path");
                    int count=0;
                    for (Engine.Candidate v:out) if (v.text.equals(c.text)) count++;
                    check(count==1 && c.consumed<code.length(),"ambiguous prefix "+c.text);
                    Engine.SelectResult part=e.selectDeferred(code,c,false);
                    String tail=nine ? Engine.toT9(test[i+1]) : test[i+1];
                    check(part.commit==null && part.remaining.equals(tail) && e.pendingText().equals(test[i]),
                            "incorrect raw remainder "+test[0]+" / "+test[i]+" / "+part.remaining);
                    Engine.Candidate follow=find(ranked(e,tail),test[1].substring(test[i].length()),5);
                    check(follow.consumed==tail.length() && !follow.completion,"unselectable sentence suffix");
                    e.undoPendingPick();
                    check(e.pendingText().isEmpty(),"one undo for multi-entry prefix");
                }
            }
            for (boolean deferred : new boolean[]{false,true}) {
                e.resetSession("example.chat");
                String raw=nine ? Engine.toT9("jintianwanshangchishenme") : "jintianwanshangchishenme";
                for (String word : new String[]{"今天","晚上","吃什么"}) {
                    List<Engine.Candidate> row=deferred ? e.query(raw,false) : e.query(raw);
                    Engine.Candidate part=find(row,word,12);
                    Engine.SelectResult r=e.selectDeferred(raw,part,false);
                    raw=r.remaining;
                    if (word.equals("吃什么"))
                        check(raw.isEmpty() && "今天晚上吃什么".equals(r.commit),"segmented commit");
                    else check(!raw.isEmpty() && r.commit==null,"premature commit");
                }
            }
        }
        e.t9=true;
        e.resetSession("example.chat");
        String digits="96977232";
        Engine.Candidate we=find(ranked(e,digits),"我们",10);
        e.selectDeferred(digits,we,false);
        // Change the last key. A new whole reading is not always available.
        // Keep the independently valid opening without reusing the old tail.
        List<Engine.Candidate> edited=ranked(e,"977233");
        for (Engine.Candidate c:edited) check(!"一起去吃饭吧".equals(c.text),"stale unedited sentence");
        Engine.Candidate fresh=find(edited,"一起",10);
        check(fresh.consumed==2 && e.selectDeferred("977233",fresh,false).remaining.equals("7233"),
                "prefix recovery on an edited T9 suffix");
        e.undoPendingPick();
        Engine.Candidate together=find(ranked(e,"977232"),"一起",10);
        Engine.Pending saved=new Engine.Pending();
        e.savePending(saved);
        e.cancelPending();
        check(!e.current(together),"a previous composition cannot own a new row");
        e.restorePending(saved);
        check(e.current(together),"preview cancelled a valid suffix");
        check(e.selectDeferred("977232",together,false).remaining.equals("7232"),"wrong second cut");
        Engine.Candidate eat=find(ranked(e,"7232"),"去吃饭吧",1);
        check(e.selectDeferred("7233",eat,false).commit==null && e.pendingText().equals("我们一起"),
                "stale carried text consumed edited digits");
        for (Engine.Candidate c:e.query("7233")) check(!c.text.equals("去吃饭吧"),"carried over changed input");
        e.undoPendingPick();
        check(!e.current(eat) && e.pendingText().equals("我们"),"stale suffix after undo");
        find(e.query("977232",false),"一起去吃饭吧",1);
        e.selectDeferred("977232",together,false);
        String keys="7232";
        for (String word:new String[]{"去","吃","饭","吧"}) {
            Engine.Candidate item=find(ranked(e,keys),word,12);
            Engine.SelectResult r=e.selectDeferred(keys,item,false);
            keys=r.remaining;
            if (keys.isEmpty()) check("我们一起去吃饭吧".equals(r.commit),"unexpected commit "+r.commit+" from "+word+" at "+item.consumed+" keys");
            else check(r.commit==null && item.consumed==1,"wrong single initial");
        }
        check(keys.isEmpty() && e.pendingText().isEmpty(),"residual after last word");
        e.t9=false;
        e.resetSession("example.chat");
        String raw="nvshengdanshigeirendeganjuejiushi";
        Engine.Candidate opening=find(e.query(raw),"女生",10);
        check(opening.consumed==7,"dictionary nu with typed nv");
        Engine.SelectResult stale=e.selectDeferred("lv"+raw.substring(2),opening,false);
        check(stale.commit==null && e.pendingText().isEmpty(),"direct prefix cannot consume changed spelling");
        e.resetSession("example.chat");
    }

    private static void commonPrefixes(Engine e) {
        // Even when the first sentence starts with 时间, offer other
        // frequent readings and keep the rest of the exact keystrokes.
        for (String[] test : new String[][]{
                {"shijianshang","jianshang","shang"},
                {"shi'jian'shang","jian'shang","shang"},
                {"744542674264","542674264","74264"},
                {"shi'542674264","542674264","74264"}}) {
            String code=test[0];
            e.t9=code.endsWith("4");
            for (boolean deferred : new boolean[]{false,true}) {
                e.resetSession("example.chat");
                List<Engine.Candidate> row=deferred ? ranked(e,code) : e.query(code,false);
                find(row,"时间上",3);
                find(row,"时间",9);
                for (String word : new String[]{"是","事件"}) {
                    Engine.Candidate hit=find(row,word,word.length()==1 ? 9 : 12);
                    check(hit.consumed<code.length() && !hit.completion && e.current(hit),
                            "unselectable opening "+word);
                    Engine.SelectResult part=e.selectDeferred(code,hit,false);
                    check(part.commit==null && part.remaining.equals(test[word.length()])
                            && e.pendingText().equals(word),"wrong prefix boundary "+code+" / "+word);
                    check(!ranked(e,part.remaining).isEmpty(),"missing following choice");
                    e.undoPendingPick();
                    check(e.pendingText().isEmpty(),"undo prefix "+word);
                }
            }
        }
        e.t9=false;
        e.resetSession("example.chat");
        List<Engine.Candidate> brief=ranked(e,"wsm");
        find(brief,"为什么",1);
        find(brief,"我",9);
        find(brief,"晚上",9);
        find(ranked(e,"wsmnbld"),"为什么",9);
        find(ranked(e,"gjhgj"),"个",9);
        Set<String> previous=WordPack.suppressedWords;
        try {
            WordPack.suppressedWords=Collections.singleton("晚上");
            for (Engine.Candidate c:ranked(e,"wsm"))
                check(!c.text.equals("晚上"),"suppressed prefix promoted");
        } finally { WordPack.suppressedWords=previous; }
    }

    private static void completions(Engine e) {
        for (String[] p:new String[][]{{"wozaiditie","我在地铁","我在地铁上"},
                {"jintianwanshangchi","今天晚上吃","今天晚上吃什么"},{"jtwsc","今天晚上吃","今天晚上吃什么"}}) {
            for (boolean t9:new boolean[]{false,true}) {
                if (t9 && p[0].equals("jtwsc")) continue;
                e.resetSession("example.chat");
                e.t9=t9;
                String code=t9 ? Engine.toT9(p[0]) : p[0];
                List<Engine.Candidate> list=ranked(e,code);
                find(list,p[1],1);
                Engine.Candidate c=find(list,p[2],5);
                check(c.completion && c.consumed==code.length(),"unmarked completion");
                check(e.selectDeferred(code+"x",c,true).commit==null,"accepted other input");
                e.t9=!t9;
                check(!e.current(c),"stale keyboard");
                e.t9=t9;
                e.offerCompletions=false;
                check(!e.current(c) && e.selectDeferred(code,c,true).commit==null,"stale completion");
                list=ranked(e,code);
                find(list,p[1],1);
                for (Engine.Candidate a:list) check(!a.completion,"ignored completion switch");
                e.offerCompletions=true;
                c=find(ranked(e,code),p[2],5);
                Engine.SelectResult choice=e.selectDeferred(code,c,false);
                check(p[2].equals(choice.commit) && choice.remaining.isEmpty(),"tap result");
            }
        }
        e.t9=false;
        e.resetSession("example.chat");
        for (Engine.Candidate c:ranked(e,"wo'zai'di'tie"))
            check(!c.completion || !c.text.equals("我在地铁上"),"explicit boundary lost");
        Set<String> previous=WordPack.suppressedWords;
        try {
            WordPack.suppressedWords=Collections.singleton("我在地铁上");
            for (Engine.Candidate c:ranked(e,"wozaiditie"))
                check(!c.text.equals("我在地铁上"),"suppressed completion");
        } finally { WordPack.suppressedWords=previous; }
    }

    private static void brief(Engine e) {
        e.resetSession("example.chat");
        e.t9=true;
        String code=Engine.toT9("hd");
        List<Engine.Candidate> digits=ranked(e,code);
        find(digits,"和",1);
        Engine.Candidate yes=find(digits,"好的",5);
        check(!yes.completion && !yes.corrected && yes.consumed==code.length(),"short reply alignment");
        e.offerStarters=false;
        check(!e.current(yes) && e.selectDeferred(code,yes,true).commit==null,"disabled starter");
        e.offerStarters=true;
        yes=find(ranked(e,code),"好的",5);
        check(e.selectDeferred("44",yes,false).commit==null,"changed digits");
        check("好的".equals(e.selectDeferred(code,yes,false).commit),"short reply tap");
        for (String[] sample:new String[][]{{"li","力"},{"fa","法"},{"nan","男"},{"ren","认"},{"wan","完"}}) {
            e.resetSession("example.chat");
            String keys=Engine.toT9(sample[0]);
            check(!find(ranked(e,keys),sample[1],5).completion,"lost full reading "+keys);
        }
        e.resetSession("example.chat");
        for (String key:new String[]{"23","343","534","624","948"})
            check(snapshot(ranked(e,key)).equals(snapshot(e.query(key))),"T9 lost direct choice "+key);
        e.setContext("我想");
        String jia=Engine.toT9("jia");
        check(snapshot(ranked(e,jia)).equals(snapshot(e.query(jia))),"T9 re-ranking lost homophones");
        for (Engine.Candidate c:ranked(e,jia))
            check(!"厉害吧".equals(c.text) && !"厉害啊".equals(c.text),"unrelated reply inside a clause");
        e.t9=false;
        for (String[] sample:new String[][]{{"xx","学习"},{"xz","下载"},{"jl","交流"}}) {
            e.resetSession("example.chat");
            find(ranked(e,sample[0]),sample[1],5);
        }
        for (boolean nine:new boolean[]{false,true}) {
            e.resetSession("example.chat");
            e.t9=nine;
            e.setContext("我想");
            String keys=nine ? Engine.toT9("baifenbi") : "baifenbi";
            List<Engine.Candidate> list=ranked(e,keys);
            find(list,"百分比",1);
            check(find(list,"%",2).isSymbol(),"lost literal symbol");
            for (Engine.Candidate c:list) check(!c.text.equals("百分比你"),"spliced reply");
        }
        e.t9=false;
    }

    private static void fieldTerms(Engine e,Path models) throws IOException {
        for (boolean nine:new boolean[]{false,true}) {
            for (String py:new String[]{"chanpinluxiantu","cplxt","chanplxt"}) {
                if (nine && py.equals("chanplxt")) continue;
                e.resetSession("example.chat");
                e.t9=nine;
                String raw=nine ? Engine.toT9(py) : py;
                Engine.Candidate term=find(ranked(e,raw),"产品路线图",py.equals("chanpinluxiantu") ? 1 : 5);
                check(!term.completion && !term.corrected && term.consumed==raw.length(),"field alignment "+raw);
                check("chan'pin'lu'xian'tu".equals(e.pinyinOf(term)),"field reading");
                Engine.SelectResult result=e.selectDeferred(raw,term,false);
                check("产品路线图".equals(result.commit) && result.remaining.isEmpty(),"field commit "+raw);
            }
        }
        e.t9=false;
        e.resetSession("example.chat");
        find(ranked(e,"jiagou"),"架构",1);
        find(ranked(e,"muluyema"),"目录页码",1);
        for (String[] pair:new String[][]{{"目录页码","再对一遍"},{"产品路线","图"},{"你开心","就好"},{"汇率","是多少"}}) {
            e.resetSession("example.chat");
            e.setContext(pair[0]);
            Engine.Candidate result=find(e.predictNext(12),pair[1],5);
            check(result.prediction && result.consumed==0,"field continuation");
            e.setContext(pair[0]+"。");
            check(!e.current(result) && e.selectDeferred("",result,false).commit==null,"obsolete field continuation");
        }
        e.resetSession("example.chat");
        e.setContext("目录页码");
        Engine.Candidate tail=find(ranked(e,"zdyb"),"再对一遍",5);
        check(tail.consumed==4 && "再对一遍".equals(e.selectDeferred("zdyb",tail,false).commit),"field suffix only");
        e.resetSession("example.chat");
        Engine.Candidate stale=find(ranked(e,"cplxt"),"产品路线图",5);
        e.loadFields(null);
        check(!e.current(stale) && e.selectDeferred("cplxt",stale,false).commit==null,"field replacement invalidation");
        check(!snapshot(ranked(e,"cplxt")).contains("产品路线图/"),"optional adapter");
        try (InputStream in=Files.newInputStream(models.resolve("fields-zh.bin"))) { e.loadFields(in); }
        e.setContext("取件码目录页码");
        check(!snapshot(e.predictNext(12)).contains("再对一遍/"),"sensitive input");
        e.resetSession("example.chat");
        e.offerStarters=false;
        String starters=snapshot(ranked(e,"cplxt"));
        e.loadFields(null);
        check(starters.equals(snapshot(ranked(e,"cplxt"))),"starters disabled");
        try (InputStream in=Files.newInputStream(models.resolve("fields-zh.bin"))) { e.loadFields(in); }
        e.offerStarters=true;
        e.offerNext=false;
        e.setContext("目录页码");
        // A typed code still has context-independent conversions, even
        // with next-word suggestions disabled. Only forbid the extra tail.
        boolean before=snapshot(ranked(e,"zdyb")).contains("再对一遍/");
        e.loadFields(null);
        check(before==snapshot(ranked(e,"zdyb")).contains("再对一遍/"),"context-only conversion after opt-out");
        try (InputStream in=Files.newInputStream(models.resolve("fields-zh.bin"))) { e.loadFields(in); }
        check(e.predictNext(12).isEmpty(),"next disabled");
        e.offerNext=true;
        e.resetSession("example.chat");
    }

    private static void switches(Engine e,Path models) throws IOException {
        e.resetSession("example.chat");
        e.setContext("我想");
        String exact=snapshot(ranked(e,"baifenbi"));
        e.enhanceIncomplete=false;
        check(exact.equals(snapshot(ranked(e,"baifenbi"))),"exact spelling depends on incomplete switch");
        e.enhanceIncomplete=true;
        e.resetSession("example.chat");
        String code="wzaidtshang";
        // The first choice already exists in the ordinary lattice. The
        // alternative here is generated by the mixed-spelling model.
        Engine.Candidate c=find(ranked(e,code),"我在电梯上",5);
        check(e.selectDeferred("wzaidtxiang",c,true).commit==null,"changed keys");
        e.setContext("今天");
        check(!e.current(c) && e.selectDeferred(code,c,true).commit==null,"changed context");
        e.resetSession("example.chat");
        c=find(ranked(e,"wozaiditie"),"我在地铁上",5);
        e.preferChat=false;
        check(!e.current(c),"stale chat switch");
        for (boolean privacy:new boolean[]{false,true}) {
            e.privacy=privacy;
            e.preferChat=privacy;
            String[] samples={"wzaidtshang","wozaiditie","cplxt","muluyema","hbl","dwyh","ddw","zh","sh","ch","baifenbi"};
            String[] before=new String[samples.length];
            for (int i=0;i<samples.length;i++) before[i]=snapshot(ranked(e,samples[i]));
            e.loadDialogue(null);
            e.loadFields(null);
            e.loadSegments(null);
            e.loadContinuations(null);
            for (int i=0;i<samples.length;i++)
                check(before[i].equals(snapshot(ranked(e,samples[i]))),"bypass "+samples[i]);
            try (InputStream in=Files.newInputStream(models.resolve("dialogue-zh.bin"))) { e.loadDialogue(in); }
            try (InputStream in=Files.newInputStream(models.resolve("fields-zh.bin"))) { e.loadFields(in); }
            try (InputStream in=Files.newInputStream(models.resolve("dialogue-split.onnx"))) { e.loadSegments(in); }
            try (InputStream in=Files.newInputStream(models.resolve("dialogue-next.bin"))) { e.loadContinuations(in); }
        }
        check(e.predictNext(12).isEmpty(),"private predictions");
        int count=e.user.recordCount();
        e.acknowledge(e.selectDeferred(code,ranked(e,code).get(0),true));
        check(e.user.recordCount()==count,"private learning");
        e.privacy=false;
        e.resetSession("example.chat");
        c=find(ranked(e,code),"我在电梯上",5);
        Engine.SelectResult r=e.selectDeferred(code,c,true);
        check("我在电梯上".equals(r.commit) && e.user.recordCount()==count,"early learning");
        e.acknowledge(r);
        check(e.user.recordCount()==count+1,"missing confirmation");
    }

    private static boolean containsReading(ExactWords words,String code,boolean nine,String text) {
        for (ExactWords.Hit hit:words.lookup(code,nine)) if (text.equals(hit.text)) return true;
        return false;
    }

    private static void exactWords(Engine e,Path dir) throws IOException {
        Path file=dir.resolve("exact-zh.bin");
        try (InputStream in=Files.newInputStream(file)) {
            ExactWords words=DecoderBackend.open(in);
            check(containsReading(words,"5824",true,"鸬鹚") && containsReading(words,"5824",true,"屡次"),
                    "shared keypad bucket");
            for (String key:new String[]{"luci","lu'ci","lu'24","5824","58'24","luci'"}) {
                check(containsReading(words,key,true,"鸬鹚"),"missing reading "+key);
            }
            for (String key:new String[]{"lvci","lv'24","l'uci","582'4","lu''ci","lc","lucia"}) {
                check(!containsReading(words,key,true,"鸬鹚"),"false reading "+key);
            }
            check(containsReading(words,"xi'an",false,"西安") && !containsReading(words,"x'ian",false,"西安"),
                    "manual boundary");
            check(containsReading(words,"luewei",false,"略微") && containsReading(words,"lvewei",false,"略微"),
                    "normalized umlaut");
            java.util.Map<String,Short> syllables = new java.util.HashMap<>();
            for (String part : new String[]{"bu", "dao", "diao", "yi", "yong"})
                syllables.put(part, (short) syllables.size());
            for (String code : new String[]{"ybdiaoy", "ybdyong", "ybudiaoy"}) {
                ExactWords.Hit hit = words.mixed(code, syllables).stream()
                        .filter(h -> h.text.equals("异步调用")).findFirst().orElse(null);
                check(hit != null && hit.reading.equals("yi bu diao yong")
                        && hit.omitted == (code.equals("ybudiaoy") ? 2 : 3), "mixed syllables " + code);
            }
            for (String code : new String[]{"ybdaoy", "yb'diaoy", "ybdi8oy", "异bdiaoy", "yibudiaoyong", "ybdy"})
                check(words.mixed(code, syllables).stream().noneMatch(h -> h.text.equals("异步调用")),
                        "false mixed reading " + code);
            String[] cuts={"yi","dao","su","zhu","she"};
            ExactWords.Hit pair=words.compounds("yidaosuzhushe",false,cuts,"已到速注射",Collections.emptySet()).get(0);
            check(pair!=null && pair.text.equals("胰岛素注射") && pair.reading.equals("yi dao su/zhu she"),
                    "compound reading");
            java.util.List<ExactWords.Hit> other=words.compounds("yidaosuzhushe",false,cuts,pair.text,Collections.emptySet());
            check(other.isEmpty() || !other.get(0).supported,"displaced an attested pair");
            for (ExactWords.Hit h:other) check(!h.text.equals(pair.text),"duplicated an attested pair");
            check(words.compounds("yidaosu'zhushe",false,cuts,"已到速注射",Collections.emptySet()).isEmpty(),"manual split joined");
        }
        byte[] bytes=Files.readAllBytes(file);
        reject(e::loadExact,Arrays.copyOf(bytes,bytes.length-1));
        bytes[bytes.length-1]^=1;
        reject(e::loadExact,bytes);
        bytes[bytes.length-2]=bytes[bytes.length-1]=(byte)255;
        CRC32 crc=new CRC32();
        crc.update(bytes,12,bytes.length-12);
        for (int i=0;i<4;i++) bytes[8+i]=(byte)(crc.getValue()>>>(8*(3-i)));
        reject(e::loadExact,bytes);
        int learned=e.user.recordCount();
        for (String[] word:new String[][]{{"yuyinzhuanwenzi","语音转文字","yu'yin'zhuan'wen'zi"},
                {"ningmengsuanna","柠檬酸钠","ning'meng'suan'na"},{"yibudiaoyong","异步调用","yi'bu'diao'yong"},
                {"5824","鸬鹚","lu'ci"}}) {
            String code=word[0];
            e.t9=Character.isDigit(code.charAt(0));
            e.resetSession("exact."+code);
            int limit=e.t9 ? 100 : 9;
            find(e.query(code,false),word[1],limit);
            Engine.Candidate pick=find(ranked(e,code),word[1],limit);
            check(pick.consumed==code.length() && word[2].equals(e.pinyinOf(pick)) && e.current(pick),
                    "wrong attested reading "+word[1]);
            Engine.SelectResult result=e.select(code,pick,false);
            check(word[1].equals(result.commit) && result.remaining.isEmpty(),"whole selection "+word[1]);
        }
        e.t9=false;
        String code="ningmengsuanna", text="柠檬酸钠";
        String suffix="yongwanle", raw=code+suffix;
        for (boolean deferred:new boolean[]{false,true}) {
            e.resetSession("exact.prefix");
            Engine.Candidate prefix=find(deferred ? ranked(e,raw) : e.query(raw,false),text,11);
            check(prefix.consumed==code.length() && e.current(prefix),"prefix cut");
            check(e.selectDeferred(raw+"a",prefix,false).remaining.equals(raw+"a")
                    && e.pendingText().isEmpty(),"accepted stale long input");
            Engine.SelectResult part=e.selectDeferred(raw,prefix,false);
            check(part.commit==null && suffix.equals(part.remaining) && e.pendingText().equals(text),
                    "long-tail word swallowed raw suffix");
            Engine.Candidate tail=find(ranked(e,suffix),"用完了",9);
            e.undoPendingPick();
            check(e.pendingText().isEmpty() && !e.current(tail),"stale selection after undo");
            prefix=find(ranked(e,raw),text,11);
            part=e.selectDeferred(raw,prefix,false);
            tail=find(ranked(e,part.remaining),"用完了",9);
            Engine.SelectResult whole=e.selectDeferred(part.remaining,tail,false);
            check((text+"用完了").equals(whole.commit) && whole.remaining.isEmpty(),"prefix + suffix");
        }
        e.resetSession("exact.stale");
        Engine.Candidate old=find(ranked(e,code),text,9);
        check(e.select(code+"a",old,false).commit==null,"stale input");
        e.loadExact(null);
        check(!e.current(old) && e.select(code,old,false).commit==null,"unloaded index");
        try (InputStream in=Files.newInputStream(file)) { e.loadExact(in); }
        Set<String> previous=WordPack.suppressedWords;
        try {
            WordPack.suppressedWords=Collections.singleton(text);
            for (Engine.Candidate c:ranked(e,code)) check(!text.equals(c.text),"suppressed word returned");
        } finally { WordPack.suppressedWords=previous; }
        e.privacy=true;
        Engine.Candidate pick=find(e.query(code,false),text,9);
        check(text.equals(e.select(code,pick,true).commit) && learned==e.user.recordCount(),"private selection");
        e.privacy=false;
        e.resetSession("example.chat");
    }

    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args[1]);
        Engine e=PredictionEval.load(new String[]{args[0],"",args[1]});
        try {
            corrupt(e,dir);
            exactWords(e,dir);
            conversions(e);
            inContext(e);
            finalPaths(e);
            prefixChoices(e);
            commonPrefixes(e);
            completions(e);
            brief(e);
            fieldTerms(e,dir);
            switches(e,dir);
        } finally { e.loadDaily(null); e.neural.close(); }
        System.out.println("DialogueModelTest passed "+checks+" checks");
    }
}
