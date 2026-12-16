package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** The same spelling with and without a matching word suggestion. No user history.
 * "recent" simulates accepted spelling immediately before this boundary. It is
 * inferred from the visible left only, not from a label or its gold segmentation.
 */
public final class DailyContextKeys {
    private static final boolean THROUGH_WORD=Boolean.getBoolean("throughWord");
    private static final boolean FIRST_ONLY=Boolean.getBoolean("firstKeysOnly");
    private final KeyboardLayout letters=new KeyboardLayout("qwerty"), english=new KeyboardLayout("english"),
            digits=new KeyboardLayout("t9");
    private final Random noise=new Random(34016812);
    private final Map<String,int[]> counts=new TreeMap<>();
    private final Engine zh;
    private final EnglishEngine en;
    private final KeyPredictor old, update;

    private DailyContextKeys(Path data,Path assets,String language,KeyPredictor old,KeyPredictor update)
            throws Exception {
        this.old=old;
        this.update=update;
        if ("zh".equals(language)) {
            zh=PredictionEval.load(new String[]{data.toString(),"-",assets.toString()});
            if (Boolean.getBoolean("firstWordOnly")) {
                // Reuse exactly the same scorer and spelling rows. Removing
                // the final table restores the preceding single-word decoder.
                byte[] links=Files.readAllBytes(assets.resolve("daily-zh-links.bin"));
                ByteBuffer dataView=ByteBuffer.wrap(links);
                if (dataView.getInt(0)!=0x504c5336) throw new IllegalStateException("expected PLS6");
                dataView.putInt(0,0x504c5335);
                zh.loadDailyLinks(new ByteArrayInputStream(links,0,links.length-26*16382));
            }
            if (Boolean.getBoolean("initialsHabit") && !Boolean.getBoolean("mixedHabit"))
                zh.initialKeyPreference=1;
            en=null;
            try (InputStream in=Files.newInputStream(assets.resolve("daily-initials.bin"))) {
                update.loadInitials(in);
            }
        } else {
            zh=null;
            en=new EnglishEngine();
            try (InputStream words=Files.newInputStream(data.resolve("en_words.tsv"));
                 InputStream pairs=Files.newInputStream(data.resolve("en_bigram.tsv"));
                 InputStream in=Files.newInputStream(assets.resolve("daily-en.bin"))) {
                en.load(words,pairs);
                en.loadDaily(in);
            }
        }
    }

    private static int rank(float[] p,int wanted) {
        int n=1;
        double total=0;
        for (int i=0;i<p.length;i++) {
            if (p[i]>p[wanted] || p[i]==p[wanted] && i<wanted) n++;
            total+=p[i];
        }
        if (!(Math.abs(total-1)<.0001)) throw new AssertionError("probability mass");
        return n;
    }

    private void measure(String name,int mode,String previous,String prefix,char letter,float[] evidence) {
        int wanted=KeyPredictor.index(mode,letter);
        float[] prior=old.next(mode,previous,prefix);
        float[] base=update.next(mode,previous,prefix);
        if (mode==KeyPredictor.ENGLISH && !prefix.isEmpty()) {
            float[] dict=en.nextLetterPrior(prefix);
            if (dict!=null) for (int i=0;i<26;i++) prior[i]=.35f*prior[i]+.65f*dict[i];
            KeyPredictor.blendEnglish(base,dict);
        }
        float[] next=KeyPredictor.withWords(base,evidence,mode,prefix.length());
        int[] count=counts.computeIfAbsent(name,k->new int[14]);
        count[0]++;
        if (next!=base) count[1]++;
        int slot=2;
        for (float[] p:new float[][]{prior,base,next}) {
            int r=rank(p,wanted);
            if (r==1) count[slot]++;
            if (r<=3) count[slot+1]++;
            slot+=2;
        }
        KeyboardLayout layout=mode==KeyPredictor.T9 ? digits : en==null ? letters : english;
        String target=layout==digits ? "T"+letter : String.valueOf(letter);
        KeyboardLayout.Box b=layout.cells.get(target);
        if (b==null) throw new AssertionError("layout");
        for (int j=0;j<6;j++) {
            int x=b.x+(int)Math.floor((.5+.24*noise.nextGaussian())*b.w);
            int y=b.y+(int)Math.floor((.5+.24*noise.nextGaussian())*b.h);
            String raw=layout.at(x,y);
            if (raw==null || !(layout==digits ? KeyboardSymbols.t9(raw) && !raw.equals("T1")
                                              : KeyboardSymbols.letter(raw))) continue;
            boolean a=target.equals(layout.correctEdge(raw,x,y,prior));
            boolean b1=target.equals(layout.correctEdge(raw,x,y,base));
            boolean c=target.equals(layout.correctEdge(raw,x,y,next));
            count[8]++;
            if (!a) count[9]++;
            if (!b1) count[10]++;
            if (!c) count[11]++;
            if (c && !b1) count[12]++;
            if (!c && b1) count[13]++;
        }
    }

    private void evaluate(String corpus,String slice,String left,String spelling,int mode,String input) {
        evaluate(corpus,slice,left,spelling,mode,input,null,-1);
    }

