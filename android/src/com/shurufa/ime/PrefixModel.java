package com.shurufa.ime;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** PCT2. A graded cue table, and two calibrations of the ordinary keyboard row.
 * Only a verified pack can read the column of one of its senses. */
final class PrefixModel {
    private final Net domain, regular;
    private final int[] grams;
    private final byte[] weights;
    private final int stride;
    private final int encoder;
    private final byte[] projection;
    private final int[] history;
    private final byte[] continuation;

    PrefixModel(DataInputStream in,int columns) throws IOException {
        domain=new Net(in,Row.SHARED);
        regular=new Net(in,Row.FEATURES);
        int count=in.readUnsignedShort();
        stride=(columns+1)/2;
        if (count<1 || count>8192 || columns!=in.readUnsignedShort()
                || (long)count*(4+stride)>2*1024*1024) throw new IOException("cue dimensions");
        grams=new int[count];
        for (int i=0;i<count;i++) {
            int key=in.readInt();
            grams[i]=key^Integer.MIN_VALUE;
            if (!han(key&65535) || (key>>>16)!=0 && !han(key>>>16)
                    || i>0 && grams[i]<=grams[i-1]) throw new IOException("cue key");
        }
        weights=new byte[count*stride];
        in.readFully(weights);
        if ((columns&1)!=0) for (int i=stride-1;i<weights.length;i+=stride) {
            if ((weights[i]&15)!=0) throw new IOException("cue padding");
        }
        int size=in.readUnsignedShort();
        if (size==0 || size>32768) throw new IOException("prefix history size");
        history=new int[size];
        continuation=new byte[size];
        for (int i=0;i<size;i++) {
            int key=in.readInt();
            history[i]=key^Integer.MIN_VALUE;
            continuation[i]=in.readByte();
            if (!han(key&65535) || (key>>>16)!=0 && !han(key>>>16)
                    || i>0 && history[i]<=history[i-1] || Math.abs(continuation[i])>120)
                throw new IOException("prefix history");
        }
        encoder=in.readInt();
        if (129L*columns>2*1024*1024) throw new IOException("projection dimensions");
        projection=new byte[129*columns];
        in.readFully(projection);
        for (byte v:projection) if (v==Byte.MIN_VALUE) throw new IOException("projection coefficient");
    }

    double project(SemanticModel.Query q,int column) {
        return q==null ? 0 : q.project(encoder,projection,column);
    }

    // How often does this ending precede a less common multi-character
    // word? Use the final pair, then the final character, then the prior.
    double continuation(String left) {
        int n=left.length();
        if (n==0) return 0;
        int c=left.charAt(n-1);
        if (!han(c)) return 0;
        if (n>=2) {
            int pair=(left.charAt(n-2)<<16)|c;
            int i=Arrays.binarySearch(history,pair^Integer.MIN_VALUE);
            if (i>=0) return continuation[i]/60.;
        }
        int i=Arrays.binarySearch(history,c^Integer.MIN_VALUE);
        return i<0 ? 0 : continuation[i]/60.;
    }

    private static boolean han(int c) { return c>='一' && c<='鿿'; }

    // Search once per text change. The 4-bit columns are in the order of
    // the checked profiles, followed by the senses within each profile.
    final class Clues {
        private final int[] offsets;
        private int n;
        Clues(String left) {
            offsets=new int[2*left.length()];
            int last=0;
            for (int j=0;j<left.length();j++) {
                int c=left.charAt(j);
                if (!han(c)) { last=0; continue; }
                add(c);
                if (last!=0) add((last<<16)|c);
                last=c;
            }
        }

        private void add(int key) {
            int row=Arrays.binarySearch(grams,key^Integer.MIN_VALUE);
            if (row>=0) {
                int offset=row*stride;
                offsets[n++]=(key>>>16)==0 ? ~offset : offset;
            }
        }

        double evidence(int column) {
            int shift=(1-(column&1))*4, index=column>>1;
            int strong=0,weak=0;
            for (int i=0;i<n;i++) {
                int offset=offsets[i];
                int v=(weights[(offset<0 ? ~offset : offset)+index]>>shift)&15;
                if (offset<0) weak=Math.max(weak,v); else strong=Math.max(strong,v);
            }
            return .18*Math.max(strong,.65*weak);
        }
    }

    // Split training and validation by left context for both nets. The
    // first scores the prefix, the second estimates each ordinary choice.
    private static final class Net {
        private final int dim;
        private final float[] mean, scale, first, b1, next, b2, last;
        private final float bias;

        private static float[] read(DataInputStream in,int length) throws IOException {
            float[] data=new float[length];
            for (int i=0;i<length;i++) {
                data[i]=in.readFloat();
                if (!(Math.abs(data[i])<=64)) throw new IOException("prefix coefficients");
            }
            return data;
        }

        Net(DataInputStream in,int features) throws IOException {
            dim=features;
            mean=read(in,dim);
            scale=read(in,dim);
            for (float v:scale) if (!(v>=.1f)) throw new IOException("prefix scale");
            first=read(in,32*dim);
            b1=read(in,32);
            next=read(in,16*32);
            b2=read(in,16);
            last=read(in,16);
            bias=read(in,1)[0];
        }

