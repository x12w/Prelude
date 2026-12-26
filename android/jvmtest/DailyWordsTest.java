package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Run against the exported assets, and optionally against PyTorch parity vectors. */
public final class DailyWordsTest {
    private static int checks;
    private static void check(boolean ok,String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }

    private interface Reader { void load(byte[] data) throws IOException; }
    private static void reject(Reader r,byte[] bad) throws IOException {
        try { r.load(bad); } catch (IOException expected) { checks++; return; }
        throw new AssertionError("accepted malformed asset");
    }

    private static byte[] change(byte[] original,int offset,int value) {
        byte[] copy=original.clone();
        ByteBuffer.wrap(copy).putInt(offset,value);
        return copy;
    }

    private static void framing(Reader r,byte[] bytes) throws IOException {
        reject(r,new byte[0]);
        reject(r,change(bytes,0,0));
        reject(r,Arrays.copyOf(bytes,bytes.length-1));
        reject(r,Arrays.copyOf(bytes,bytes.length+1));
    }

    private static void parity(DailyWords model,Path file) throws IOException {
        int rows=0;
        double worst=0;
        try (BufferedReader r=Files.newBufferedReader(file)) {
            String row;
            while ((row=r.readLine())!=null) {
                int sep=row.indexOf(" | ");
                int[] ids=Arrays.stream(row.substring(0,sep).split(" ")).mapToInt(Integer::parseInt).toArray();
                String[] y=row.substring(sep+3).split(" ");
                float[] p=model.forward(ids);
                check(p!=null && p.length==y.length && ids.length==model.window,"parity dimensions");
                double sum=0;
                for (int i=0;i<y.length;i++) {
                    float expected=Float.parseFloat(y[i]);
                    double diff=Math.abs(expected-p[i]);
                    check(p[i]>=0 && p[i]<=1 && diff<=.00001+.0001*expected,"word probabilities");
                    sum+=p[i];
                    worst=Math.max(worst,diff);
                }
                check(Math.abs(1-sum)<1e-4,"normalized output");
                rows++;
            }
        }
        check(rows==16,"all reference lengths");
        System.out.println(file.getParent().getFileName()+" max_abs_error="+worst);
    }

    private static void extendedLinks(Reader load,byte[] links,int pairs,Path vectors) throws IOException {
        ByteBuffer bytes=ByteBuffer.wrap(links);
        int format=bytes.getInt();
        if (format==0x504c5336) {
            int first=links.length-16382*26;
            reject(load,change(links,0,0x504c5335)); // PLS5 has no onset table
            reject(load,change(links,first,-1));
            byte[] empty=links.clone();
            Arrays.fill(empty,empty.length-26,empty.length,(byte)0);
            reject(load,empty);
        }
        if (format>=0x504c5335) {
            int last=pairs-11;
            check(bytes.getLong(last)>1L<<56,"direct dictionary section");
            reject(load,change(links,0,0x504c5334)); // direct groups forbidden on earlier assets
            reject(load,change(links,last,0x02000000));
            reject(load,change(links,last+4,0x7fffc000)); // zero ID inside the suffix
            byte[] wrong=links.clone();
            ByteBuffer.wrap(wrong).putShort(last+8,(short)2);
            reject(load,wrong); // cannot reinterpret direct terms as neural indices
        }
        int reuse=pairs;
        for (int i=0;i<2;i++) reuse+=4+2*16384+3*bytes.getInt(reuse);
        check(bytes.getInt(reuse)==0x504c5231,"PLR1 boundary");
        reject(load,change(links,reuse,0));
        reject(load,change(links,reuse+4,~bytes.getInt(reuse+4)));
        reject(load,change(links,reuse+36,0x05000000));
        int background=reuse+36+16384;
        int dictionary=background+4*(16384+512*4+31*24+24+24+1);
        reject(load,change(links,background,Float.floatToIntBits(Float.NaN)));
        reject(load,change(links,dictionary-4,Float.floatToIntBits(Float.NEGATIVE_INFINITY)));
        reject(load,change(links,dictionary,-1));
        reject(load,change(links,dictionary,32769));
        if (bytes.getInt(dictionary)>0) {
            reject(load,change(links,dictionary+4,0)); // empty word
            reject(load,change(links,dictionary+5,0)); // BOS is not a character
            reject(load,change(links,dictionary+5,-1)); // invalid character index
        }
        if (vectors==null) return;
        DailyReuse model=new DailyReuse(
                new DataInputStream(new ByteArrayInputStream(links,reuse,dictionary-reuse)),
                Arrays.copyOfRange(links,4,36));
        int n=0;
        for (String line:Files.readAllLines(vectors)) {
            String[] cols=line.split(" ");
            int id=Integer.parseInt(cols[0]),length=Integer.parseInt(cols[1]);
            float prior=Float.parseFloat(cols[2]),peak=Float.parseFloat(cols[3]);
            double expected=Double.parseDouble(cols[4]);
            int[] history=Arrays.stream(cols,6,cols.length).mapToInt(Integer::parseInt).toArray();
            DailyReuse.Mention m=new DailyReuse.Mention();
            for (String at:cols[5].split(",")) m.add(history,Integer.parseInt(at));
            double value=model.score(history,id,length,m,prior,peak,new float[31]);
            check(Math.abs(expected-value)<.00001,"PLR1 residual parity");
            n++;
        }
        check(n==128,"all residual check vectors");
    }

