package com.shurufa.ime;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Collections;
import java.util.List;

/**
 * A bidirectional encoder over the whole abbreviation and up to eight visible
 * characters before it. The small conditional head only scores legal readings
 * of the current key. No context, hidden state or beam survives a query.
 */
final class AlignedInitials implements AutoCloseable {
    static final int MIN=4, MAX=24;
    private static final int VOCAB=4096, HISTORY=8, HIDDEN=128, SHORT=24, BEAM=8;
    private final char[] alphabet=new char[VOCAB], ids=new char[0xa000-0x4e00];
    private final int[][] letters;
    private final boolean digitsOnly;
    private final HashMap<String,Integer> keys=new HashMap<>();
    private final Head recent, older, choices;
    private final OrtEnvironment env;
    private final OrtSession session;
    private boolean failed;

    // Three small int8 tables. Dequantize only the rows actually visited.
    private static final class Head {
        final byte[] values=new byte[VOCAB*HIDDEN];
        final float[] scale=new float[VOCAB];
        Head(DataInputStream src) throws IOException {
            src.readFully(values);
            byte[] scales=new byte[VOCAB*4];
            src.readFully(scales);
            ByteBuffer.wrap(scales).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(scale);
            for (float v:scale) if (!(v>0 && v<=1)) throw new IOException("PIS1 scale");
        }
    }

    AlignedInitials(InputStream src,List<String> words,List<short[]> syllables,
                    List<String> names,int size) throws IOException {
        this(src,words,syllables,names,size,false);
    }

    // P9I1 shares the tensor shapes and character head, but rows 4096..4103
    // are the eight digits. Never interpret a letter model as this encoder.
    AlignedInitials(InputStream src,List<String> words,List<short[]> syllables,
                    List<String> names,int size,boolean digitsOnly) throws IOException {
        this.digitsOnly=digitsOnly;
        DataInputStream in=new DataInputStream(src);
        if (in.readInt()!=(digitsOnly ? 0x50394931 : 0x50495331))
            throw new IOException("initial encoder format");
        byte[] table=new byte[2*(VOCAB-1)];
        in.readFully(table);
        ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().get(alphabet,1,VOCAB-1);
        for (int i=1;i<VOCAB;i++) {
            int k=alphabet[i]-0x4e00;
            if (k<0 || k>=ids.length || ids[k]!=0) throw new IOException("PIS1 alphabet");
            ids[k]=(char)i;
        }
        recent=new Head(in);
        older=new Head(in);
        choices=new Head(in);
        int bytes=Integer.reverseBytes(in.readInt());
        if (bytes<=0 || bytes>4*1024*1024) throw new IOException("PIS1 size");
        byte[] data=new byte[bytes];
        in.readFully(data);
        if (in.read()!=-1) throw new IOException("PIS1 trailing");
        try (OrtSession.SessionOptions options=new OrtSession.SessionOptions()) {
            env=OrtEnvironment.getEnvironment();
            options.setIntraOpNumThreads(1);
            // The digit encoder sees a different length at almost every key.
            // Keep the CPU arena, without a separate memory plan per shape.
            if (digitsOnly) options.setMemoryPatternOptimization(false);
            options.addConfigEntry("session.intra_op.allow_spinning","0");
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            session=env.createSession(data,options);
            try {
                String extra=session.getMetadata().getCustomMetadata().get("prelude.spoken_rows");
                letters=index(extra,words,syllables,names,size);
            } catch (Exception | LinkageError failure) {
                session.close();
                throw failure;
            }
        } catch (Exception | LinkageError e) { throw new IOException("PIS1 network",e); }
    }

    // A key is an initial (n, 6) or an explicitly completed syllable (+ni, +64).
    // No decoder can turn a locked syllable into a sequence of abbreviations.
    private int[][] index(String extra,List<String> words,List<short[]> syllables,
                          List<String> names,int count) throws IOException {
        if (extra!=null) {
            if (digitsOnly) throw new IOException("unexpected P9I1 rows");
            String[] forms=extra.split(",",-1);
            if (forms.length!=642) throw new IOException("PIS1 phonetic rows");
            for (int i=0;i<forms.length;i++) {
                String token=forms[i];
                if ((i<8 ? !token.equals(String.valueOf((char)('2'+i)))
                        : !token.matches("\\+(?:[a-z]{1,6}|[2-9]{1,6})"))
                        || keys.put(token,26+i)!=null) throw new IOException("PIS1 phonetic key");
            }
        }
        BitSet[] ok=new BitSet[digitsOnly ? 8 : 26+keys.size()];
        for (int i=0;i<ok.length;i++) ok[i]=new BitSet(VOCAB);
        for (int i=0;i<count;i++) {
            String w=words.get(i);
            short[] py=syllables.get(i);
            if (w.length()!=1 || py.length!=1) continue;
            int id=id(w.charAt(0));
            if (id==0) continue;
            String name=names.get(py[0]);
            char initial=name.charAt(0);
            ok[digitsOnly ? Engine.t9Digit(initial)-'2' : initial-'a'].set(id);
            if (extra!=null) {
                ok[26+Engine.t9Digit(initial)-'2'].set(id);
                Integer exact=keys.get("+"+name), digits=keys.get("+"+Engine.toT9(name));
                if (exact!=null) ok[exact].set(id);
                if (digits!=null) ok[digits].set(id);
            }
        }
        int[][] choices=new int[ok.length][];
        for (int i=0;i<ok.length;i++) {
            int[] row=choices[i]=new int[ok[i].cardinality()];
            int n=0;
            for (int hit=ok[i].nextSetBit(0);hit>=0;hit=ok[i].nextSetBit(hit+1)) row[n++]=hit;
        }
        return choices;
    }

