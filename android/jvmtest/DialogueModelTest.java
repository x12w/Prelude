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
            String[] samples={"wzaidtshang","wozaiditie","hbl","dwyh","ddw","zh","sh","ch","baifenbi"};
            String[] before=new String[samples.length];
            for (int i=0;i<samples.length;i++) before[i]=snapshot(ranked(e,samples[i]));
            e.loadDialogue(null);
            e.loadSegments(null);
            e.loadContinuations(null);
            for (int i=0;i<samples.length;i++)
                check(before[i].equals(snapshot(ranked(e,samples[i]))),"bypass "+samples[i]);
            try (InputStream in=Files.newInputStream(models.resolve("dialogue-zh.bin"))) { e.loadDialogue(in); }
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

    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args[1]);
        Engine e=PredictionEval.load(new String[]{args[0],"",args[1]});
        try {
            corrupt(e,dir);
            conversions(e);
            inContext(e);
            completions(e);
            brief(e);
            switches(e,dir);
        } finally { e.loadDaily(null); e.neural.close(); }
        System.out.println("DialogueModelTest passed "+checks+" checks");
    }
}
