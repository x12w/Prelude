package com.shurufa.ime;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.util.*;
import static com.shurufa.ime.RecordArchive.*;

/** Synthetic fixtures only. Crosses the same encryption, merge and disk boundaries as Android. */
final class RecordTransferTests {
    private static int checks;
    private static final char[] PASSWORD="备份 passphrase 한글 🌿".toCharArray();
    private static final String MULTI="下午好\t다음\r\nH\t不会被拆行\nX\\n🎈";
    private static final long TIME=1700000000000L;
    private static void check(boolean ok,String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }
    private interface Operation { void run() throws Exception; }
    private static void reject(String label,Operation op) throws Exception {
        try { op.run(); } catch (IOException | GeneralSecurityException expected) { checks++; return; }
        throw new AssertionError("accepted "+label);
    }
    private static byte[] body(RecordArchive data) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        data.encode(new DataOutputStream(bytes));
        return bytes.toByteArray();
    }
    private static RecordArchive sample(File base) throws Exception {
        UserModel u=new UserModel();
        EnglishEngine en=new EnglishEngine();
        ReviewHistory.Row a=u.learnSentence("你好","ni hao",null);
        ReviewHistory.Row b=u.learnSentence("明天见","ming tian/jian",a);
        u.learnSentence("你好","ni hao",b);
        u.learnSentence(MULTI,"");
        u.learnWord("上文","来自","应用名",TIME/1000);
        u.putPhrase("星河工坊","xing he gong fang");
        u.learnWord("来自","星河工坊","应用名",TIME/1000);
        u.learnWord(null,"星河工坊","",TIME/1000);
        check(u.updateReviewed(new File(base,"source"),Arrays.asList(a,b),true,0,TIME),"source consent");
        en.learn("hiddencontext","can't"); en.learn(null,"hello");
        RecordArchive data=RecordTransfer.snapshot(u,en,ALL);
        check(data.history.size()==4 && data.chinese.size()==2 && data.english.size()==2,"all three tabs");
        check(RecordTransfer.snapshot(u,en,HISTORY).sections()==HISTORY
                && RecordTransfer.snapshot(u,en,ENGLISH).sections()==ENGLISH
                && RecordTransfer.snapshot(u,en,CHINESE).sections()==CHINESE,"section selection");
        check(data.chinese.get("星河工坊").count==2 && data.chinese.get("星河工坊").last==TIME/1000,
                "word count and last update preserved");
        return data;
    }

    private static RecordArchive crypto(RecordArchive data) throws Exception {
        check(password(PASSWORD) && !password("too few".toCharArray()) && !password("         ".toCharArray())
                && !password(new char[129]) && !password("1234567\ud800".toCharArray()),"password validation");
        check(password(String.join("",Collections.nCopies(128,"🌿")).toCharArray())
                && !password(String.join("",Collections.nCopies(129,"🌿")).toCharArray()),"passphrase size in code points");
        byte[] raw=body(data);
        String readable=new String(raw,StandardCharsets.UTF_8);
        check(!readable.contains("hiddencontext") && !readable.contains("应用名") && !readable.contains("上文"),
                "no app or surrounding context");
        byte[] a=data.seal(PASSWORD),b=data.seal(PASSWORD);
        check(!Arrays.equals(a,b) && !new String(a,StandardCharsets.UTF_8).contains("星河工坊"),"randomized encryption");
        RecordArchive restored=open(new ByteArrayInputStream(a),PASSWORD);
        check(restored.sections()==ALL && Arrays.equals(body(restored),raw),"authenticated round trip");
        for (ReviewHistory.Row r:restored.history) check(!r.approved() && r.approvedAt==0,"authorization not exported");
        check(restored.history.get(1).follows && restored.history.get(1).reading.equals("ming tian/jian")
                && restored.history.get(3).text.equals(MULTI),"preserve adjacency, boundaries and multiline UTF-8");
        reject("wrong password",()->open(new ByteArrayInputStream(a),"其他备份密码不匹配".toCharArray()));
        for (int index:new int[]{0,5,21,40,a.length-1}) {
            byte[] damaged=a.clone();
            damaged[index]^=3;
            reject("tamper "+index,()->open(new ByteArrayInputStream(damaged),PASSWORD));
        }
        for (int length:new int[]{0,4,35,36,a.length-1,a.length+1})
            reject("truncation or trailing data",()->open(new ByteArrayInputStream(Arrays.copyOf(a,length)),PASSWORD));
        byte[] giant=Arrays.copyOf(a,36);
        ByteBuffer.wrap(giant).putInt(32,Integer.MAX_VALUE);
        reject("oversized header",()->open(new ByteArrayInputStream(giant),PASSWORD));
        for (int i=0;i<raw.length;i++) {
            byte[] shortFile=Arrays.copyOf(raw,i);
            reject("partial body",()->decode(shortFile));
        }
        reject("trailing payload",()->decode(Arrays.copyOf(raw,raw.length+1)));
        byte[] invalid=raw.clone(); invalid[8]=(byte)0xff;
        reject("bad UTF-8",()->decode(invalid));
        byte[] empty=new byte[12];
        reject("empty",()->decode(empty));
        for (int index:new int[]{0,4,8}) {
            byte[] corrupt=empty.clone();
            ByteBuffer.wrap(corrupt).putInt(index,Integer.MAX_VALUE);
            reject("out of range count",()->decode(corrupt));
        }
        RecordArchive bad=new RecordArchive();
        bad.english.put("hello\tH",1d);
        reject("record injection",()->body(bad));
        for (String wrong:new String[]{"안녕하세요","你好","hello world","🐖","'"}) {
            bad.english.clear();
            bad.english.put(wrong,1d);
            reject("incompatible data in English frequencies",()->body(bad));
        }
        bad.english.clear();
        for (double count:new double[]{Double.NaN,Double.POSITIVE_INFINITY,0,-4,1e20}) {
            bad.english.put("hello",count);
            reject("count",()->body(bad));
        }
        bad.english.clear();
        bad.chinese.put("你好",new Word(1,0,"ni broken"));
        reject("invalid reading",()->body(bad));
        bad.chinese.clear();
        bad.history.add(new ReviewHistory.Row(String.join("",Collections.nCopies(65537,"a")),"",0));
        reject("item length",()->body(bad));
        bad.history.clear();
        for (int i=0;i<MAX_HISTORY;i++) bad.history.add(new ReviewHistory.Row("句子"+i,"",0));
        check(decode(body(bad)).history.size()==MAX_HISTORY,"full history");
        bad.history.add(bad.history.get(0));
        reject("history overflow",()->body(bad));
        return restored;
    }

    private static void merge(File dir,RecordArchive data) throws Exception {
        File uf=new File(dir,"user.tsv"),ef=new File(dir,"en.tsv");
        RecordTransfer disk=new RecordTransfer(uf,ef);
        UserModel u=new UserModel(); EnglishEngine en=new EnglishEngine();
        Engine engine=new Engine(u);
        String lexicon="行\txing\t600\n合\the\t400\n工\tgong\t200\n方\tfang\t100\n";
        engine.load(new ByteArrayInputStream(lexicon.getBytes(StandardCharsets.UTF_8)),
                new ByteArrayInputStream(new byte[0]));
        String typed="xinghegongfang";
        check(engine.query(typed).stream().noneMatch(c->c.text.equals("星河工坊")),"fresh query");
        ReviewHistory.Row local=u.learnSentence("本地内容","ben di nei rong",null);
        u.learnWord(null,"来自",null,TIME/1000+1234);
        check(u.updateReviewed(uf,Collections.singletonList(local),true,0,TIME+123),"local approval");
        en.learn(null,"hello"); en.learn(null,"hello"); en.save(ef);
        byte[] before=Files.readAllBytes(uf.toPath());
        RecordTransfer.Plan plan=RecordTransfer.preview(u,en,data);
        check(plan.additions.history.size()==4 && plan.skipped(CHINESE)==1 && plan.skipped(ENGLISH)==1,"preview");
        check(Arrays.equals(before,Files.readAllBytes(uf.toPath())) && u.records().size()==1,"preview writes nothing");
        reject("no selection",()->disk.apply(u,en,plan,0));
        check(disk.apply(u,en,plan,ALL)==6,"merged count");
        check(engine.query(typed).stream().anyMatch(c->c.text.equals("星河工坊")) && engine.userEntryCount()==1,
                "previously queried phrase is immediately available in the live IME");
        engine.privacy=true;
        check(engine.query(typed).stream().noneMatch(c->c.text.equals("星河工坊")),"private mode hides imported phrase");
        engine.privacy=false;
        check(u.reviewed().selected.size()==1 && u.reviewed().selected.get(0).text.equals("本地内容")
                && u.reviewed().trainedAt==TIME+123,"preserve local consent and schedule");
        check(u.records().get(0).text.equals("本地内容") && !u.records().get(0).follows
                && u.records().get(1).text.equals(MULTI) && u.records().get(2).text.equals("你好")
                && u.records().get(4).text.equals("你好"),"order, duplicates, no cross-device adjacency");
        RecordArchive after=RecordTransfer.snapshot(u,en,ALL);
        check(after.english.get("hello")==2 && after.chinese.get("来自").last==TIME/1000+1234
                && after.chinese.get("星河工坊").reading.equals("xing he gong fang"),"local word wins");
        check(RecordTransfer.preview(u,en,data).additions.sections()==0,"idempotent import");
        reject("stale repeated import",()->disk.apply(u,en,plan,ALL));
        UserModel loaded=new UserModel(); loaded.load(uf);
        EnglishEngine words=new EnglishEngine(); words.loadUser(ef);
        check(Arrays.equals(body(after),body(RecordTransfer.snapshot(loaded,words,ALL)))
                && loaded.reviewed().selected.size()==1 && loaded.reviewed().trainedAt==TIME+123,"state after restart");
        check(loaded.updateReviewed(uf,Arrays.asList(loaded.records().get(3),loaded.records().get(4)),true,0,TIME+1000)
                && loaded.reviewed().preceding.size()==1,"training requires fresh review, preserves adjacency");

        u.forgetWord("星河工坊");
        check(engine.query(typed).stream().noneMatch(c->c.text.equals("星河工坊")) && engine.userEntryCount()==0,
                "forget removes imported live candidate");

        UserModel u2=new UserModel(); EnglishEngine en2=new EnglishEngine();
        RecordTransfer filtered=new RecordTransfer(new File(dir,"only"),new File(dir,"omitted"));
        u2.learnSentence("明天见","ming tian/jian");
        RecordTransfer.Plan history=RecordTransfer.preview(u2,en2,data);
        check(history.skipped(HISTORY)==1 && !history.additions.history.get(1).follows,"skip breaks adjacency");
        filtered.apply(u2,en2,history,HISTORY);
        check(!new File(dir,"omitted").exists() && !u2.knows("来自") && !en2.hasUserWord("hello")
                && u2.reviewed().selected.isEmpty(),"history-only never grants or learns");
        u2.clear();
        u2.maxHistory=3; u2.learnSentence("你好","ni hao");
        history=RecordTransfer.preview(u2,en2,data);
        check(history.additions.history.size()==2 && history.overLimit==1,"remaining capacity, repeat multiplicity");
        filtered.apply(u2,en2,history,HISTORY);
        check(u2.records().size()==3 && u2.records().get(0).text.equals("你好")
                && u2.records().get(1).text.equals(MULTI),"preserve local under capacity");
        RecordTransfer.Plan capped=RecordTransfer.preview(u2,en2,data);
        check(capped.additions.history.isEmpty() && capped.overLimit==1,"cannot evict local rows");
        filtered.apply(u2,en2,capped,ENGLISH);
        check(en2.hasUserWord("hello") && !u2.knows("来自") && u2.records().size()==3,"English only");
        RecordTransfer.Plan changed=RecordTransfer.preview(u2,en2,data);
        u2.learnWord(null,"来自",null,TIME/1000);
        reject("stale preview after local change",()->filtered.apply(u2,en2,changed,CHINESE));
        check(!u2.knows("星河工坊"),"stale preview publishes nothing");
    }

    private static void rollback(File dir,RecordArchive data) throws Exception {
        File uFile=new File(dir,"original.tsv");
        File eFile=new File(dir,"second.tsv") {
            @Override public boolean isFile() { return true; } // preflight succeeds, actual rename fails
        };
        RecordTransfer disk=new RecordTransfer(uFile,eFile);
        UserModel u=new UserModel();
        u.learnSentence("原记录",""); u.save(uFile);
        byte[] original=Files.readAllBytes(uFile.toPath());
        // Simulate a provider/storage failure after both files were staged, at the final rename.
        if (!eFile.mkdir()) throw new AssertionError();
        EnglishEngine blocked=new EnglishEngine();
        RecordTransfer.Plan plan=RecordTransfer.preview(u,blocked,data);
        reject("second file cannot be replaced",()->disk.apply(u,blocked,plan,ALL));
        check(Arrays.equals(original,Files.readAllBytes(uFile.toPath())) && u.records().size()==1
                && !u.knows("来自") && !blocked.hasUserWord("hello"),"failure rolls back disk and memory");
        check(eFile.delete(),"remove synthetic obstacle");
        // Simulate process death before first rename, after it, then after the final commit.
        Path old=Paths.get(uFile+".before"), english=Paths.get(eFile+".incoming"), user=Paths.get(uFile+".incoming");
        Files.write(english,new byte[]{1}); Files.write(user,new byte[]{2});
        disk.recover();
        check(!Files.exists(english) && !Files.exists(user) && Arrays.equals(original,Files.readAllBytes(uFile.toPath())),
                "pre-commit cleanup");
        Files.move(uFile.toPath(),old);
        Files.write(uFile.toPath(),new byte[]{1,2}); Files.write(english,new byte[]{3});
        disk.recover();
        check(!Files.exists(english) && !Files.exists(old) && Arrays.equals(original,Files.readAllBytes(uFile.toPath())),
                "restart rolls back interrupted first rename");
        Files.write(old,new byte[]{1,2}); Files.write(eFile.toPath(),new byte[]{4});
        disk.recover(); disk.recover();
        check(!Files.exists(old) && Files.exists(eFile.toPath()) && Arrays.equals(original,Files.readAllBytes(uFile.toPath())),
                "restart keeps committed pair");
        // An unremovable staging path must not hide, replace or truncate the active file.
        Files.createDirectory(user);
        UserModel safe=new UserModel();
        reject("cleanup failure reported",()->disk.load(safe));
        check(safe.recordCount()==1 && safe.records().get(0).text.equals("原记录")
                && Arrays.equals(original,Files.readAllBytes(uFile.toPath())),"load committed state despite cleanup failure");
        Files.delete(user);
        Files.move(uFile.toPath(),old);
        Files.createDirectory(uFile.toPath());
        Files.write(english,new byte[]{1});
        UserModel fallback=new UserModel();
        reject("rollback blocked",()->disk.load(fallback));
        check(fallback.recordCount()==1 && fallback.records().get(0).text.equals("原记录")
                && Files.exists(english) && Files.exists(old),"blocked rollback uses committed backup");
        Files.delete(uFile.toPath());
        disk.load(fallback);
        check(fallback.recordCount()==1 && !Files.exists(english) && !Files.exists(old),"retry recovery completes");
        RecordTransfer missing=new RecordTransfer(new File(dir,"missing/first"),new File(dir,"missing/second"));
        EnglishEngine pristine=new EnglishEngine();
        reject("write failure",()->missing.apply(u,pristine,RecordTransfer.preview(u,pristine,data),ALL));
        check(pristine.userWordCount()==0 && u.records().size()==1 && !u.knows("来自"),"no memory-only import");
    }

    private static byte[] atCapacity() throws Exception {
        RecordArchive data=new RecordArchive();
        for (int i=0;i<MAX_HISTORY;i++) data.history.add(new ReviewHistory.Row("测试记录🫐"+i,"",0));
        for (int i=0;i<MAX_WORDS;i++) {
            StringBuilder word=new StringBuilder("qa");
            for (int n=i;;n/=26) {
                word.append((char)('a'+n%26));
                if (n<26) break;
            }
            data.english.put(word.toString(),(double)(i+1));
            data.chinese.put("测试"+(char)(0x4e00+i/400)+(char)(0x4e00+i%400),new Word(i+1,TIME/1000,""));
        }
        return data.seal(PASSWORD);
    }

    private static void capacity(File dir) throws Exception {
        RecordArchive data=open(new ByteArrayInputStream(atCapacity()),PASSWORD);
        File english=new File(dir,"all-en");
        RecordTransfer disk=new RecordTransfer(new File(dir,"all-cn"),english);
        UserModel u=new UserModel();
        EnglishEngine en=new EnglishEngine();
        RecordTransfer.Plan plan=RecordTransfer.preview(u,en,data);
        check(plan.overLimit==0 && disk.apply(u,en,plan,ALL)==MAX_HISTORY+2*MAX_WORDS,"full merge at each limit");
        u=new UserModel();
        en=new EnglishEngine();
        disk.load(u);
        en.loadUser(english);
        check(u.recordCount()==MAX_HISTORY && u.wordCount()==MAX_WORDS && en.userWordCount()==MAX_WORDS
                && u.reviewed().selected.isEmpty() && u.records().get(0).text.equals("测试记录🫐"+(MAX_HISTORY-1)),
                "all collections survive restart without training grants");
        check(RecordTransfer.preview(u,en,data).additions.sections()==0,"full transfer is idempotent after restart");
    }

    public static void main(String[] args) throws Exception {
        File dir=new File(args[0],"records");
        if (!dir.mkdir()) throw new IOException("fresh test directory required");
        RecordArchive data=crypto(sample(dir));
        merge(dir,data);
        rollback(dir,data);
        capacity(dir);
        System.out.println("PASS "+checks+" encrypted record transfer assertions");
    }
}