    private int id(char ch) {
        int i=ch-0x4e00;
        return i<0 || i>=ids.length ? 0 : ids[i];
    }

    static final class Result {
        final String[] text;
        final double[] score;
        Result(String[] text,double[] score) { this.text=text; this.score=score; }
    }

    boolean supportsPhonetic() { return !keys.isEmpty() && !failed; }

    synchronized Result predict(String context,String code,List<String> seeds) {
        int n=code.length();
        if (failed || n<3 || n>MAX) return null;
        boolean nine=Engine.isDigit(code.charAt(0));
        if (digitsOnly ? !nine || !context.isEmpty() : nine && keys.isEmpty()) return null;
        int[] row=new int[n];
        for (int i=0;i<n;i++) {
            int ch=nine ? code.charAt(i)-'2' : code.charAt(i)-'a';
            if (ch<0 || ch>=(nine ? 8 : 26)) return null;
            row[i]=nine && !digitsOnly ? ch+26 : ch;
        }
        return infer(context,row,seeds);
    }

    synchronized Result spell(String context,String[] syllables,boolean nine,boolean tail,List<String> seeds) {
        if (!supportsPhonetic() || syllables.length<3 || syllables.length>12) return null;
        int[] row=new int[syllables.length];
        for (int i=0;i<row.length;i++) {
            String s=syllables[i];
            if (s.isEmpty()) return null;
            if (tail && i==row.length-1) {
                char c=s.charAt(0);
                if (c<'a' || c>'z') return null;
                row[i]=nine ? 26+Engine.t9Digit(c)-'2' : c-'a';
            } else {
                Integer id=keys.get("+"+(nine ? Engine.toT9(s) : s));
                if (id==null) return null;
                row[i]=id;
            }
        }
        return infer(context,row,seeds);
    }

    boolean hasSyllable(String code) { return keys.containsKey("+"+code); }

    synchronized Result mixed(String context,KeySegments.Split split,boolean nine) {
        if (!supportsPhonetic()) return null;
        int[] row=new int[split.parts.length];
        for (int i=0;i<row.length;i++) {
            String piece=split.parts[i];
            if ((split.abbreviated & (1<<i))!=0) {
                row[i]=nine ? 26+piece.charAt(0)-'2' : piece.charAt(0)-'a';
            } else {
                Integer id=keys.get("+"+piece);
                if (id==null) return null;
                row[i]=id;
            }
        }
        return infer(context,row,Collections.<String>emptyList());
    }

    private Result infer(String context,int[] row,List<String> seeds) {
        int n=row.length, left=0;
        while (left<Math.min(HISTORY,context.length()) && id(context.charAt(context.length()-1-left))!=0) left++;
        long[] input=new long[left+n];
        for (int i=0;i<left;i++) input[i]=id(context.charAt(context.length()-left+i));
        for (int i=0;i<n;i++) {
            if (letters[row[i]].length==0) return null;
            input[left+i]=VOCAB+row[i];
        }
        try (OnnxTensor tensor=OnnxTensor.createTensor(env,LongBuffer.wrap(input),new long[]{input.length});
             OrtSession.Result outputs=session.run(Collections.singletonMap("ids",tensor))) {
            OnnxTensor a=(OnnxTensor)outputs.get(0), b=(OnnxTensor)outputs.get(1);
            if (!Arrays.equals(a.getInfo().getShape(),new long[]{input.length,VOCAB})
                    || !Arrays.equals(b.getInfo().getShape(),new long[]{input.length,HIDDEN}))
                throw new IOException("PIS1 shape");
            return decode(a.getFloatBuffer(),b.getFloatBuffer(),left,row,seeds);
        } catch (Exception | LinkageError unavailable) {
            failed=true;
            return null;
        }
    }