    // Independent oracle: use a separate next-word call at every character.
    private static double separate(DailyWords model,int[] context,String text) {
        int n=text.length();
        double[] mass=new double[n+1];
        mass[0]=1;
        for (int i=0;i<n;i++) {
            float[] p=model.forward(Arrays.copyOf(context,context.length));
            for (int j=i+1;j<=n && j<=i+5;j++) {
                int id=model.id(text.substring(i,j));
                if (id>1) mass[j]+=mass[i]*p[id-2];
                else if (j==i+1) mass[j]+=mass[i]*Math.exp(-14);
            }
            context=Arrays.copyOf(context,context.length+1);
            context[context.length-1]=model.id(text.substring(i,i+1));
        }
        return Math.log(mass[n]);
    }

    private static void tails(DailyWords model) {
        DailyTails index=new DailyTails(model);
        int a=model.id("火"), b=model.id("车"), ab=model.id("火车");
        int abc=model.id("火车站"), bc=model.id("车站"), width=16382;
        check(Math.min(Math.min(a,b),Math.min(ab,Math.min(abc,bc)))>1,"tail dictionary");
        check(index.positions(new int[]{a,1})==1 && index.positions(new int[]{1,b})==2,
                "unknown position stops lookback");
        int[] ids={a,b};
        check(index.positions(ids)==3,"two visible characters");
        float[] rows=new float[3*width];
        rows[a-2]=.25f;
        rows[ab-2]=.5f;
        rows[abc-2]=.25f;
        rows[width+b-2]=.25f;
        rows[width+bc-2]=.75f;
        java.util.Map<String,Double> rest=index.suggest(model,ids,rows,3);
        check(rest.size()==1 && rest.containsKey("站"),"merge the same missing suffix from two cuts");
        double score=rest.get("站");
        Arrays.fill(rows,2*width,3*width,1f/width);
        check(rest.equals(index.suggest(model,ids,rows,3)),"next word does not leak into earlier states");
        rows[ab-2]=0;
        check(index.suggest(model,ids,rows,3).get("站")>score,"completed word reduces completion probability");
        DailyWords.Scores typed=model.next("我们明天去火车",false);
        check(typed!=null && typed.tail==null,"spelling search needs only the last position");
        DailyWords.Scores full=model.next("我们明天去火车");
        check(full!=null && full.tail!=null && full==model.next("我们明天去火车",false),
                "complete the cache on demand without changing the current context");
        for (String word:typed.top)
            check(Math.abs(typed.probability(word)-full.probability(word))<2.e-5,
                    "earlier readout leaves next-token logits unchanged");
    }

    private static void branchCache() {
        DailyPaths.Cache cache=new DailyPaths.Cache();
        int[] parents={-1,0,0,1,2}, counts={2,1,1,1,1};
        int[][] labels={{1,2},{3},{3},{4},{4}};
        cache.save(0,5,new int[]{0,7,8,9,9},parents,labels,counts,2,
                new float[]{1,2,3,0,4,0,5,0,6,0});
        // Interleave a smaller tree with a different leading label.
        cache.save(0,1,new int[]{0},new int[]{-1},new int[][]{{5}},new int[]{1},1,new float[]{7});
        boolean[] hits=new boolean[5];
        float[] out=new float[5];
        int[] ids={0,8,7,9,9}, one={1,1,1,1,1};
        cache.reuse(0,5,ids,parents,new int[][]{{5},{3},{3},{4},{4}},one,1,out,hits);
        check(Arrays.equals(out,new float[]{7,4,3,6,5}),"two recent trees, equal token with different parents");
        for (boolean hit:hits) check(hit,"reuse selected column after sibling reorder");
        Arrays.fill(hits,false);
        cache.reuse(0,5,ids,parents,new int[][]{{2},{3},{3},{99},{4}},one,1,out,hits);
        check(out[0]==2 && hits[0] && !hits[3] && hits[4],"missing columns require a new prediction");
        cache.clear();
        Arrays.fill(hits,false);
        cache.reuse(0,5,ids,parents,labels,counts,2,new float[10],hits);
        for (boolean hit:hits) check(!hit,"session change drops all cached branches");
    }

