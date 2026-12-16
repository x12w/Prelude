package com.shurufa.ime;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Calibrates a possible repeat in the current message. All candidates and
 * immediate neighbours are drawn from the same public vocabulary as the LM. */
final class DailyReuse {
    private static final int SIZE=16384, EMBED=512, IN=31, HIDDEN=24;
    private final byte[] tags=new byte[SIZE];
    private final float[] background, embedding, hidden, bias, output;
    private final float intercept;

    DailyReuse(DataInputStream in,byte[] vocabulary) throws IOException {
        if (in.readInt()!=0x504c5231) throw new IOException("PLR1 signature");
        for (byte b:vocabulary) if (b!=in.readByte()) throw new IOException("PLR1 vocabulary");
        in.readFully(tags);
        for (byte b:tags) if (b<0 || b>4) throw new IOException("PLR1 tag");
        background=read(in,SIZE);
        embedding=read(in,EMBED*4);
        hidden=read(in,IN*HIDDEN);
        bias=read(in,HIDDEN);
        output=read(in,HIDDEN);
        intercept=read(in,1)[0];
    }

    private static float[] read(DataInputStream in,int length) throws IOException {
        float[] a=new float[length];
        for (int i=0;i<a.length;i++) {
            a[i]=in.readFloat();
            if (!(Math.abs(a[i])<64)) throw new IOException("PLR1 value");
        }
        return a;
    }

    static final class Mention {
        int position, repeats, shared;
        void add(int[] h,int start) {
            position=start;
            repeats++;
            int k=0;
            while (k<3 && k<start && h[start-k-1]==h[h.length-k-1] && h[h.length-k-1]>1) k++;
            shared=Math.max(shared,k);
        }
    }

    private void neighbor(float[] x,int offset,int id) {
        System.arraycopy(embedding,4*(id<EMBED ? id : 1),x,offset,4);
    }

    double score(int[] h,int id,int length,Mention m,float p,float peak,float[] x) {
        int n=h.length, start=m.position, end=start+length;
        int prior=start==0 ? 0 : h[start-1], after=h[end], last=h[n-1];
        float lp=(float)Math.log(Math.max(1.e-16,p));
        x[0]=lp/10;
        x[1]=(lp-background[id])/5;
        x[2]=background[id]/10;
        x[3]=peak;
        x[4]=length/4f;
        x[5]=n/64f;
        x[6]=(n-end)/64f;
        x[7]=Math.min(1,(n-end)/10f);
        x[8]=Math.min(3,m.repeats-1)/3f;
        x[9]=m.shared/3f;
        x[10]=prior<=1 ? 1 : 0;
        x[11]=after==1 ? 1 : 0;
        x[12]=last==1 ? 1 : 0;
        x[13]=0;
        for (int i=end;i<n;i++) if (h[i]==1) { x[13]=1; break; }
        x[14]=last==after ? 1 : 0;
        for (int i=1;i<=4;i++) x[14+i]=tags[id]==i ? 1 : 0;
        neighbor(x,19,prior);
        neighbor(x,23,after);
        neighbor(x,27,last);
        double logit=lp+intercept;
        for (int j=0;j<HIDDEN;j++) {
            float a=bias[j];
            for (int k=0;k<IN;k++) a+=x[k]*hidden[IN*j+k];
            if (a>0) logit+=a*output[j];
        }
        return 1/(1+Math.exp(-logit));
    }

    private static Map<Integer,Mention> mentions(int[] h,int end,DailyWords vocab) {
        HashMap<Integer,Mention> seen=new HashMap<>();
        for (int i=0;i<end-1;i++) {
            if (h[i]<2) continue;
            String term=vocab.word(h[i]);
            for (int j=i+1;j<Math.min(i+5,end);j++) {
                if (h[j]<2) break;
                term+=vocab.word(h[j]);
                int id=vocab.id(term);
                if (id<2) continue;
                Mention m=seen.get(id);
                if (m==null) seen.put(id,m=new Mention());
                m.add(h,i);
            }
        }
        return seen;
    }

    void adjust(int[] h,DailyWords vocab,float[] p) {
        if (h.length<7) return;
        Map<Integer,Mention> seen=mentions(h,h.length-1,vocab);
        if (seen.isEmpty()) return;
        float peak=0;
        for (float value:p) peak=Math.max(peak,value);
        float[] x=new float[IN];
        for (Map.Entry<Integer,Mention> item:seen.entrySet()) {
            int id=item.getKey();
            double q=score(h,id,vocab.word(id).length(),item.getValue(),p[id-2],peak,x);
            p[id-2]=(float)Math.max(p[id-2],q);
        }
    }

    // Keep the current sentence's probabilities intact. Earlier words can
    // supply alternatives after the first choice, never a new default.
    Map<String,Double> earlier(int[] h,int boundary,String current,DailyWords vocab,DailyWords.Scores scores) {
        Map<String,Double> extra=new HashMap<>();
        float peak=(float)scores.probability(scores.top[0]);
        float[] x=new float[IN];
        for (Map.Entry<Integer,Mention> item:mentions(h,boundary,vocab).entrySet()) {
            int id=item.getKey();
            String word=vocab.word(id);
            if (tags[id]==4 || current.contains(word)) continue;
            float local=(float)scores.probability(word);
            double repeat=score(h,id,word.length(),item.getValue(),local,peak,x);
            // Two-character and longer words get the same multiplier as in
            // Scores.weight. Ignore uncertain repeats and tiny adjustments.
            if (repeat-local>.002) extra.put(word,2*1.3*(repeat-local));
        }
        return extra;
    }
}