    private Result decode(FloatBuffer logits,FloatBuffer adjustment,int left,int[] columnsByKey,
                          List<String> seeds) throws IOException {
        int n=columnsByKey.length, live=1;
        int capacity=digitsOnly ? (n<=6 ? 16 : 24) : BEAM;
        double[] forced=new double[seeds.size()];
        int[][] tokens=new int[n+1][capacity], parent=new int[n+1][capacity];
        double[] scores=new double[capacity], next=new double[capacity];
        int[] options=new int[SHORT];
        float[] values=new float[SHORT], features=new float[HIDDEN];
        int[] history=new int[capacity+seeds.size()];
        double[] bias=new double[history.length];
        float[][] columns=new float[history.length][SHORT];
        float[] condition=new float[HIDDEN];
        for (int i=0;i<n;i++) {
            int count=0;
            for (int label:letters[columnsByKey[i]]) {
                float v=logits.get((left+i)*VOCAB+label);
                if (!Float.isFinite(v)) throw new IOException("PIS1 logit");
                if (count==SHORT && v<=values[count-1]) continue;
                int pos=Math.min(count,SHORT-1);
                while (pos>0 && values[pos-1]<v) {
                    options[pos]=options[pos-1]; values[pos]=values[pos-1]; pos--;
                }
                options[pos]=label;
                values[pos]=v;
                if (count<SHORT) count++;
            }
            adjustment.position((left+i)*HIDDEN);
            adjustment.get(condition);
            // Paths that diverged earlier can have the exact same two
            // preceding characters. Score this conditional row just once.
            int width=0, used=0;
            for (int p=0;p<live+seeds.size();p++) {
                String word=p<live ? null : seeds.get(p-live);
                int u=word==null ? tokens[i][p] : i>0 ? id(word.charAt(i-1)) : 0;
                int v=word==null ? (i>0 ? tokens[i-1][parent[i][p]] : 0) : i>1 ? id(word.charAt(i-2)) : 0;
                int key=u*VOCAB+v, slot=0;
                while (slot<used && history[slot]!=key) slot++;
                float[] column=columns[slot];
                if (slot==used) {
                    history[used++]=key;
                    float su=recent.scale[u], sv=older.scale[v];
                    for (int k=0;k<HIDDEN;k++) features[k]=Math.max(0f,condition[k]
                            +su*recent.values[u*HIDDEN+k]+sv*older.values[v*HIDDEN+k]);
                    float peak=-Float.MAX_VALUE;
                    for (int j=0;j<count;j++) {
                        int label=options[j], row=label*HIDDEN;
                        float dot=0;
                        for (int k=0;k<HIDDEN;k++) dot+=features[k]*choices.values[row+k];
                        float val=values[j]+dot*choices.scale[label];
                        column[j]=val;
                        peak=Math.max(peak,val);
                    }
                    double sum=0;
                    for (int j=0;j<count;j++) sum+=Math.exp(column[j]-peak);
                    bias[slot]=-peak-Math.log(sum);
                    if (!Double.isFinite(bias[slot])) throw new IOException("PIS1 head");
                }
                double base=bias[slot];
                if (word!=null) {
                    int label=id(word.charAt(i));
                    double lp=-10.;
                    for (int j=0;j<count;j++) if (label==options[j]) { lp=base+column[j]; break; }
                    forced[p-live]+=lp;
                    continue;
                }
                base+=scores[p];
                for (int j=0;j<count;j++) {
                    double score=base+column[j];
                    if (width==capacity && score<=next[width-1]) continue;
                    int at=Math.min(width,capacity-1);
                    while (at>0 && next[at-1]<score) {
                        next[at]=next[at-1];
                        tokens[i+1][at]=tokens[i+1][at-1];
                        parent[i+1][at]=parent[i+1][at-1];
                        at--;
                    }
                    next[at]=score;
                    tokens[i+1][at]=options[j];
                    parent[i+1][at]=p;
                    if (width<capacity) width++;
                }
            }
            live=width;
            double[] swap=scores; scores=next; next=swap;
        }
        String[] text=new String[live+seeds.size()];
        scores=Arrays.copyOf(scores,text.length);
        char[] line=new char[n];
        for (int i=0;i<live;i++) {
            int p=i;
            for (int j=n;j>0;j--) {
                line[j-1]=alphabet[tokens[j][p]];
                p=parent[j][p];
            }
            text[i]=new String(line);
        }
        for (int i=0;i<seeds.size();i++) {
            text[live+i]=seeds.get(i);
            scores[live+i]=forced[i];
        }
        return new Result(text,scores);
    }

    @Override public synchronized void close() {
        failed=true;
        try { session.close(); } catch (Exception ignored) { }
    }
}
