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
 * of the current key. Only the live composition may own a digit frame.
 * No editor context, histories or ONNX buffers are retained by this model.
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
            // This graph dequantizes fixed weights. Allow constant folding
            // instead of running those conversions again on every key.
            options.addConfigEntry("session.disable_quant_qdq", "1");
            // Full-key and nine-key sessions can both stay loaded. Allocate
            // static tensors directly so neither arena grows to hold them.
            options.addConfigEntry("session.use_device_allocator_for_initializers", "1");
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
            ok[digitsOnly ? KeyGeometry.t9Digit(initial)-'2' : initial-'a'].set(id);
            if (extra!=null) {
                ok[26+KeyGeometry.t9Digit(initial)-'2'].set(id);
                Integer exact=keys.get("+"+name), digits=keys.get("+"+KeyGeometry.toT9(name));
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

    int id(char ch) {
        int i=ch-0x4e00;
        return i<0 || i>=ids.length ? 0 : ids[i];
    }

    // Owned by one uncommitted digit composition. Each key retains only
    // the shortlist, 128 conditional features and one byte per legal
    // character. Never keep a tensor view or a reference to the model.
    private final Object generation = new Object();
    static final class Frame {
        final Object generation;
        final int[] columns;
        final int[] counts;
        final byte[][] singles;
        final int[][] labels;
        final float[][] logits;
        final float[][] conditions;
        Frame(Object generation, int[] columns) {
            this.generation = generation;
            this.columns = columns;
            counts = new int[columns.length];
            singles = new byte[columns.length][];
            labels = new int[columns.length][SHORT];
            logits = new float[columns.length][SHORT];
            conditions = new float[columns.length][HIDDEN];
        }
        boolean accepts(String keys, int start) {
            if (keys.isEmpty() || start < 0 || keys.length() + start != columns.length) return false;
            for (int i = 0; i < keys.length(); i++)
                if (keys.charAt(i) - '2' != columns[start + i]) return false;
            return true;
        }
    }

    static final class Result {
        final String[] text;
        final double[] score;
        final Integer shortOrder;
        final Frame frame;
        final char[] openings;
        Result(String[] text,double[] score) { this(text,score,null); }
        Result(String[] text,double[] score,Integer order) { this(text, score, order, null, null); }
        Result(String[] text, double[] score, Integer order, Frame frame, char[] openings) {
            this.text=text; this.score=score; this.shortOrder=order;
            this.frame=frame; this.openings=openings;
        }
    }

    // Cold-start results only. The first block holds complete beams for
    // common inputs. The second holds independent alternatives for codes
    // that could just as well be fully spelled. All rows are model outputs.
    private static final int BEAM_ROW=264, REPLY_ROW=40;
    private ByteBuffer shortRows;
    private int beamCount, replyCount;

    // Each reply row stores 24 vocabulary IDs, two per three bytes.
    // Long keys get four complete alternatives, three-key inputs get eight.
    private static int replyId(ByteBuffer data, int start, int i) {
        int pair = data.getChar(start + 3 * i / 2);
        return (i & 1) == 0 ? pair >>> 4 : pair & 4095;
    }

    synchronized void loadShort(InputStream source) throws IOException {
        if (!digitsOnly) throw new IOException("short keys on letter model");
        if (source==null) { shortRows=null; return; }
        DataInputStream in=new DataInputStream(source);
        if (in.readInt()!=0x50395333) throw new IOException("short key header");
        int size=in.readInt(), expected=in.readInt();
        if (size<20 || size>(2<<20)) throw new IOException("short key size");
        byte[] bytes=new byte[size-12];
        in.readFully(bytes);
        java.util.zip.CRC32 crc=new java.util.zip.CRC32();
        crc.update(bytes);
        ByteBuffer data=ByteBuffer.wrap(bytes);
        if (in.read()!=-1 || data.getInt()!=Arrays.hashCode(alphabet) || expected!=(int)crc.getValue())
            throw new IOException("short key table or alphabet");
        int beams=data.getChar(), replies=data.getChar();
        if (size!=20+beams*BEAM_ROW+replies*REPLY_ROW) throw new IOException("short key directory");
        int[] mask=new int[VOCAB];
        for (int digit=0;digit<8;digit++) for (int id:letters[digit]) mask[id]|=1<<digit;
        for (int block=0;block<2;block++) {
            int previous=0;
            for (int i=0;i<(block==0 ? beams : replies);i++) {
                int key=data.getInt(), bits=31-Integer.numberOfLeadingZeros(key);
                if (key<=previous || bits%3!=0 || bits<9 || bits>18)
                    throw new IOException("short key order");
                previous=key;
                int n=bits/3;
                if (block==1) {
                    int start=data.position(), used=24/n*n;
                    for (int j=0;j<24;j++) {
                        int id=replyId(data,start,j);
                        int digit=(key >>> (3*(n-1-j%n)))&7;
                        if (j>=used ? id!=0 : id==0 || (mask[id]&(1<<digit))==0)
                            throw new IOException("short reply label");
                    }
                    data.position(start+36);
                    continue;
                }
                if (data.getInt()!=0 && n>4) throw new IOException("short key prior");
                for (int k=0;k<16;k++) {
                    for (int j=0;j<6;j++) {
                        int id=data.getChar();
                        if (j>=n ? id!=0 : id==0 || id>=VOCAB || (mask[id]&(1<<((key>>>(3*(n-1-j)))&7)))==0)
                            throw new IOException("short key label");
                    }
                    float value=data.getFloat();
                    if (!(value>=-128 && value<=0)) throw new IOException("short key score");
                }
            }
        }
        shortRows=data;
        beamCount=beams;
        replyCount=replies;
    }

    private int shortRow(String code,boolean beam) {
        int n=code.length();
        if (shortRows==null || n<3 || n>6 || failed) return -1;
        int key=1;
        for (int i=0;i<n;i++) {
            int d=code.charAt(i)-'2';
            if (d<0 || d>7) return -1;
            key=8*key+d;
        }
        int first=beam ? 8 : 8+BEAM_ROW*beamCount;
        int left=0, right=(beam ? beamCount : replyCount)-1;
        while (left<=right) {
            int m=(left+right)>>>1, offset=first+m*(beam ? BEAM_ROW : REPLY_ROW);
            int value=shortRows.getInt(offset);
            if (value==key) return offset+4;
            if (value<key) left=m+1; else right=m-1;
        }
        return -1;
    }

    synchronized String[] shortReplies(String code) {
        int start=shortRow(code,false);
        if (start<0) return null;
        char[] chars=new char[code.length()];
        String[] words=new String[24/chars.length];
        for (int i=0;i<words.length;i++) {
            for (int j=0;j<chars.length;j++) chars[j]=alphabet[replyId(shortRows,start,i*chars.length+j)];
            words[i]=new String(chars);
        }
        return words;
    }

    // Compare just the first path, without unpacking the sixteen text
    // strings, scores or the order table a second time.
    synchronized boolean leadsShortBeam(String code, String word) {
        int start = shortRow(code, true);
        if (start < 0 || word.length() != code.length()) return false;
        for (int i = 0; i < word.length(); i++)
            if (word.charAt(i) != alphabet[shortRows.getChar(start + 4 + 2 * i)]) return false;
        return true;
    }

    synchronized Result coldDigits(String code) {
        int start=shortRow(code,true);
        if (start<0) return null;
        char[] chars=new char[code.length()];
        String[] text=new String[16];
        double[] score=new double[16];
        for (int i=0;i<16;i++) {
            int at=start+4+i*16;
            for (int j=0;j<chars.length;j++) chars[j]=alphabet[shortRows.getChar(at+2*j)];
            text[i]=new String(chars);
            score[i]=shortRows.getFloat(at+12);
        }
        return new Result(text,score,code.length()<=4 ? shortRows.getInt(start) : null);
    }

    boolean supportsPhonetic() { return !keys.isEmpty() && !failed; }

    Result predict(String context,String code,List<String> seeds) {
        return predict(context, code, seeds, false);
    }

    synchronized Result predict(String context,String code,List<String> seeds,boolean retain) {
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
        return infer(context,row,seeds,retain && digitsOnly && n >= 5);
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
                row[i]=nine ? 26+KeyGeometry.t9Digit(c)-'2' : c-'a';
            } else {
                Integer id=keys.get("+"+(nine ? KeyGeometry.toT9(s) : s));
                if (id==null) return null;
                row[i]=id;
            }
        }
        return infer(context,row,seeds,false);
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
        return infer(context,row,Collections.<String>emptyList(),false);
    }

    private Result infer(String context,int[] row,List<String> seeds,boolean retain) {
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
            return decode(a.getFloatBuffer(),b.getFloatBuffer(),left,row,seeds,null,"",retain);
        } catch (Exception | LinkageError unavailable) {
            failed=true;
            return null;
        }
    }

    static int[] characterRanks() { return new int[VOCAB]; }

    // Keep the original character prior as a tie-breaker. Full words
    // and longer readings are never part of this permutation.
    synchronized char[] characters(Frame frame, String selected, String code, int[] ranks, int limit) {
        int start = selected.length();
        if (failed || !digitsOnly || generation != frame.generation || !frame.accepts(code, start))
            return null;
        int u = start > 0 ? id(selected.charAt(start-1)) : 0;
        int v = start > 1 ? id(selected.charAt(start-2)) : 0;
        float[] features = new float[HIDDEN], condition = frame.conditions[start];
        for (int k = 0; k < HIDDEN; k++) {
            features[k] = Math.max(0f, condition[k] + recent.scale[u] * recent.values[u*HIDDEN+k]
                    + older.scale[v] * older.values[v*HIDDEN+k]);
        }
        int[] legal = letters[frame.columns[start]];
        long[] ordered = new long[legal.length];
        int size = 0;
        byte[] prior = frame.singles[start];
        for (int j = 0; j < legal.length; j++) {
            int label = legal[j], rank = ranks[label];
            if (rank == -2) continue;
            float term = 0;
            int base = label * HIDDEN;
            for (int k = 0; k < HIDDEN; k++) term += features[k] * choices.values[base+k];
            double score = -(prior[j] & 255) / 10. + .9 * choices.scale[label] * term
                    - .45 * Math.log((rank > 0 ? rank : 420) + 3.);
            if (!Double.isFinite(score)) return null;
            // Sort by descending score and then by label ID. Sorting
            // primitives avoids a boxed object for each legal character.
            int bits = Float.floatToIntBits((float)-score);
            ordered[size++] = ((long)(bits ^ ((bits >> 31) & Integer.MAX_VALUE)) << 32) | label;
        }
        Arrays.sort(ordered, 0, size);
        char[] result = new char[Math.min(limit, size)];
        for (int i = 0; i < result.length; i++) result[i] = alphabet[(int)ordered[i]];
        return result;
    }

    synchronized Result resume(Frame frame, String selected, String code) {
        if (failed || !digitsOnly || frame == null || generation != frame.generation
                || selected.isEmpty() || !frame.accepts(code, selected.length())) return null;
        try {
            return decode(null, null, 0, frame.columns, Collections.emptyList(), frame, selected, false);
        } catch (IOException invalid) {
            return null;
        }
    }

    private Result decode(FloatBuffer logits,FloatBuffer adjustment,int left,int[] columnsByKey,
                          List<String> seeds, Frame saved, String selected, boolean retain) throws IOException {
        int start=selected.length(), n=columnsByKey.length-start, live=1;
        int capacity=saved!=null ? 12 : digitsOnly ? (n<=6 ? 16 : 24) : BEAM;
        Frame frame=retain ? new Frame(generation,columnsByKey) : null;
        char[] openings=null;
        int recentId=start==0 ? 0 : id(selected.charAt(start-1));
        int olderId=start<2 ? 0 : id(selected.charAt(start-2));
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
            if (saved!=null) {
                count=saved.counts[start+i];
                options=saved.labels[start+i];
                values=saved.logits[start+i];
                condition=saved.conditions[start+i];
            } else {
                if (frame!=null) {
                    options=frame.labels[i];
                    values=frame.logits[i];
                    condition=frame.conditions[i];
                }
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
                if (frame!=null) {
                    frame.counts[i]=count;
                    // These lower-ranked probabilities are used only for
                    // character cuts. Keep the sentence beam at full precision.
                    int[] legal=letters[columnsByKey[i]];
                    byte[] delta=frame.singles[i]=new byte[legal.length];
                    for (int j=0;j<legal.length;j++) {
                        float gap=values[0]-logits.get((left+i)*VOCAB+legal[j]);
                        delta[j]=(byte)Math.min(255,Math.round(10f*gap));
                    }
                }
            }
            // Paths that diverged earlier can have the exact same two
            // preceding characters. Score this conditional row just once.
            int width=0, used=0;
            for (int p=0;p<live+seeds.size();p++) {
                String word=p<live ? null : seeds.get(p-live);
                int u=word==null ? tokens[i][p] : i>0 ? id(word.charAt(i-1)) : 0;
                int v=word==null ? (i>0 ? tokens[i-1][parent[i][p]] : 0) : i>1 ? id(word.charAt(i-2)) : 0;
                if (saved!=null) {
                    if (i==0) { u=recentId; v=olderId; }
                    if (i==1) v=recentId;
                }
                int key=u*VOCAB+v, slot=0;
                while (slot<used && history[slot]!=key) slot++;
                float[] column=columns[slot];
                if (slot==used) {
                    history[used++]=key;
                    float su=recent.scale[u], sv=older.scale[v];
                    for (int k=0;k<HIDDEN;k++) features[k]=Math.max(0f,condition[k]
                            +su*recent.values[u*HIDDEN+k]+sv*older.values[v*HIDDEN+k]);
                    // Independent accumulators share the feature loads.
                    // Keep each dot product in its original addition order.
                    byte[] weights=choices.values;
                    int j0=0;
                    for (;j0+4<=count;j0+=4) {
                        int a=options[j0]*HIDDEN, b=options[j0+1]*HIDDEN;
                        int c=options[j0+2]*HIDDEN, d=options[j0+3]*HIDDEN;
                        float x=0, y=0, z=0, t=0;
                        for (int k=0;k<HIDDEN;k++) {
                            float f=features[k];
                            x+=f*weights[a+k]; y+=f*weights[b+k];
                            z+=f*weights[c+k]; t+=f*weights[d+k];
                        }
                        column[j0]=x; column[j0+1]=y;
                        column[j0+2]=z; column[j0+3]=t;
                    }
                    for (;j0<count;j0++) {
                        int row=options[j0]*HIDDEN;
                        float dot=0;
                        for (int k=0;k<HIDDEN;k++) dot+=features[k]*weights[row+k];
                        column[j0]=dot;
                    }
                    float peak=-Float.MAX_VALUE;
                    for (int j=0;j<count;j++) {
                        int label=options[j];
                        float val=values[j]+column[j]*choices.scale[label];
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
            if (saved!=null && i==0) {
                openings=new char[width];
                for (int j=0;j<width;j++) openings[j]=alphabet[tokens[1][j]];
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
        return new Result(text,scores,null,frame,openings);
    }

    @Override public synchronized void close() {
        failed=true;
        try { session.close(); } catch (Exception ignored) { }
    }
}
