package com.shurufa.ime;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A "ctc-offline" voice package: one phrase of sound in, its text out. */
final class SpeechModel implements SpeechPhrases.Recognizer {
    /** The checked contents of model.json. */
    static final class Info {
        final String id, model, tokens, attribution;
        final int blank;
        final double low, high;
        /** Language code to the value of the "language" input, or null for a model without one. */
        final Map<String,Long> input;
        final List<String> languages=new ArrayList<>();

        Info(Map<String,Object> o) throws IOException {
            id=text(o,"id");
            if (!id.matches("[a-z0-9][a-z0-9-]{0,63}")) throw new IOException("id");
            expect(o,"format",1);
            expect(o,"sample_rate",SpeechEngine.SAMPLE_RATE);
            if (!"ctc-offline".equals(o.get("type"))) throw new IOException("type");
            Map<String,Object> f=map(o,"features");
            if (!"fbank".equals(f.get("kind")) || !"povey".equals(f.get("window")) || !"none".equals(f.get("normalize"))
                    || !Boolean.FALSE.equals(f.get("snip_edges"))) throw new IOException("features");
            expect(f,"bins",SpeechFeatures.BINS);
            expect(f,"frame_ms",25);
            expect(f,"shift_ms",10);
            expect(f,"dither",0);
            expect(f,"scale",1);
            low=number(f,"low_hz");
            high=number(f,"high_hz");
            if (low<0 || high<=low || high>SpeechEngine.SAMPLE_RATE/2) throw new IOException("band");
            blank=index(o,"blank");
            if (!(o.get("languages") instanceof List)) throw new IOException("languages");
            for (Object code:(List<?>)o.get("languages")) {
                if (!(code instanceof String) || !((String)code).matches("[a-z]{2,3}") || languages.contains(code))
                    throw new IOException("language code");
                languages.add((String)code);
            }
            if (languages.isEmpty()) throw new IOException("empty languages");
            if (o.containsKey("language_input")) {
                input=new HashMap<>();
                Map<String,Object> codes=map(o,"language_input");
                for (String code:languages) input.put(code,(long)index(codes,code));
            } else input=null;
            Map<String,Object> files=map(o,"files");
            model=file(files,"model");
            tokens=file(files,"tokens");
            attribution=o.get("attribution") instanceof String ? (String)o.get("attribution") : "";
        }

        private static void expect(Map<String,Object> o,String key,double value) throws IOException {
            if (number(o,key)!=value) throw new IOException(key);
        }
        private static double number(Map<String,Object> o,String key) throws IOException {
            if (!(o.get(key) instanceof Number)) throw new IOException(key);
            double value=((Number)o.get(key)).doubleValue();
            if (!Double.isFinite(value)) throw new IOException(key);
            return value;
        }
        private static int index(Map<String,Object> o,String key) throws IOException {
            double value=number(o,key);
            if (value<0 || value>Integer.MAX_VALUE || value!=(int)value) throw new IOException(key);
            return (int)value;
        }
        private static String text(Map<String,Object> o,String key) throws IOException {
            if (!(o.get(key) instanceof String)) throw new IOException(key);
            return (String)o.get(key);
        }
        @SuppressWarnings("unchecked")
        private static Map<String,Object> map(Map<String,Object> o,String key) throws IOException {
            if (!(o.get(key) instanceof Map)) throw new IOException(key);
            return (Map<String,Object>)o.get(key);
        }
        /** A plain name inside the package directory. */
        private static String file(Map<String,Object> o,String key) throws IOException {
            String name=text(o,key);
            if (!name.matches("[A-Za-z0-9_][A-Za-z0-9._-]*")) throw new IOException(key);
            return name;
        }
    }

    private final Info info;
    private final SpeechFeatures features;
    private final String[] symbols;
    private final OrtEnvironment env=OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final Object lock=new Object();
    private OrtSession.RunOptions running;
    private boolean cancelled;

    SpeechModel(File directory,Info info) throws Exception {
        this.info=info;
        features=new SpeechFeatures(info.low,info.high);
        symbols=symbols(new File(directory,info.tokens));
        if (symbols.length<2 || info.blank>=symbols.length) throw new IOException("blank outside token table");
        try (OrtSession.SessionOptions options=new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(Math.max(1,Math.min(4,Runtime.getRuntime().availableProcessors()/2)));
            session=env.createSession(new File(directory,info.model).getPath(),options);
        }
    }