    private static void paths(DailyWords model) {
        String prefix="回家的机票已经买好了，明天早上请送我去";
        String[] phrases={"火车站","火车","火车站接我","机场","机场接我","机场附近","飞机场","机场接你","谢谢你","龘龘"};
        DailyWords.Scores recent=model.next(prefix);
        for (int span:new int[]{8,16,40}) {
            int[] left=new int[Math.min(span,prefix.length())];
            for (int i=0,j=prefix.length()-left.length;i<left.length;i++,j++)
                left[i]=model.id(prefix.substring(j,j+1));
            double[] joint=model.paths(prefix,phrases,span);
            check(joint!=null && joint.length==phrases.length,"branch scores available");
            for (int i=0;i<phrases.length;i++) {
                double score=separate(model,left,phrases[i]);
                check(Math.abs(joint[i]-score)<.0001,"shared prefixes agree with separate calls "+phrases[i]);
            }
            String[] changed={"今天真的好开心","机场附近","机场","火车站","机场"};
            double[] again=model.paths(prefix,changed,span);
            for (int i=1;i<changed.length;i++)
                check(Math.abs(again[i]-joint[Arrays.asList(phrases).indexOf(changed[i])])<.0001,
                        "no influence from a different sibling");
        }
        double[] start=model.paths("",phrases,16);
        check(start!=null && start.length==phrases.length,"sentence-initial path scores");
        for (int i=0;i<phrases.length;i++)
            check(Math.abs(start[i]-separate(model,new int[0],phrases[i]))<.0001,
                    "sentence-initial path agrees with separate calls "+phrases[i]);
        check(model.next(prefix)==recent,"branch queries do not replace the active cache");
        check(model.paths("你",phrases,16)==null,"short context fallback");
        check(model.paths(prefix,new String[]{"你好",""},16)==null,"empty branch");
        String[] sentences={"明天一早出发的时候记得给我打个电话吧","明天一早出发的时候记得给我发条消息"};
        check(sentences[0].length()==DailyPaths.MAX_LENGTH,"longest supported path");
        int[] history=new int[16];
        for (int i=0;i<16;i++) history[i]=model.id(prefix.substring(prefix.length()-16+i,prefix.length()-15+i));
        double[] longScores=model.paths(prefix,sentences,16);
        for (int i=0;i<sentences.length;i++)
            check(longScores!=null && Math.abs(longScores[i]-separate(model,history,sentences[i]))<.0001,
                    "long sentence uses only its own prefix");
        check(model.paths(prefix,new String[]{"你好",sentences[0]+"好"},16)==null,"long branch");
        String[] over=new String[16];
        for (int i=0;i<over.length;i++) over[i]=(char)('甲'+i)+"这是一个测试";
        check(model.paths(prefix,over,16)==null,"bounded branch work");

        // The current root may need a new word label even when a deeper
        // prefix is reusable. Compare extension, backspace, reordering and
        // a new context with independent inference for each batch.
        String[][] edits={
                {"我明天","我们明天","我们一起"},
                {"你明天","我们明天一起","我们一起去"},
                {"我们一起","我们明天","我们明天"},
                {"我明天","我们明天","我们一起"},
                {"我明天","我们明天","我们一起"},
        };
        String[] contexts={"","","","你说过","他说过"};
        double[][] reference=new double[edits.length][];
        for (int i=0;i<edits.length;i++) {
            model.clear();
            reference[i]=model.paths(contexts[i],edits[i],16);
        }
        model.clear();
        for (int i=0;i<edits.length;i++) {
            double[] got=model.paths(contexts[i],edits[i],16);
            check(got!=null && reference[i]!=null,"path edit "+i);
            for (int j=0;j<got.length;j++) {
                check(Math.abs(got[j]-reference[i][j])<.0001,"edit must not change path scores");
            }
        }
        model.clear();
    }

    private static void keyEvidence(DailyWords model,boolean zh) throws Exception {
        String word=zh ? "火车站" : "tomorrow";
        float[] p=new float[zh ? 16382 : 12286];
        check(model.id(word)>1,"test word present");
        p[model.id(word)-2]=1;
        DailyWords.Scores score=model.new Scores(p,10);
        check(model.new Scores(p,0).keyMass(null,"",false)==null,"no sentence-start evidence");
        if (zh) {
            Engine han=new Engine();
            String lexicon="火\thuo\t2\n车\tche\t3\n站\tzhan\t1\n";
            han.load(new ByteArrayInputStream(lexicon.getBytes("UTF-8")),new ByteArrayInputStream(new byte[0]));
            model.readings(han);
            consecutiveKeys(han);
            check(model.new Scores(p,1).keyMass(han,"",false)['h'-'a']==1,"one Han character");
            check(score.keyMass(han,"",false)['h'-'a']==1,"first pinyin key");
            check(score.keyMass(han,"4",true)['8'-'2']==1,"digit after first pinyin key");
            float[] both=score.keyMass(han,"h",false);
            check(both['c'-'a']>0 && both['u'-'a']>0 && both['u'-'a']+both['c'-'a']==1,
                    "full and initial branches share word mass");
            score.tail=new HashMap<>();
            score.tail.put("站",1.);
            float[] first=score.keyMass(han,"",false);
            check(first['z'-'a']>0 && first['h'-'a']==1 && score.keyMass(han,"",true)['9'-'2']>0,
                    "visible word ending also informs first key and first digit");
            score.endings.put("站火车站火车",.5);
            check(score.keyMass(han,"",false)['z'-'a']>first['z'-'a'],
                    "unknown suffix falls back to reading of first visible choice");
            check(Arrays.equals(score.keyMass(han,"h",false),both),
                    "first-key cues cannot override a typed prefix");
            score.tail.clear();
            score.endings.clear();
            check(score.keyMass(han,"",false)['z'-'a']==0 && p[model.id(word)-2]==1,
                    "no stale suffix probability");
            han.initialPreference=1;
            check(Arrays.equals(score.keyMass(han,"h",false),both),"mixed habit leaves second key unchanged");
            han.initialKeyPreference=1;
            check(score.keyMass(han,"h",false)['c'-'a']>both['c'-'a'],"abbreviation preference");
            check(score.keyMass(han,"hc",false)['z'-'a']==1,"third initial");
            check(score.keyMass(han,"huo'",false)==null,"explicit syllable boundary");
            han.enhanceIncomplete=false;
            check(score.keyMass(han,"hc",false)==null && score.keyMass(han,"h",false)['u'-'a']==1,
                    "initials switch");
            // None of the more probable terms can spell this prefix with this
            // tiny lexicon. The key decoder must still see the less likely word.
            for (int i=0;i<32;i++) p[i]=.03f;
            p[model.id(word)-2]=.001f;
            DailyWords.Scores tail=model.new Scores(p,16);
            check(!Arrays.asList(tail.top).contains(word) &&
                    tail.keyMass(han,"huoche",false)['z'-'a']==.001f,"evidence outside displayed pool");
        } else {
            float[] evidence=score.keyMass(null,"tom",false);
            check(evidence['o'-'a']==1 && evidence.length==26,"next letter after exact prefix");
            float[] prior=new float[26];
            Arrays.fill(prior,1f/26);
            float[] mix=KeyPredictor.withWords(prior,evidence,KeyPredictor.ENGLISH,3);
            double mass=0;
            for (float value:mix) mass+=value;
            check(Math.abs(mass-1)<1e-5 && mix['o'-'a']>prior['o'-'a'] &&
                    prior['o'-'a']==1f/26 && evidence['o'-'a']==1,"normalized without mutating either cache");
            int en=KeyPredictor.ENGLISH;
            check(KeyPredictor.withWords(prior,null,en,0)==prior && KeyPredictor.withWords(prior,new float[8],en,0)==prior
                    && KeyPredictor.withWords(prior,new float[26],en,0)==prior,"missing evidence keeps key prior");
            float[] weak=evidence.clone();
            weak['o'-'a']=.0001f;
            float a=KeyPredictor.withWords(prior,weak,en,1)['o'-'a'];
            check(a<.05f && a<KeyPredictor.withWords(prior,weak,en,3)['o'-'a'],"weak ambiguous prefix");
        }
    }

