package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Same public, untreated target positions on both source trees. No editor or personal data. */
public final class DailyReplay {
    private static final boolean OLD=Boolean.getBoolean("previous");
    private static final boolean PREFIX=!Boolean.getBoolean("noPrefix");
    private static final boolean PROBE=Boolean.getBoolean("probe");
    private static final int MAX=Integer.getInteger("window", Integer.MAX_VALUE);
    private static final String[] EMPTY={};
    private final String code;
    // The interactive inspector uses exactly the replay engine and assets.
    Engine zh;
    EnglishEngine en;
    LanguageProfile profile;
    LanguageEngine ext;
    KeyPredictor keys;
    private String id;

    DailyReplay(String code, Path data, Path assets, Path onnx, Path archive, int version) throws Exception {
        this.code=code;
        if ("zh".equals(code)) {
            if (!OLD && !Boolean.getBoolean("noDaily") && (!Files.isRegularFile(assets.resolve("daily-zh.bin"))
                    || !Boolean.getBoolean("noLinks") && !Files.isRegularFile(assets.resolve("daily-zh-links.bin"))))
                throw new IllegalArgumentException("missing daily model or table");
            zh=PredictionEval.load(new String[]{data.toString(),"",assets.toString()});
            if (Boolean.getBoolean("noTails")) {
                // Keep identical model bytes and link tables. Reflection lets
                // this harness also compile against the previous release.
                java.lang.reflect.Field daily=Engine.class.getDeclaredField("daily");
                daily.setAccessible(true);
                Object model=daily.get(zh);
                java.lang.reflect.Field tails=model.getClass().getDeclaredField("tails");
                tails.setAccessible(true);
                if (tails.get(model)==null) throw new IllegalStateException("missing word endings");
                tails.set(model,null);
            }
            if (System.getProperty("wordWindow")!=null) {
                int size=Integer.getInteger("wordWindow",0);
                if (OLD || size<1 || size>64) throw new IllegalArgumentException("wordWindow");
                Engine.class.getDeclaredField("wordContextChars").setInt(zh,size);
            }
        } else if ("en".equals(code)) {
            en=new EnglishEngine();
            try (InputStream words=Files.newInputStream(data.resolve("en_words.tsv"));
                 InputStream pairs=Files.newInputStream(data.resolve("en_bigram.tsv"))) {
                en.load(words,pairs);
            }
            load(en,assets.resolve("daily-en.bin"));
        } else {
            byte[] blob=Files.readAllBytes(archive);
            LanguageArchive pack=new LanguageArchive(code,version,LanguageArchive.digest(blob),blob);
            LanguageProfile.register(code,pack.profiles);
            profile=LanguageProfile.forCode(code).get(0);
            ext=new LanguageEngine(pack);
        }
        if (ext==null && !PROBE && !Boolean.getBoolean("noKeys"))
            keys=new KeyPredictor(Files.readAllBytes(onnx));
        if (!OLD && keys!=null && "zh".equals(code) && !Boolean.getBoolean("noInitials")) {
            try (InputStream input=Files.newInputStream(assets.resolve("daily-initials.bin"))) {
                keys.getClass().getDeclaredMethod("loadInitials",InputStream.class).invoke(keys,input);
            }
        }
    }

    private void load(Object engine,Path asset) throws Exception {
        if (OLD || Boolean.getBoolean("noDaily")) return;
        try (InputStream model=Files.newInputStream(asset)) {
            engine.getClass().getDeclaredMethod("loadDaily",InputStream.class).invoke(engine,model);
        }
    }

    private static String keys(String alphabet,float[] p) {
        if (p==null || p.length!=alphabet.length()) return "-";
        ArrayList<Integer> order=new ArrayList<>();
        for (int i=0;i<p.length;i++) if (p[i]>0) order.add(i);
        order.sort((a,b)->Float.compare(p[b],p[a]));
        StringBuilder out=new StringBuilder();
        for (int i=0;i<Math.min(3,order.size());i++) out.append(alphabet.charAt(order.get(i)));
        return out.length()==0 ? "-" : out.toString();
    }

    static void printPrediction(int row,int length,List<String> candidates,String alphabet,float[] prior) {
        System.out.println(row+"\t"+length+"\t"+String.join("  ",candidates.subList(0,Math.min(5,candidates.size())))
                +"\t"+keys(alphabet,prior));
    }

    private static int rank(List<String> top,String answer) {
        List<String> acceptable=Arrays.asList(answer.split("[|]"));
        for (int j=0;j<top.size();j++)
            if (acceptable.contains(top.get(j).toLowerCase(Locale.ROOT))) return j+1;
        return 0;
    }