    /** Each line is "symbol number". */
    private static String[] symbols(File file) throws IOException {
        List<String> out=new ArrayList<>();
        try (BufferedReader in=new BufferedReader(new InputStreamReader(new FileInputStream(file),StandardCharsets.UTF_8))) {
            for (String line;(line=in.readLine())!=null;) {
                if (line.isEmpty()) continue;
                int cut=line.lastIndexOf(' ');
                if (cut<1 || !line.substring(cut+1).equals(String.valueOf(out.size()))) throw new IOException("tokens");
                out.add(line.substring(0,cut));
            }
        }
        return out.toArray(new String[0]);
    }

    @Override public boolean covers(String language) { return info.languages.contains(language); }

    @Override public void begin() { synchronized (lock) { cancelled=false; } }

    @Override public void cancel() {
        synchronized (lock) {
            cancelled=true;
            if (running!=null) try { running.setTerminate(true); } catch (Exception ignored) { }
        }
    }

    @Override public String recognize(short[] samples,int from,int count,String language) throws Exception {
        return text(best(features.compute(samples,from,count),language));
    }

    /** The most likely symbol of each output frame, or nothing after cancel(). */
    int[] best(float[] x,String language) throws Exception {
        if (!covers(language)) throw new IOException("unsupported speech language");
        if (x.length%SpeechFeatures.BINS!=0) throw new IOException("incomplete feature frame");
        int rows=x.length/SpeechFeatures.BINS;
        if (rows==0) return new int[0];
        Map<String,OnnxTensor> in=new HashMap<>();
        OrtSession.RunOptions options=new OrtSession.RunOptions();
        try {
            synchronized (lock) {
                if (cancelled) return new int[0];
                running=options;
            }
            in.put("x",OnnxTensor.createTensor(env,FloatBuffer.wrap(x),new long[]{1,rows,SpeechFeatures.BINS}));
            in.put("x_lens",OnnxTensor.createTensor(env,LongBuffer.wrap(new long[]{rows}),new long[]{1}));
            if (info.input!=null)
                in.put("language",OnnxTensor.createTensor(env,LongBuffer.wrap(new long[]{info.input.get(language)}),new long[]{1}));
            try (OrtSession.Result out=session.run(in,options)) {
                OnnxTensor scores=(OnnxTensor)out.get("log_probs").get();
                long[] shape=scores.getInfo().getShape();
                if (shape.length!=3 || shape[0]!=1 || shape[2]!=symbols.length) throw new IOException("log_probs");
                int width=symbols.length;
                long length=((OnnxTensor)out.get("log_probs_len").get()).getLongBuffer().get(0);
                if (length<0 || length>shape[1] || length>Integer.MAX_VALUE/width) throw new IOException("log_probs_len");
                int frames=(int)length;
                FloatBuffer p=scores.getFloatBuffer();
                int[] best=new int[frames];
                for (int t=0;t<frames;t++) for (int v=1;v<width;v++)
                    if (p.get(t*width+v)>p.get(t*width+best[t])) best[t]=v;
                return best;
            }
        } catch (ai.onnxruntime.OrtException stopped) {
            synchronized (lock) { if (cancelled) return new int[0]; }
            throw stopped;
        } finally {
            synchronized (lock) { running=null; }
            for (OnnxTensor tensor:in.values()) tensor.close();
            options.close();
        }
    }

    /** Merges repeats and drops blanks. */
    static List<Integer> collapse(int[] best,int blank) {
        List<Integer> out=new ArrayList<>();
        for (int i=0;i<best.length;i++) if (best[i]!=blank && (i==0 || best[i]!=best[i-1])) out.add(best[i]);
        return out;
    }

    private String text(int[] best) {
        StringBuilder out=new StringBuilder();
        for (int id:collapse(best,info.blank)) {
            String symbol=symbols[id];
            // Control symbols such as <unk> are not text.
            if (!symbol.matches("<.+>")) out.append(symbol);
        }
        return out.toString().replace('▁',' ').trim();
    }

    @Override public void close() { try { session.close(); } catch (Exception ignored) { } }
}