    // Independently enumerate every proper spelling prefix. The production
    // lookup instead uses buckets and bounded, flat arrays of letters.
    private static void allPrefixes(Path data,Path assets,boolean chinese) throws Exception {
        Engine han=null;
        if (chinese) {
            han=new Engine();
            try (InputStream lex=Files.newInputStream(data.resolve("lexicon.tsv"));
                 InputStream pairs=Files.newInputStream(data.resolve("bigram.tsv"))) { han.load(lex,pairs); }
        }
        int n=chinese ? 16382 : 12286;
        String[] words=new String[n], readings=new String[n];
        float[] p=new float[n];
        try (InputStream in=Files.newInputStream(assets.resolve(chinese ? "daily-zh.bin" : "daily-en.bin"));
             DailyWords model=new DailyWords(in,chinese)) {
            for (int i=0;i<n;i++) {
                words[i]=model.word(i+2);
                readings[i]=chinese ? han.inferReading(words[i]) : words[i];
                // Nonzero, unequal, exactly representable masses.
                p[i]=(1+i%53)/524288f;
            }
        }
        DailyLetters index=new DailyLetters(words,han);
        for (int mode=0;mode<(chinese ? 3 : 1);mode++) {
            boolean digits=mode==1, abbreviated=mode==2;
            Map<String,float[]> reference=new HashMap<>();
            for (int i=0;i<n;i++) {
                StringBuilder keys=new StringBuilder();
                for (String part:readings[i].split("[ /']+")) {
                    if (part.isEmpty()) continue;
                    for (int j=0;j<(abbreviated ? 1 : part.length());j++)
                        keys.append(digits ? Engine.t9Digit(part.charAt(j)) : part.charAt(j));
                }
                for (int j=0;j<Math.min(DailyLetters.WIDTH,keys.length());j++) {
                    float[] counts=reference.computeIfAbsent(keys.substring(0,j), k->new float[digits ? 8 : 26]);
                    counts[keys.charAt(j)-(digits ? '2' : 'a')]+=p[i];
                }
            }
            check(reference.size()>300,"prefix dictionary loaded");
            for (Map.Entry<String,float[]> entry:reference.entrySet()) {
                float[] actual=index.mass(p,entry.getKey(),digits,abbreviated ? 1 : 0);
                check(Arrays.equals(actual,entry.getValue()),"prefix projection mode "+mode+" / "+entry.getKey());
            }
            check(index.mass(p,digits ? "1" : "{",digits,0)==null &&
                    index.mass(p,"1234567890123",digits,0)==null,"invalid or overlong prefix");
        }
    }

    private static void consecutiveKeys(Engine han) {
        DailyLetters index=new DailyLetters(new String[]{"火车","火车站"},han);
        byte[] table=new byte[52];
        table['w'-'a']=(byte)255;
        table[26+'g'-'a']=(byte)255;
        float[] one={1,0};
        float[] p=index.mass(one,"huoche",false,0,table,false);
        check(Math.abs(p['w'-'a']-.16/.4001)<1e-6,"full word followed by a new onset");
        check(index.mass(one,Engine.toT9("huoche"),true,0,table,false)['9'-'2']==p['w'-'a'],
                "onset maps to the same physical digit");
        check(Math.abs(index.mass(one,"hc",false,1,table,false)['w'-'a']-.1225/.3501)<1e-6,
                "abbreviated word boundary");
        float[] ambiguous=index.mass(new float[]{.1f,.9f},"huoche",false,0,table,false);
        check(ambiguous['w'-'a']<.01f && ambiguous['z'-'a']==.9f,"protect likely in-word key");
        check(index.mass(one,"hch",false,0,table,false)==null,"no mixed spelling if disabled");
        check(index.mass(one,"hch",false,0,table,true)['e'-'a']>0,"initial then full syllable");
        check(index.mass(one,"huoc",false,0,table,true)['h'-'a']==1,"still finishing the word");
        float[] middle=index.mass(new float[]{.5f,.5f},"huochez",false,0,table,false);
        check(middle['h'-'a']>0 && middle['h'-'a']<.5f,"less certain beyond a possible boundary");
        check(index.mass(one,"huoche",false,0,null,false)['w'-'a']==0,"legacy projection");
    }

