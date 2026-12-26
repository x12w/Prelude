package com.shurufa.ime;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Cutting speech at pauses, then features, tensors and decoding against the samples of a voice package. */
public final class SpeechTests {
    private static int checks;
    private static void check(boolean ok,String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    /** Answers with the number of each phrase and keeps its length and loudness. */
    static final class Script implements SpeechPhrases.Recognizer {
        final List<Integer> lengths=new ArrayList<>();
        final List<Long> loud=new ArrayList<>();
        public boolean covers(String language) { return !language.equals("xx"); }
        public void begin() { }
        public String recognize(short[] s,int from,int count,String language) {
            long n=0;
            for (int i=from;i<from+count;i++) if (Math.abs(s[i])>3000) n++;
            loud.add(n);
            lengths.add(count);
            return "w"+lengths.size();
        }
        public void cancel() { }
        public void close() { }
    }

    /** Pairs of seconds and peak level. */
    private static short[] sound(double... parts) {
        int n=0;
        for (int i=0;i<parts.length;i+=2) n+=(int)(parts[i]*16000);
        short[] out=new short[n];
        Random random=new Random(7);
        int at=0;
        for (int i=0;i<parts.length;i+=2) for (int k=(int)(parts[i]*16000);k>0;k--) out[at++]=(short)((random.nextDouble()*2-1)*parts[i+1]);
        return out;
    }

    private static List<String> play(SpeechEngine engine,short[] sound,String language) throws Exception {
        List<String> seen=new ArrayList<>();
        check(engine.start(language,""),"language");
        for (int i=0;i<sound.length;i+=SpeechEngine.BLOCK) {
            short[] block=Arrays.copyOfRange(sound,i,Math.min(sound.length,i+SpeechEngine.BLOCK));
            String text=engine.accept(block,block.length);
            if (seen.isEmpty() || !seen.get(seen.size()-1).equals(text)) seen.add(text);
        }
        seen.add(engine.finish());
        return seen;
    }

    private static long loud(short[] sound) {
        long n=0;
        for (short s:sound) if (Math.abs(s)>3000) n++;
        return n;
    }
    private static long sum(List<Long> of) { long n=0; for (long v:of) n+=v; return n; }

    private static void phrases() throws Exception {
        Script s=new Script();
        List<String> seen=play(new SpeechPhrases(s),sound(5,20),"en");
        check(s.lengths.isEmpty() && seen.equals(Arrays.asList("","")),"silence is never recognized");
        s=new Script();
        short[] one=sound(2,9000);
        seen=play(new SpeechPhrases(s),one,"en");
        check(s.lengths.equals(Arrays.asList(32000)) && seen.equals(Arrays.asList("","w1")),"short sentence stays whole");
        s=new Script();
        short[] two=sound(1.2,60,4,9000,.8,60,2,9000,1.5,60);
        seen=play(new SpeechPhrases(s),two,"en");
        check(s.lengths.size()==2 && new ArrayList<>(new LinkedHashSet<>(seen)).equals(Arrays.asList("","w1","w1 w2")),"text while speaking, no noise at the end "+s.lengths+seen);
        check(sum(s.loud)==loud(two),"no speech is lost");
        s=new Script();
        short[] pauses=sound(1,9000,.7,60,1,9000,.7,60,1,9000);
        play(new SpeechPhrases(s),pauses,"zh");
        check(sum(s.loud)==loud(pauses),"early pauses keep every sound "+s.lengths);
        s=new Script();
        short[] dip=sound(12,9000,.12,3500,20,9000,3,60);
        seen=play(new SpeechPhrases(s),dip,"zh");
        for (int n:s.lengths) check(n<=SpeechPhrases.LONGEST*SpeechPhrases.STEP+SpeechEngine.BLOCK,"phrase too long "+n);
        check(Math.abs(s.lengths.get(0)-(12*16000+960))<1000 && sum(s.loud)==loud(dip),"cut at the quietest moment "+s.lengths);
        check(seen.get(seen.size()-1).startsWith("w1 w2"),"joined");
        s=new Script();
        play(new SpeechPhrases(s),sound(.1,9000),"en");
        check(s.lengths.equals(Arrays.asList(8000)),"a tap of sound is padded");
        s=new Script();
        play(new SpeechPhrases(s),sound(.5,60,2,300),"en");
        check(s.lengths.size()==1,"a quiet voice is heard");
        check(!new SpeechPhrases(new Script()).start("xx",""),"language outside the model");
        check(SpeechPhrases.join("你好","世界","zh").equals("你好世界") && SpeechPhrases.join("用 app","ok","zh").equals("用 app ok")
                && SpeechPhrases.join("안녕","하세요","ko").equals("안녕 하세요") && SpeechPhrases.join("oui",", non","fr").equals("oui, non")
                && SpeechPhrases.join("Hola.","¿Qué?","es").equals("Hola. ¿Qué?"),"joining");
        check(SpeechModel.collapse(new int[]{0,3,3,0,3,5,5,0},0).equals(Arrays.asList(3,3,5)),"repeats and blanks");
        check(SpeechFeatures.frames(16000)==100 && SpeechFeatures.frames(124416)==778,"frame count");
    }

    /** Enough JSON for the package files, which come from the build of the model. */
    private static final class Reader0 {
        final String s; int i;
        Reader0(String s) { this.s=s; }
        void ws() { while (Character.isWhitespace(s.charAt(i))) i++; }
        Object value() {
            ws();
            char c=s.charAt(i);
            if (c=='{' || c=='[') {
                i++;
                Map<String,Object> map=new LinkedHashMap<>();
                List<Object> list=new ArrayList<>();
                for (ws();s.charAt(i)!='}' && s.charAt(i)!=']';ws()) {
                    if (s.charAt(i)==',') { i++; continue; }
                    if (c=='[') { list.add(value()); continue; }
                    String key=(String)value();
                    ws(); i++;
                    map.put(key,value());
                }
                i++;
                return c=='{' ? map : list;
            }
            if (c=='"') {
                StringBuilder b=new StringBuilder();
                for (i++;s.charAt(i)!='"';i++) {
                    if (s.charAt(i)!='\\') { b.append(s.charAt(i)); continue; }
                    char e=s.charAt(++i);
                    if (e=='u') { b.append((char)Integer.parseInt(s.substring(i+1,i+5),16)); i+=4; }
                    else b.append(e=='n' ? '\n' : e);
                }
                i++;
                return b.toString();
            }
            int from=i;
            while (i<s.length() && ",]} \r\n".indexOf(s.charAt(i))<0) i++;
            String word=s.substring(from,i);
            return word.equals("true") ? (Object)true : word.equals("false") ? (Object)false : word.equals("null") ? null
                    : word.matches("-?\\d+") ? (Object)Long.parseLong(word) : (Object)Double.parseDouble(word);
        }
    }
    private static Object json(File file) throws IOException {
        return new Reader0(new String(Files.readAllBytes(file.toPath()),"UTF-8")).value();
    }

    private static short[] wav(File file) throws IOException {
        byte[] b=Files.readAllBytes(file.toPath());
        java.nio.ByteBuffer in=java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check(in.getShort(22)==1 && in.getInt(24)==16000 && in.getShort(34)==16,"16 kHz mono "+file.getName());
        int at=12;
        while (!new String(b,at,4,"US-ASCII").equals("data")) at+=8+in.getInt(at+4)+(in.getInt(at+4)&1);
        short[] out=new short[Math.min(in.getInt(at+4),b.length-at-8)/2];
        in.position(at+8);
        in.asShortBuffer().get(out);
        return out;
    }

    private static int edits(List<Integer> a,List<Integer> b) {
        int[] row=new int[b.size()+1];
        for (int j=0;j<row.length;j++) row[j]=j;
        for (int i=1;i<=a.size();i++) {
            int corner=row[0];
            row[0]=i;
            for (int j=1;j<row.length;j++) {
                int above=row[j];
                row[j]=Math.min(Math.min(above,row[j-1])+1,corner+(a.get(i-1).equals(b.get(j-1)) ? 0 : 1));
                corner=above;
            }
        }
        return row[b.size()];
    }

    @SuppressWarnings("unchecked")
    static String pack(File directory) throws Exception {
        Map<String,Object> manifest=(Map<String,Object>)json(new File(directory,"model.json"));
        SpeechModel.Info info=new SpeechModel.Info(manifest);
        for (Object invalid:new Object[]{-1,.5,Double.NaN,Double.POSITIVE_INFINITY}) {
            Map<String,Object> bad=new HashMap<>(manifest);
            bad.put("blank",invalid);
            try { new SpeechModel.Info(bad); throw new AssertionError("blank accepted "+invalid); }
            catch (IOException expected) { checks++; }
        }
        for (List<?> codes:Arrays.asList(Collections.emptyList(),Arrays.asList("ja","ja"),Arrays.asList(1))) {
            Map<String,Object> bad=new HashMap<>(manifest);
            bad.put("languages",codes);
            try { new SpeechModel.Info(bad); throw new AssertionError("languages accepted "+codes); }
            catch (IOException expected) { checks++; }
        }
        long t=System.nanoTime();
        SpeechModel model=new SpeechModel(directory,info);
        System.out.printf("%s: opened in %d ms%n",info.id,(System.nanoTime()-t)/1000000);
        File samples=new File(directory,"samples");
        SpeechFeatures features=new SpeechFeatures(info.low,info.high);
        short[] longest=new short[0];
        String recoveryLanguage=null, recoveryText=null;
        int silent=0, referenced=0;
        try { model.best(new float[SpeechFeatures.BINS],"missing"); throw new AssertionError("unsupported language"); }
        catch (IOException expected) { checks++; }
        for (Object o:(List<Object>)json(new File(samples,"samples.json"))) {
            Map<String,Object> want=(Map<String,Object>)o;
            String name=(String)want.get("wav"), language=(String)want.get("language");
            short[] sound=wav(new File(samples,name));
            check(model.covers(language),"sample outside declared languages: "+language);
            t=System.nanoTime();
            float[] x=features.compute(sound,0,sound.length);
            long fbank=(System.nanoTime()-t)/1000000;
            check(x.length/SpeechFeatures.BINS==((Number)want.get("frames")).intValue(),name+" frames "+x.length/SpeechFeatures.BINS);
            double worst=0;
            int row=0;
            for (Object values:(List<Object>)want.get("features_first5")) {
                int bin=0;
                for (Object v:(List<Object>)values) worst=Math.max(worst,Math.abs(((Number)v).doubleValue()-x[row*SpeechFeatures.BINS+bin++]));
                row++;
            }
            check(worst<.01,name+" features differ by "+worst);
            t=System.nanoTime();
            model.begin();
            int[] best=model.best(x,language);
            long run=(System.nanoTime()-t)/1000000;
            check(best.length==((Number)want.get("out_frames")).intValue(),name+" output frames "+best.length);
            List<Integer> ids=SpeechModel.collapse(best,info.blank), wanted=new ArrayList<>();
            for (Object v:(List<Object>)want.get("ids")) wanted.add(((Number)v).intValue());
            // INT8 kernels differ between processors and between ONNX Runtime versions, which moves a few
            // close decisions, so only the features are compared exactly.
            int edits=edits(ids,wanted);
            check(edits*5<=wanted.size(),name+" ids\n"+ids+"\n"+wanted);
            String text=model.recognize(sound,0,sound.length,language);
            check(edits>0 || text.equals(want.get("text")),name+" text "+text);
            if (want.get("reference") instanceof String && !((String)want.get("reference")).trim().isEmpty()) {
                referenced++;
                if (text.trim().isEmpty()) {
                    silent++;
                    System.err.println("WARN "+name+" has a human transcript but no recognition result");
                }
            }
            if (!text.isEmpty() && sound.length>longest.length) {
                longest=sound; recoveryLanguage=language; recoveryText=text;
            }
            SpeechPhrases phrases=new SpeechPhrases(model);
            List<String> live=play(phrases,sound,language);
            System.out.printf("%s: %.1f s, features differ by %.5f, fbank %d ms, model %d ms, %d of %d symbols differ%n  whole %s%n  live  %s%n",
                    name,sound.length/16000.0,worst,fbank,run,edits,wanted.size(),text,live);
        }
        String coverage=(referenced-silent)+"/"+referenced+" samples with a human reference produced text";
        System.out.println("CTC sample coverage: "+coverage);
        check(longest.length>0,"no usable speech sample");
        // cancel() from another thread ends a long run early and leaves the model usable.
        final SpeechModel stopped=model;
        short[] minute=new short[60*16000];
        for (int i=0;i<minute.length;i++) minute[i]=longest[i%longest.length];
        model.begin();
        t=System.nanoTime();
        Thread cancel=new Thread() { public void run() { try { Thread.sleep(150); } catch (InterruptedException e) { } stopped.cancel(); } };
        float[] x=features.compute(minute,0,minute.length);
        cancel.start();
        check(model.best(x,recoveryLanguage).length==0,"cancelled");
        cancel.join();
        model.begin();
        check(recoveryText.equals(model.recognize(longest,0,longest.length,recoveryLanguage)),"same output after cancel");
        model.close();
        if (Boolean.getBoolean("speech.requireTranscript")) check(silent==0,"empty outputs: "+silent);
        return coverage;
    }

    public static void main(String[] args) throws Exception {
        phrases();
        if (args.length>0) pack(new File(args[0]));
        System.out.println("PASS "+checks+" speech runtime checks"+(args.length>0 ? "" : ", no voice package"));
    }
}