    private void record(String kind,List<String> words,String answer,long begin) {
        long duration=System.nanoTime()-begin;
        int pos=rank(words,answer);
        int head=0;
        if (zh!=null) for (int j=0;j<words.size();j++) {
            if (!words.get(j).isEmpty() && words.get(j).charAt(0)==answer.charAt(0)) {
                head=j+1;
                break;
            }
        }
        System.out.println(id+"\t"+kind+"\t"+pos+"\t"+head+"\t"+duration+
            (PROBE ? "\t"+String.join("|",words.subList(0,Math.min(5,words.size()))) : ""));
    }

    private void key(String kind,float[] prior,int expected,long begin) {
        long duration=System.nanoTime()-begin;
        if (prior==null || expected<0 || expected>=prior.length) throw new AssertionError(id);
        int rank=1;
        for (int j=0;j<prior.length;j++) if (prior[j]>prior[expected] ||
                j<expected && prior[j]==prior[expected]) ++rank;
        System.out.println(id+"\t"+kind+"\t"+rank+"\t0\t"+duration);
    }

    private void chinese(String context,String target,String raw) throws Exception {
        if (Boolean.getBoolean("currentSentence")) {
            int start=context.length();
            while (start>0 && "。！？；?!;".indexOf(context.charAt(start-1))<0) start--;
            if (start==0 || start==context.length()) throw new IllegalArgumentException("missing boundary");
            Engine.class.getDeclaredField("wordContextChars").setInt(zh,context.length()-start);
        }
        if (Boolean.getBoolean("cutInsertion")) {
            int cut=context.lastIndexOf('x');
            if (cut<0) throw new IllegalArgumentException("missing English placeholder");
            // Keep every other branch's input unchanged for this comparison.
            Engine.class.getDeclaredField("wordContextChars").setInt(zh,context.length()-cut-1);
        }
        if (Boolean.getBoolean("cutQuantity")) {
            int cut=context.lastIndexOf('8');
            if (cut<0) throw new IllegalArgumentException("missing quantity placeholder");
            context=context.substring(cut+1);
        }
        if (Boolean.getBoolean("typedHistory")) {
            // Each trial starts with an empty in-memory user model. These
            // boundaries were derived from the visible prefix alone.
            zh.reviewFirst=false;
            zh.user.clear();
            zh.resetSession("fixture");
            for (String piece:context.split(" ")) zh.commitText(piece,true);
        } else {
            zh.setContext(context.substring(Math.max(0,context.length()-MAX)));
        }
        ArrayList<String> top=new ArrayList<>();
        long begin=System.nanoTime();
        for (Engine.Candidate c:zh.predictNext(12)) top.add(c.text);
        record("next",top,target,begin);
        if (!PREFIX || raw.length()<3 || PROBE) return;
        String part=raw.substring(0,(raw.length()+1)/2);
        top.clear();
        begin=System.nanoTime();
        for (Engine.Candidate c:zh.query(part))
            top.add(c.consumed==part.length() ? c.text : "");
        record("prefix",top,target,begin);
        top.clear();
        begin=System.nanoTime();
        for (Engine.Candidate c:zh.query(raw))
            top.add(c.consumed==raw.length() ? c.text : "");
        record("full",top,target,begin);
    }

    private void english(String[] history,String target,String raw) {
        String prev=OLD ? history[history.length-1] : String.join(" ",history);
        long begin=System.nanoTime();
        record("next",en.predict(prev,10),target,begin);
        if (!PREFIX || raw.length()<3 || PROBE) return;
        String part=raw.substring(0,(raw.length()+1)/2);
        begin=System.nanoTime();
        LanguageEngine.Result r=EnglishCandidates.build(en,part,prev,true,false,false,false,Collections.<String>emptyList());
        record("prefix",r.words,target,begin);
    }

    private LanguageEngine.Result predict(String[] history,String raw,boolean touch) {
        return ext.predict(profile,raw,history,Collections.<String,Integer>emptyMap(),true,false,touch);
    }

    // Re-open a Japanese editor with text rather than a sequence of accepted
    // selections. There are no spaces or gold token boundaries at this entry.
    private static String[] japaneseEditor(String[] words) throws Exception {
        String left=String.join("",words);
        if (!OLD) {
            Class<?> ctx=Class.forName("com.shurufa.ime.WordContext");
            int limit=ctx.getDeclaredField("CHARACTERS").getInt(null);
            left=left.substring(Math.max(0,left.length()-limit));
            List<?> result=(List<?>)ctx.getDeclaredMethod("words",String.class,String.class)
                    .invoke(null,"ja",left);
            return result.toArray(new String[0]);
        }
        return previousWords(left);
    }

    static String[] previousWords(String left) {
        // Frozen 0.2.1 beginLanguage() seed. The old engine only accepts
        // words of up to 24 letters from the 72-character editor prefix.
        left=left.substring(Math.max(0,left.length()-72));
        int pos=left.length();
        ArrayList<String> result=new ArrayList<>();
        while (pos>0 && result.size()<8) {
            while (pos>0 && Character.isWhitespace(left.charAt(pos-1))) pos--;
            int end=pos;
            while (pos>0 && Character.isLetter(left.charAt(pos-1))) pos--;
            if (end==pos || end-pos>24) break;
            result.add(0,left.substring(pos,end));
        }
        return result.toArray(new String[0]);
    }