    private static void words(Path dir,boolean zh,Path vectors) throws Exception {
        String code=zh ? "zh" : "en";
        byte[] bytes=Files.readAllBytes(dir.resolve("daily-"+code+".bin"));
        Reader parse=b->{try (DailyWords ignored=new DailyWords(new ByteArrayInputStream(b),zh)) {}};
        framing(parse,bytes);
        reject(parse,change(bytes,6,Integer.MAX_VALUE));
        int net=10+ByteBuffer.wrap(bytes).getInt(6);
        reject(parse,change(bytes,net,1));
        reject(parse,change(bytes,net+4,30000));
        if (ByteBuffer.wrap(bytes).getInt(net)==RecurrentNetwork.MAGIC) {
            reject(parse,change(bytes,net+24,Float.floatToIntBits(Float.NaN)));
            reject(parse,change(bytes,net+24,0));
            reject(parse,change(bytes,net+16,999));
        } else {
            reject(parse,change(bytes,net+8,999));
            reject(parse,change(bytes,net+12,Integer.MAX_VALUE));
            reject(parse,change(bytes,net,ByteBuffer.wrap(bytes).getInt(net)==DailyAttention.LEXICAL
                    ? DailyAttention.MAGIC : DailyAttention.LEXICAL));
        }
        reject(b->{try (DailyWords ignored=new DailyWords(new ByteArrayInputStream(b),!zh)) {}},bytes);
        try (DailyWords model=new DailyWords(new ByteArrayInputStream(bytes),zh)) {
            if (vectors!=null) parity(model,vectors.resolve("words.vectors"));
            check(model.next("")==null && model.next(null)==null,"empty prefix");
            check(Arrays.equals(model.forward(new int[]{3,4,0,5}),model.forward(new int[]{5})),"BOS fence");
            check(Arrays.equals(model.forward(new int[]{-1,1000000}),model.forward(new int[]{1,1})),"invalid input IDs");
            int[] ids=new int[model.window+4];
            Arrays.fill(ids,3);
            check(Arrays.equals(model.forward(ids),model.forward(Arrays.copyOf(ids,model.window))),"bounded window");
            String context=zh ? "明天早上你有时间的话请帮我去" : "when you have a moment could you please send me";
            DailyWords.Scores scored=model.next(context);
            check(scored!=null && model.next(context)==scored && scored.top.length==32,"current context cache");
            keyEvidence(model,zh);
            check(model.cached(context)==scored && model.cached(zh ? "别的话题" : "a different question")==null,
                    "context-specific key cache");
            model.clear();
            check(model.cached(context)==null,"clear evicts key cache");
            check(model.next(context)!=scored,"retire cache");
            if (!zh) {
                model.close();
                model.close();
                check(model.next(context)==null,"closed scorer cannot be reused");
                return;
            }
            String visible="我买了火车票，明天去火车站";
            int[] history=new int[visible.length()];
            for (int i=0;i<history.length;i++) history[i]=model.id(visible.substring(i,i+1));
            long[] encoded=DailyAttention.lexicalIds(history,0,model);
            for (int i=0;i<history.length;i++) {
                long[] shortPrefix=DailyAttention.lexicalIds(Arrays.copyOf(history,i+1),0,model);
                check(Arrays.equals(Arrays.copyOf(encoded,shortPrefix.length),shortPrefix),"no lookahead");
                check(encoded[2*i+2]==history[i],"retain raw character");
            }
            check(encoded[encoded.length-1]==model.id("火车站") && model.id("火车站")>1,"longest visible suffix");
            long[] clipped=DailyAttention.lexicalIds(history,history.length-1,model);
            check(clipped.length==4 && clipped[3]==model.id("站"),"no implicit lookbehind");
            long[] gap=DailyAttention.lexicalIds(new int[]{model.id("火"),1,model.id("车")},0,model);
            check(gap[7]==model.id("车"),"unknown breaks suffix");
            if (ByteBuffer.wrap(bytes).getInt(net)==DailyAttention.PATHS) paths(model);
            else check(model.paths(context,new String[]{"你好","您好"},16)==null,"older assets keep old decoder");
            byte[] links=Files.readAllBytes(dir.resolve("daily-zh-links.bin"));
            Reader load=b->model.loadLinks(new ByteArrayInputStream(b));
            framing(load,links);
            reject(load,change(links,4,~ByteBuffer.wrap(links).getInt(4)));
            reject(load,change(links,36,Integer.MAX_VALUE));
            reject(load,change(links,40,0));
            int pairs=40+11*ByteBuffer.wrap(links).getInt(36);
            if (links.length>pairs) {
                reject(load,change(links,pairs,2000000));
                reject(load,change(links,pairs+4,1));
                reject(load,change(links,pairs+4+2*16384,0));
            }
            if (ByteBuffer.wrap(links).getInt()>=0x504c5334)
                extendedLinks(load,links,pairs,vectors==null ? null : vectors.resolve("reuse.vectors"));
            load.load(links);
            if (model.canScorePaths() && ByteBuffer.wrap(links).getInt()>=0x504c5334) tails(model);
            if (ByteBuffer.wrap(links).getInt()>=0x504c5335) {
                check(model.next("快到了再给你打").near.containsKey("电话"),"direct OOV term");
                check(!model.next("给你。打").near.containsKey("电话"),"direct prefix respects boundary");
            }
            check(model.next(context)==model.next("换了一份工作。"+context),"sentence isolation");
            check(model.next(context)==model.next("前面的内容\n"+context),"line isolation");
            if (ByteBuffer.wrap(links).getInt()>=0x504c5334) {
                String prefix="这趟航班已经取消";
                DailyWords.Scores local=model.next(context);
                check(model.earlier(prefix+"。"+context,local)!=null,"adjacent sentence eligible");
                check(model.earlier(prefix+"\n"+context,local)==null,"do not cross lines");
                check(model.earlier(prefix+"。\n"+context,local)==null,"do not bridge a line after a stop");
                check(model.earlier(prefix+"。换个话题"+context,local)==null,"explicit topic change");
                check(model.earlier(prefix+"。明天",model.next("明天"))==null,"wait for three Han characters");
                check(model.earlier(prefix+"。"+context,local)==null,"stale scores");
            }
            check(model.next(context)==model.next("前面的内容说错了"+context),"withdrawn topic");
            check(model.next(context)==model.next("不是这个而是"+context),"negated topic");
            check(model.next("测试，"+context)!=model.next(context),"comma retained");
            check(model.next("明早8点去")!=model.next("下午8点去"),"context before a time");
            check(model.next("明早8点去")==model.next("明早９点去"),"time value not in cache");
            check(model.next("等我11分钟")==model.next("等我29分钟"),"quantity value not in cache");
            check(model.next("等我1234分钟")==model.next("分钟"),"long number boundary");
            check(model.next("我们去8附近看看")==model.next("附近看看"),"unclassified number boundary");
            check(model.next("把刚改完的 PPT 发给")!=model.next("发给"),"context before inserted word");
            check(model.next("把刚改完的 PPT 发给")==model.next("把刚改完的pdf发给"),"no literal letters");
            check(model.next("把刚改完的ppt发给")==model.next("把刚改完的 Excel file 发给"),"short phrase");
            for (String left:new String[]{"文件a@b.cn","文件ab9cd","文件https://abc",
                    "文件abcdefghijklmnop","文件\nhello","文件one two three four"})
                check(model.next(left+"发给")==model.next("发给"),"opaque identifier boundary");
            check(model.next("测试。")==null && model.next("测试@")==null,"hard boundaries");
            char[] longText=new char[80];
            Arrays.fill(longText,'甲');
            check(model.next(new String(longText)).length==Engine.CONTEXT_CHARS,"bounded topic history");
            String tail=new String(longText,0,53);
            check(model.next("火车票"+tail)!=model.next("飞机票"+tail),"early topic is part of the cache key");
            model.close();
            check(model.next(context)==null,"closed Chinese model");
            reject(load,links);
        }
    }