        double predict(Row r) {
            for (int i=0;i<dim;i++) r.norm[i]=(float)((r.input[i]-mean[i])/scale[i]);
            for (int i=0,p=0;i<32;i++) {
                float x=b1[i];
                for (int j=0;j<dim;j++) x+=first[p++]*r.norm[j];
                r.hidden[i]=Math.max(0,x);
            }
            float value=bias;
            for (int i=0,p=0;i<16;i++) {
                float x=b2[i];
                for (int j=0;j<32;j++) x+=next[p++]*r.hidden[j];
                value+=last[i]*Math.max(0,x);
            }
            return value;
        }
    }

    // Use the original display row. Candidate references and scratch
    // buffers live only for this query and are never retained by the model.
    static final class Row {
        static final int SHARED=23, FEATURES=48;
        final boolean nine;
        private final String first,second;
        final int keys;
        final double mass,front,support,peak;
        final double[] input=new double[FEATURES];
        final float[] norm=new float[FEATURES], hidden=new float[32];

        double lengthLog() { return input[4]; }
        Row(int keys,boolean nine,double keySupport,double onsetMass,List<Engine.Candidate> row,DailyWords.Scores scores) {
            this.keys=keys;
            this.nine=nine;
            input[0]=nine?1:0;
            input[1]=keys==1?1:0;
            input[2]=keys==2?1:0;
            input[3]=keys==3?1:0;
            input[4]=Math.log(Math.max(1,scores.length));
            input[5]=mass=Math.log(.0003+Math.max(0,keySupport));
            double total=scores.weight(row.get(0).text)+scores.weight(row.get(1).text), alt=0;
            input[8]=front=Math.log(.0002+total);
            for (int j=2;j<Math.min(row.size(),6);j++) {
                double p=scores.weight(row.get(j).text);
                total+=p;
                alt=Math.max(p,alt);
            }
            input[6]=support=Math.log(.002+total);
            input[7]=peak=Math.log(.002+scores.weight(scores.top[0]));
            input[9]=Math.max(-16,Math.min(0,row.get(0).score));
            input[10]=Math.max(-16,Math.min(0,row.get(1).score));
            input[11]=Math.max(0,input[9]-input[10]);
            input[12]=Math.log(.0002+alt);
            first=row.get(0).text;
            second=row.get(1).text;
            input[13]=Math.log(.002+Math.max(0,keys==1 ? keySupport : onsetMass));
            input[14]=Math.log(.0001+scores.weight(first));
            input[15]=Math.log(.0001+scores.weight(second));
            input[16]=first.length()>1 ? 1 : 0;
            input[17]=second.length()>1 ? 1 : 0;
            input[18]=row.get(0).corrected ? 1 : 0;
            input[19]=row.get(0).consumed<keys ? 1 : 0;
            input[20]=row.get(1).consumed<keys ? 1 : 0;
            double rest=0;
            for (int i=1;i<9;i++) rest+=scores.probability(scores.top[i]);
            input[21]=Math.log(.001+rest);
            input[22]=Math.log(.0001+scores.probability(scores.top[0]));
        }

        private static double evidence(Double value) {
            return value==null ? 0 : Math.log1p(1000*value);
        }

        void option(int i,Engine.Candidate c,DailyWords.Scores s,double prior,long frequency,
                    boolean literal,boolean repeat,double semantic) {
            String word=c.text;
            int length=word.length();
            input[23]=Math.log(.00003+s.weight(word));
            input[24]=Math.log(.00003+s.probability(word));
            input[25]=Math.max(-15,Math.min(0,c.score));
            input[26]=Math.max(-13,Math.min(0,c.lmPart));
            input[27]=length>1 ? 1 : 0;
            input[28]=Math.log1p(Math.min(frequency,3000000));
            input[29]=c.completion ? 1 : 0;
            input[30]=c.reserveThird ? 1 : 0;
            input[31]=literal ? 1 : 0;
            input[32]=c.corrected ? 1 : 0;
            input[33]=repeat ? 1 : 0;
            input[34]=Math.log(i+1);
            input[35]=i==2 ? 1 : 0;
            input[36]=Math.max(-6,Math.min(6,semantic));
            input[37]=Math.max(-14,Math.min(7,prior));
            input[38]=Math.log(Math.max(1,length));
            input[39]=evidence(s.near.get(word));
            input[40]=evidence(s.far.get(word));
            input[41]=evidence(s.endings.get(word));
            input[42]=length>1 ? Math.log1p(1000*s.weight(word.substring(0,1))) : 0;
            input[43]=first.startsWith(word) || word.startsWith(first) ? 1 : 0;
            input[44]=second.startsWith(word) || word.startsWith(second) ? 1 : 0;
            input[45]=Math.log(Math.max(.005,s.weight(word)/Math.exp(support)));
            input[46]=Math.max(-10,Math.min(4,input[25]-input[10]));
            input[47]=c.requiresSameInput() ? 1 : 0;
        }
    }

    double domain(Row r) { return domain.predict(r); }

    double regular(Row r,int i,Engine.Candidate c,DailyWords.Scores s,double prior,long frequency,
                   boolean literal,boolean repeat,double semantic) {
        r.option(i,c,s,prior,frequency,literal,repeat,semantic);
        return regular.predict(r);
    }
}