    private void language(String[] history,String target,String raw,int row) {
        if (Boolean.getBoolean("firstOnly")) {
            String spelling=ScriptInput.fold(code,raw);
            if (spelling.isEmpty()) return;
            int expected=profile.letters.indexOf(Character.toLowerCase(spelling.charAt(0)));
            if (expected<0) return;
            long begin=System.nanoTime();
            LanguageEngine.Result result=ext.predict(profile,"",history,Collections.<String,Integer>emptyMap(),
                    true,false,true,true,true,!Boolean.getBoolean("keyNetOnly"));
            key("first-key",result.prior,expected,begin);
            return;
        }
        if (Boolean.getBoolean("onlyCold")) {
            String spelling=ScriptInput.fold(code,raw);
            if (spelling.length()>=3) {
                String prefix=spelling.substring(0,(spelling.length()+1)/2);
                long t=System.nanoTime();
                record("cold",predict(EMPTY,prefix,false).words,target,t);
            }
            return;
        }
        long begin=System.nanoTime();
        record("next",predict(history,"",false).words,target,begin);
        if (PROBE) return;
        String spelling=ScriptInput.fold(code,raw);
        if (!spelling.isEmpty() && !Boolean.getBoolean("noKeys")) {
            int n=Math.floorMod((row+1)*16777619+raw.hashCode(),spelling.length());
            int key=profile.letters.indexOf(Character.toLowerCase(spelling.charAt(n)));
            if (key>=0) {
                begin=System.nanoTime();
                key("key",predict(history,spelling.substring(0,n),true).prior,key,begin);
            }
        }
        if (!PREFIX || spelling.length()<3) return;
        String part=spelling.substring(0,(spelling.length()+1)/2);
        begin=System.nanoTime();
        record("prefix",predict(history,part,false).words,target,begin);
        begin=System.nanoTime();
        record("full",predict(history,spelling,false).words,target,begin);
        if (Boolean.getBoolean("cold")) {
            begin=System.nanoTime();
            record("cold",predict(EMPTY,part,false).words,target,begin);
        }
    }

    private void keys(String[] f) {
        String kind=f[2], prefix=f[4];
        int mode="english".equals(kind) ? KeyPredictor.ENGLISH :
                "t9".equals(kind) ? KeyPredictor.T9 : KeyPredictor.PINYIN;
        id=code+"\t"+f[0]+"\t"+f[1]+"\tkeys\t"+prefix.length()+"\t"+(f[3].length()>0 ? 1 : 0);
        long begin=System.nanoTime();
        float[] prob=keys.next(mode,f[3],prefix);
        int wanted=KeyPredictor.index(mode,f[5].charAt(0));
        if (mode==KeyPredictor.ENGLISH) {
            key("net",prob,wanted,begin);
            if (!prefix.isEmpty()) KeyPredictor.blendEnglish(prob,en.nextLetterPrior(prefix));
        }
        key("key-"+kind,prob,wanted,begin);
    }

    private void run(Path cases) throws Exception {
        if (!Boolean.getBoolean("onlyKeys")) try (BufferedReader lines=Files.newBufferedReader(cases.resolve(code+".tsv"))) {
            String line;
            while ((line=lines.readLine())!=null) {
                String[] f=line.split("\t",-1);
                if (f.length!=7) throw new AssertionError("expected 7 columns");
                if (Boolean.getBoolean("longOnly") && !f[2].equals("long")) continue;
                id=code+"\t"+f[0]+"\t"+f[1]+"\t"+f[2]+"\t"+f[3]+"\t"+f[5].length();
                if (zh!=null) chinese(f[4],f[5],f[6]);
                else {
                    String[] words=f[4].split(" ");
                    if (words.length>MAX) words=Arrays.copyOfRange(words,words.length-MAX,words.length);
                    if ("ja".equals(code) && Boolean.getBoolean("editor")) words=japaneseEditor(words);
                    if (en!=null) english(words,f[5],f[6]);
                    else language(words,f[5],f[6],Integer.parseInt(f[1]));
                }
            }
        }
        if (keys!=null) try (BufferedReader lines=Files.newBufferedReader(cases.resolve(code+".keys.tsv"))) {
            String line;
            while ((line=lines.readLine())!=null) keys(line.split("\t",-1));
        }
        if (keys!=null) keys.close();
        if (zh!=null) zh.neural.close();
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=7) throw new IllegalArgumentException("code cases data assets keys archive version");
        DailyReplay decoder=new DailyReplay(args[0],Paths.get(args[2]),Paths.get(args[3]),
                Paths.get(args[4]),Paths.get(args[5]),Integer.parseInt(args[6]));
        decoder.run(Paths.get(args[1]));
    }
}