    private static void reload(Path dir) throws Exception {
        byte[] source=Files.readAllBytes(dir.resolve("daily-en.bin"));
        EnglishEngine english=new EnglishEngine();
        java.lang.reflect.Field field=EnglishEngine.class.getDeclaredField("daily");
        field.setAccessible(true);
        english.loadDaily(new ByteArrayInputStream(source));
        DailyWords first=(DailyWords)field.get(english);
        String context="could you please help me";
        check(first.next(context)!=null,"English active");
        check(english.keyMass(context,"")!=null && english.keyMass("please help me","")==null,
                "never reuse an unrelated English key prior");
        english.privacy=true;
        check(english.keyMass(context,"")==null,"no evidence in private input");
        english.privacy=false;
        english.clearContext();
        check(english.keyMass(context,"")==null,"retired English context");
        reject(data->english.loadDaily(new ByteArrayInputStream(data)),new byte[0]);
        check(first==field.get(english) && first.next(context)!=null,"failed replacement keeps active model");
        english.loadDaily(new ByteArrayInputStream(source));
        DailyWords second=(DailyWords)field.get(english);
        check(first.next(context)==null && second.next(context)!=null,"English replacement");
        english.load(new ByteArrayInputStream("help\t2\nme\t1\n".getBytes("UTF-8")),new ByteArrayInputStream(new byte[0]));
        check(second.next(context)==null && field.get(english)==null,"dictionary-only reload releases model");
    }

    private static void history() {
        for (String text:new String[]{"alice@site.com ","https://a.b/c ","file_abc ","134abc ","#abc ","@abc ","abc."})
            check(WordContext.english(text)==null,"identifier or punctuation");
        check("please don't go".equals(WordContext.english("X@example.com Please don’t, go ")),"safe tail");
        check("hello".equals(WordContext.english("other words. Hello ")),"sentence end");
        check("there".equals(WordContext.english("hi\nthere")),"newline");
        check("yes".equals(WordContext.english("你好yes")),"script change");
        check(WordContext.words("fr","C’est déjà l’été ").equals(Arrays.asList("c'est","déjà","l'été")),"apostrophes");
        check(WordContext.words("ru","Он ушёл. Привет ").equals(Collections.singletonList("привет")),"Cyrillic");
        check(WordContext.words("ko","내일 같이 ").size()==2,"spaced Hangul");
        check(WordContext.words("ja","前。今日は晴れ").equals(Collections.singletonList("今日は晴れ")),"Japanese stop");
        check(WordContext.words("en",String.join(" ",Collections.nCopies(40,"more"))).size()==24,"English word cap");
        check(WordContext.words("de",String.join(" ",Collections.nCopies(40,"mehr"))).size()==16,"pack word cap");
    }