    private void evaluate(String corpus,String slice,String left,String spelling,int mode,String input,
                          String part,int singlePosition) {
        boolean nine=mode==KeyPredictor.T9;
        String code=spelling.replace("'","");
        if (code.isEmpty() || !code.matches("[a-z]+")) return;
        String previous;
        if (zh!=null) {
            zh.t9=nine;
            zh.setContext(left);
            String tail=left.substring(Math.max(0,left.length()-4));
            previous=zh.inferReading(tail).replace("/","").replace(" ","");
        } else {
            previous=WordContext.last(WordContext.english(left));
            previous=previous==null ? "" : previous.replace("'","");
        }
        previous=previous.substring(Math.max(0,previous.length()-12));
        if (!previous.matches("[a-z]*")) previous="";
        if (nine) { code=Engine.toT9(code); previous=Engine.toT9(previous); }
        // The diagnostic for dictionary continuations includes every
        // prefix. Number positions separately so long words cannot dominate.
        for (int at=0;at<code.length() && at<=12;at++) {
            if (singlePosition>=0) {
                if (at!=singlePosition) continue;
            } else {
                if (FIRST_ONLY && at!=0) break;
                if (!THROUGH_WORD && at>1 && at!=Math.max(2,code.length()/2)) continue;
            }
            String prefix=code.substring(0,at);
            float[] evidence=null;
            if (zh!=null) {
                List<Engine.Candidate> shown=zh.query(prefix,false);
                if (!shown.isEmpty()) evidence=zh.keyMass(shown.get(0),nine);
            } else {
                if (at==0) en.predict(left,10);
                else en.suggest(prefix,left,12);
                evidence=en.keyMass(left,prefix);
            }
            String position=part!=null ? part : THROUGH_WORD ? "key"+(at+1)
                    : at==0 ? "first" : at==1 ? "second" : "middle";
            String name=corpus+"\t"+slice+"\t"+input+"\t"+position;
            measure(name+"\tblank",mode,"",prefix,code.charAt(at),evidence);
            if (!previous.isEmpty()) measure(name+"\trecent",mode,previous,prefix,code.charAt(at),evidence);
        }
    }

    private void run(Path cases,String language) throws Exception {
        boolean continuous=Boolean.getBoolean("preedit");
        try (BufferedReader input=Files.newBufferedReader(cases.resolve(continuous ? "preedit.tsv" : language+".tsv"))) {
            String line;
            while ((line=input.readLine())!=null) {
                String[] fields=line.split("\t",-1);
                if (continuous) {
                    int at=Integer.parseInt(fields[5]);
                    if (zh==null || at<1 || at>12 || at>=fields[3].length()) throw new AssertionError();
                    evaluate(fields[0],"long",fields[1],fields[3],1,fields[2],fields[4],at);
                    if ("full".equals(fields[2]))
                        evaluate(fields[0],"long",fields[1],fields[3],3,"t9",fields[4],at);
                } else if (zh!=null) {
                    evaluate(fields[0],fields[2],fields[4],fields[6],1,"full");
                    evaluate(fields[0],fields[2],fields[4],fields[6],3,"t9");
                } else evaluate(fields[0],fields[2],fields[4],fields[6],2,"english");
            }
        }
        if (zh!=null && !continuous && !FIRST_ONLY && !THROUGH_WORD) try (BufferedReader input=Files.newBufferedReader(cases.resolve("typed.tsv"))) {
            String line;
            while ((line=input.readLine())!=null) {
                String[] fields=line.split("\t",-1);
                if (fields[1].equals("initial") || fields[1].equals("mixed"))
                    evaluate(fields[0],"long",fields[2],fields[3],1,fields[1]);
            }
        }
        System.out.println("corpus\tslice\tmode\tposition\tprevious\tn\tfused\tbefore1\tbefore3\tkeys1\tkeys3"
                +"\tafter1\tafter3\ttouches\tbefore_errors\tkeys_errors\tafter_errors\tgained\tlost\tdelta_touch_pp");
        for (Map.Entry<String,int[]> group:counts.entrySet()) {
            int[] c=group.getValue();
            if (c[11]!=c[10]-c[12]+c[13]) throw new AssertionError("touch totals");
            System.out.print(group.getKey());
            for (int i:c) System.out.print("\t"+i);
            System.out.printf(Locale.ROOT,"\t%.4f%n",100.*(c[11]-c[10])/c[8]);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=6) throw new IllegalArgumentException("data cases before.onnx after.onnx assets zh|en");
        try (KeyPredictor old=new KeyPredictor(Files.readAllBytes(Paths.get(args[2])));
             KeyPredictor update=new KeyPredictor(Files.readAllBytes(Paths.get(args[3])))) {
            DailyContextKeys probe=new DailyContextKeys(Paths.get(args[0]),Paths.get(args[4]),args[5],old,update);
            try { probe.run(Paths.get(args[1]),args[5]); }
            finally {
                if (probe.zh!=null) {
                    probe.zh.loadDaily(null);
                    probe.zh.neural.close();
                } else probe.en.loadDaily(null);
            }
        }
    }
}
