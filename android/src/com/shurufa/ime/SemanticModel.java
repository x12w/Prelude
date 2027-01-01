package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;

/**
 * PSC2, an open-vocabulary next-word scorer. A GRU encodes only the text
 * to the left of the cursor. A term is represented by its first and last
 * character, a scaled sum, and adjacent pairs. There is no list of
 * predicted words in this model. See docs/prediction-updates.md.
 */
final class SemanticModel {
    private static final int SIZE=8192, DIM=96, HIDDEN=192, WINDOW=16, MAX_WORD=8, OUTPUT=128;
    private final int checksum;
    private final char[] ids=new char['鿿'-'一'+1];
    private final byte[] embeddings=new byte[SIZE*DIM];
    private final float[] scale, input, state, inputBias, stateBias, projection, bias;
    private final float[] key, keyBias, center;
    // The word encoder sees only the spelling of a catalog term, never its
    // sense, score or the user's context. A shared word and its source use
    // one vector. In broad selections avoid evicting every hot entry at once.
    private final Map<String,float[]> topics=new LinkedHashMap<String,float[]>(128,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,float[]> entry) {
            return size()>8*WordPack.TOPIC_LIMIT;
        }
    };
    // Slots are fixed public vocabulary IDs, independent of user input or
    // frequency history. A new DailyWords vocabulary invalidates all slots.
    private final float[][] frequent=new float[1024][];

    private final float[][] padding=new float[WINDOW+1][HIDDEN];

    void clearTopics() { topics.clear(); }
    void clearDaily() { Arrays.fill(frequent,null); }

    SemanticModel(InputStream data) throws IOException {
        CRC32 crc=new CRC32();
        DataInputStream head=new DataInputStream(new BufferedInputStream(data,32768));
        if (head.readInt()!=0x50534332) throw new IOException("PSC2 header");
        checksum=head.readInt();
        DataInputStream in=new DataInputStream(new CheckedInputStream(head,crc));
        if (in.readInt()!=SIZE || in.readInt()!=DIM || in.readInt()!=HIDDEN
                || in.readInt()!=WINDOW || in.readInt()!=MAX_WORD || in.readInt()!=OUTPUT) throw new IOException("PSC2 dimensions");
        Arrays.fill(ids,(char)1);
        int last='一'-1;
        for (int i=3;i<SIZE;i++) {
            int c=in.readUnsignedShort();
            if (c<=last || c>'鿿') throw new IOException("PSC2 alphabet");
            ids[c-'一']=(char)i;
            last=c;
        }
        // Keep the large table in signed bytes. Expand a single row at a time.
        scale=RecurrentNetwork.vector(in,SIZE);
        for (float s:scale) if (!(s>0 && s<.25f)) throw new IOException("PSC2 scale");
        in.readFully(embeddings);
        for (int i=0;i<DIM;i++) if (embeddings[i]!=0) throw new IOException("PSC2 padding");
        input=RecurrentNetwork.matrix(in,3*HIDDEN,DIM);
        state=RecurrentNetwork.matrix(in,3*HIDDEN,HIDDEN);
        inputBias=RecurrentNetwork.vector(in,3*HIDDEN);
        stateBias=RecurrentNetwork.vector(in,3*HIDDEN);
        projection=RecurrentNetwork.matrix(in,OUTPUT,HIDDEN);
        bias=RecurrentNetwork.vector(in,OUTPUT);
        key=RecurrentNetwork.matrix(in,OUTPUT,4*DIM);
        keyBias=RecurrentNetwork.vector(in,OUTPUT);
        center=RecurrentNetwork.vector(in,OUTPUT);
        if (in.read()!=-1 || (int)crc.getValue()!=checksum) throw new IOException("PSC2 checksum");
        float[] scratch=new float[3*HIDDEN];
        for (int i=1;i<=WINDOW;i++) {
            float[] h=padding[i];
            System.arraycopy(padding[i-1],0,h,0,HIDDEN);
            RecurrentNetwork.linear(h,0,state,0,HIDDEN,stateBias,scratch,0);
            RecurrentNetwork.update(h,inputBias,scratch);
        }
    }

    private int id(char ch) {
        return ch>='一' && ch<='鿿' ? ids[ch-'一'] : ch=='，' || ch==',' ? 2 : 0;
    }

    // Stop at an editor boundary, a terminator or a different script.
    // The training streams retain commas within a single utterance.
    Query encode(String context) {
        int end=context.length(), start=end;
        boolean known=false;
        while (start>0 && end-start<WINDOW) {
            int key=id(context.charAt(start-1));
            if (key==0) break;
            if (key>=3) known=true;
            start--;
        }
        if (!known) return null;
        float[] hidden=padding[WINDOW-(end-start)].clone();
        float[] x=new float[DIM], gates=new float[3*HIDDEN], recurrent=new float[3*HIDDEN];
        for (int i=start;i<end;i++) {
            int key=id(context.charAt(i));
            for (int j=0;j<DIM;j++) x[j]=embeddings[key*DIM+j]*scale[key];
            RecurrentNetwork.linear(x,0,input,0,DIM,inputBias,gates,0);
            RecurrentNetwork.linear(hidden,0,state,0,HIDDEN,stateBias,recurrent,0);
            RecurrentNetwork.update(hidden,gates,recurrent);
        }
        float[] q=new float[OUTPUT];
        RecurrentNetwork.linear(hidden,0,projection,0,HIDDEN,bias,q,0);
        double norm=0;
        for (float v:q) norm+=v*v;
        if (!(norm>1.e-12)) return null;
        float factor=(float)(20/Math.sqrt(norm));
        for (int j=0;j<q.length;j++) q[j]*=factor;
        return new Query(q,start);
    }

    // Per-decode work space. Cache only installed and built-in vocabulary vectors.
    final class Query {
        private final float[] q;
        private final float[] features=new float[4*DIM], scratch=new float[OUTPUT];
        final int start;
        private Query(float[] q,int start) { this.q=q; this.start=start; }

        private boolean word(String term,float[] dst) {
            int n=term.length();
            if (n<2 || n>MAX_WORD) return false;
            Arrays.fill(features,0);
            int prev=0;
            for (int i=0;i<n;i++) {
                int id=id(term.charAt(i));
                if (id<3) return false;
                for (int j=0;j<DIM;j++) {
                    float value=embeddings[id*DIM+j]*scale[id];
                    if (i==0) features[j]=value;
                    if (i==n-1) features[DIM+j]=value;
                    features[2*DIM+j]+=value;
                    if (i>0) {
                        int shift=j==0 ? DIM-1 : j-1;
                        features[3*DIM+shift]+=value*(embeddings[prev*DIM+shift]*scale[prev]);
                    }
                }
                prev=id;
            }
            float inv=(float)(1/Math.sqrt(n)), pair=(float)(1/Math.sqrt(n-1));
            for (int j=0;j<DIM;j++) {
                features[2*DIM+j]*=inv;
                features[3*DIM+j]*=pair;
            }
            RecurrentNetwork.linear(features,0,key,0,4*DIM,keyBias,dst,0);
            double norm=0;
            for (int j=0;j<OUTPUT;j++) {
                float v=dst[j]=(float)Math.tanh(dst[j]);
                norm+=v*v;
            }
            if (!(norm>1.e-12)) return false;
            inv=(float)(1/Math.sqrt(norm));
            for (int j=0;j<OUTPUT;j++) dst[j]=dst[j]*inv-center[j];
            return true;
        }

        private double dot(float[] vector) {
            double result=0;
            for (int i=0;i<OUTPUT;i++) result+=q[i]*vector[i];
            return result;
        }

        // A replacement encoder can retain its word scorer without
        // applying a topic projection fitted in a different vector space.
        double project(int expected,byte[] table,int column) {
            if (checksum!=expected) return 0;
            int at=(OUTPUT+1)*column;
            double value=table[at+OUTPUT]*4.;
            for (int i=0;i<q.length;i++) value+=q[i]*table[at+i];
            return Math.max(-2,Math.min(3,value/400.));
        }

        double topic(WordPack.Term term) {
            float[] value=topics.get(term.word);
            if (value==null) {
                if (!word(term.word,scratch)) return Double.NEGATIVE_INFINITY;
                topics.put(term.word,value=scratch.clone());
            }
            return dot(value);
        }

        double common(DailyWords daily,String word) {
            int label=daily.id(word);
            if (label<2 || label>=frequent.length) return score(word);
            float[] value=frequent[label];
            if (value==null) {
                if (!word(daily.word(label),scratch)) return Double.NEGATIVE_INFINITY;
                frequent[label]=value=scratch.clone();
            }
            return dot(value);
        }

        double score(String term) {
            return word(term,scratch) ? dot(scratch) : Double.NEGATIVE_INFINITY;
        }
    }
}