    private static void keys(Path dir, Path onnx) throws Exception {
        StringBuilder lex=new StringBuilder();
        for (int i=0;i<8100;i++) lex.append("a").append(i).append("\t1\n");
        lex.append("zone\t90000\n").append("zebra\t1000\n");
        EnglishEngine fallback=new EnglishEngine();
        fallback.load(new ByteArrayInputStream(lex.toString().getBytes("UTF-8")),new ByteArrayInputStream(new byte[0]));
        float[] first=fallback.nextLetterPrior("");
        check(first['z'-'a']>.7,"first key includes the end of the dictionary");
        first['z'-'a']=0;
        check(fallback.nextLetterPrior("")['z'-'a']>.7,"first-key row is private");
        check(fallback.nextLetterPrior("Z")['o'-'a']>.8,"case-insensitive second key");
        fallback.load(new ByteArrayInputStream("an\t10\n".getBytes("UTF-8")),new ByteArrayInputStream(new byte[0]));
        check(fallback.nextLetterPrior("z")==null && fallback.nextLetterPrior("")[0]>.8,"reload key table");
        try (KeyPredictor keys=new KeyPredictor(Files.readAllBytes(onnx))) {
            byte[] userFree=Files.readAllBytes(dir.resolve("daily-initials.bin"));
            Reader load=b->keys.loadInitials(new ByteArrayInputStream(b));
            framing(load,userFree);
            reject(load,change(userFree,4,1000000));
            reject(load,change(userFree,8,0));
            reject(load,change(userFree,12,1));
            byte[] empty=userFree.clone();
            Arrays.fill(empty,empty.length-26,empty.length,(byte)0);
            reject(load,empty);
            String[] prefixes={"n","zh","ch","sh","ng","ming","wo","nhj"};
            float[][] raw=new float[prefixes.length][];
            for (int i=0;i<raw.length;i++) raw[i]=keys.next(1,"",prefixes[i]);
            float[] english=keys.next(2,"","str"), numeric=keys.next(3,"","743");
            load.load(userFree);
            for (int i=0;i<raw.length;i++) {
                float[] p=keys.next(1,"",prefixes[i]);
                check(Arrays.equals(p,raw[i])==(i!=raw.length-1),"initials gate");
                double total=0;
                for (float x:p) total+=x;
                check(Math.abs(total-1)<1e-5,"key mass");
            }
            check(Arrays.equals(english,keys.next(2,"","str")) && Arrays.equals(numeric,keys.next(3,"","743")),
                    "initials restricted to letters on the pinyin keyboard");
        }
    }

    // Build an independent reference using the earlier uncompressed keys.
    // Include identical spellings, homophones and every alternate reading.
    private static void dictionaryIndex(Path data,Engine han) throws Exception {
        java.lang.reflect.Method find=Engine.class.getDeclaredMethod("findEntry",String.class,String[].class);
        find.setAccessible(true);
        HashMap<String,Integer> keys=new HashMap<>();
        HashMap<String,Long> frequency=new HashMap<>();
        long[] sums=new long[1024];
        long total=0;
        int rows=0;
        try (BufferedReader reader=Files.newBufferedReader(data.resolve("lexicon.tsv"))) {
            String line;
            while ((line=reader.readLine())!=null) {
                String[] row=line.split("\t");
                if (row.length<3 || !row[1].matches("[a-z ]+")) continue;
                int n=keys.size();
                Integer id=keys.putIfAbsent(row[0]+"|"+row[1],n);
                if (id==null) id=n;
                int found=(Integer)find.invoke(han,row[0],row[1].split(" "));
                check(found==id,"dictionary reading collision");
                if (id>=sums.length) sums=Arrays.copyOf(sums,sums.length*2);
                sums[id]+=Long.parseLong(row[2].trim());
                long best=frequency.getOrDefault(row[0],0L);
                if (sums[id]>best) {
                    total+=sums[id]-best;
                    frequency.put(row[0],sums[id]);
                }
                rows++;
            }
        }
        for (Map.Entry<String,Long> entry:frequency.entrySet())
            check(han.unigram(entry.getKey())==Math.log(entry.getValue()/(double)total),"unigram drift");
        check((Integer)find.invoke(han,"明天",new String[]{"ming","tian","a"})<0,"extra syllable");
        check((Integer)find.invoke(han,"明天",new String[]{"ming"})<0,"missing syllable");
        System.out.println("dictionary rows="+rows+" entries="+keys.size()+" words="+frequency.size());
    }

    private static void personalContext(Engine han) {
        String end="，行李已经全都收拾好了，明天早上你要是有空的话，能不能提前半个小时开车送我去";
        String train="我买了明早的火车票"+end, flight="我买了明早的飞机票"+end;
        for (int i=0;i<3;i++) {
            han.resetSession("fixture");
            han.setContext(flight);
            Engine.Candidate airport=han.predictNext(3).get(0);
            check("机场".equals(airport.text),"earlier flight");
            check("机场".equals(han.select("",airport,true,false).commit),"regular tap");
            check(han.user.wordCount()==1,"learning enabled");
            han.resetSession("fixture");
            han.setContext(train);
            check("火车站".equals(han.predictNext(3).get(0).text),"other topic after a regular tap");
        }
        // Choosing a lower-ranked word intentionally should still work.
        List<Engine.Candidate> options=han.predictNext(3);
        Engine.Candidate specified=options.get(1);
        check(specified.text.equals(han.select("",specified,true,true).commit),"explicit preference");
        han.resetSession("fixture");
        han.setContext(train);
        check(specified.text.equals(han.predictNext(3).get(0).text),"next list reflects explicit choice");
        han.reviewFirst=true;
        check("火车站".equals(han.predictNext(3).get(0).text),"review ignores immediate preferences");
        han.reviewFirst=false;
        han.user.clear();
        han.resetSession("fixture");
        han.setContext(train);
        check("火车站".equals(han.predictNext(3).get(0).text),"forget restores context");
    }

    private static void publicVocabulary(Path data,Path dir) throws Exception {
        Engine han=new Engine();
        try (InputStream lex=Files.newInputStream(data.resolve("lexicon.tsv"));
             InputStream pairs=Files.newInputStream(data.resolve("bigram.tsv"));
             InputStream words=Files.newInputStream(dir.resolve("daily-zh.bin"));
             InputStream links=Files.newInputStream(dir.resolve("daily-zh-links.bin"))) {
            han.load(lex,pairs);
            han.loadDaily(words);
            han.loadDailyLinks(links);
        }
        try {
            dictionaryIndex(data,han);
            Path partial=dir.resolve("incomplete.tsv");
            if (!Files.isRegularFile(partial)) partial=Paths.get("prediction/incomplete.tsv");
            try (InputStream in=Files.newInputStream(partial)) {
                han.incompleteRanker=IncompleteRanker.read(in,false);
            }
            han.neural=new Neural(Files.readAllBytes(dir.resolve("candidates.onnx")),
                    new String(Files.readAllBytes(data.resolve("lm/vocab.txt")),"UTF-8"));
            personalContext(han);
            han.conversation.configure(5);
            String text="今天我来得有些晚，路上又特别堵，担心你找不到这栋楼的入口，等我到了公司再给你打";
            han.setContext(text);
            Engine.Candidate choice=null;
            for (Engine.Candidate c:han.predictNext(3)) if (c.text.equals("电话")) choice=c;
            check(choice!=null && ReviewHistory.sensitive(choice.text),"offer public term, retain privacy filter");
            check("电话".equals(han.select("",choice,true).commit),"commit public term");
            for (boolean nine:new boolean[]{false,true}) {
                han.t9=nine;
                String full=nine ? Engine.toT9("dianhua") : "dianhua";
                for (int j=1;j<full.length();j++) {
                    String code=full.substring(0,j);
                    han.setContext(text);
                    List<Engine.Candidate> first=han.query(code,false);
                    List<Engine.Candidate> result=han.rerankCopy(first);
                    if (result==null) result=first;
                    check(!result.isEmpty() && !result.get(0).completion,"safe automatic choice "+code);
                    choice=null;
                    for (int k=0;k<Math.min(3,result.size());k++)
                        if ("电话".equals(result.get(k).text)) choice=result.get(k);
                    check(choice!=null && choice.consumed==j,"consistent dictionary continuation "+code);
                    check(han.nextPublicKey("电话",code,nine,false)==full.charAt(j)-(nine ? '2':'a'),
                            "project next dictionary key "+code);
                    if (j==1) {
                        check(choice.completion,"one-key continuation is tap-only");
                        han.offerCompletions=false;
                        check(han.select(code,choice,true).commit==null,"disabled tap rejected");
                        han.offerCompletions=true;
                    }
                    check("电话".equals(han.select(code,choice,true).commit),"commit typed term "+code);
                }
            }
            han.t9=false;
            check(han.nextPublicKey("电话","d",false,true)=='h'-'a'
                    && han.nextPublicKey("电话","de",false,false)<0
                    && han.nextPublicKey("电话","dianhua",false,false)<0,
                    "initials, incompatible prefix, and finished spelling");
            check(han.user.wordCount()==0 && han.user.recordCount()==0 && !han.user.isPhrase("电话")
                    && han.user.followers("打",System.currentTimeMillis()/1000).isEmpty()
                    && han.conversation.read("打",false,System.nanoTime()).gain("电话",false)==0,
                    "no personal history, phrase, pair, or recent usage for blocked forms");
            han.setContext(text);
            Engine.Candidate stale=han.predictNext(3).get(0);
            han.privacy=true;
            check(han.predictNext(3).isEmpty() && han.select("",stale,true).commit==null,"private editor");
            han.privacy=false;
            han.offerNext=false;
            check(han.predictNext(3).isEmpty(),"prediction disabled");
        } finally {
            if (han.neural!=null) han.neural.close();
            han.loadDaily(null);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=2 && args.length!=4) throw new IllegalArgumentException("assets keys.onnx [zh-work en-work]");
        Path dir=Paths.get(args[0]);
        branchCache();
        history();
        words(dir,true,args.length==4 ? Paths.get(args[2]) : null);
        words(dir,false,args.length==4 ? Paths.get(args[3]) : null);
        reload(dir);
        keys(dir,Paths.get(args[1]));
        if (System.getProperty("checkDictionary")!=null) {
            Path data=Paths.get(System.getProperty("checkDictionary"));
            try (DataInputStream in=new DataInputStream(Files.newInputStream(dir.resolve("daily-zh-links.bin")))) {
                if (in.readInt()>=0x504c5335) publicVocabulary(data,dir);
            }
            allPrefixes(data,dir,true);
            allPrefixes(data,dir,false);
        }
        System.out.println("PASS "+checks+" daily model assertions");
    }
}
