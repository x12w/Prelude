package com.shurufa.ime;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;

import static com.shurufa.ime.RecurrentNetwork.linear;
import static com.shurufa.ime.RecurrentNetwork.matrix;
import static com.shurufa.ime.RecurrentNetwork.vector;

/**
 * Fixed attention stack for optional word packs, including the 16-word
 * causal window and tied input/output embeddings. No graph or variable
 * allocation sizes are accepted from a language pack.
 */
final class DailyCompact {
    static final int MAGIC=0x504c5432, SIZE=8192, WINDOW=16;
    private static final int WIDTH=80, HEAD=20, UP=3*WIDTH, LAYERS=4;
    private static final float[] ZERO=new float[WIDTH], ZEROS=new float[UP];
    private static final float[] COS=new float[(WINDOW+1)*HEAD/2], SIN=new float[COS.length];

    static {
        for (int i=0;i<COS.length;i++) {
            int k=i%(HEAD/2);
            double angle=(i/(HEAD/2))*Math.pow(1000.,-2.*k/HEAD);
            COS[i]=(float)Math.cos(angle);
            SIN[i]=(float)Math.sin(angle);
        }
    }

    private static final class Block {
        final float[] norm, ffnorm, qkv, out, up, upBias, down, downBias;

        Block(DataInputStream input) throws IOException {
            norm=vector(input,2*WIDTH);
            ffnorm=vector(input,2*WIDTH);
            qkv=matrix(input,UP,WIDTH);
            out=matrix(input,WIDTH,WIDTH);
            up=matrix(input,UP,WIDTH);
            upBias=vector(input,UP);
            down=matrix(input,WIDTH,UP);
            downBias=vector(input,WIDTH);
        }
    }

    private final Block[] blocks=new Block[LAYERS];
    private final float[] bias, embedding, norm;
    private final float[] hidden=new float[(WINDOW+1)*WIDTH], qkv=new float[(WINDOW+1)*UP];
    private final float[] weights=new float[WINDOW+1], x=new float[WIDTH], z=new float[WIDTH], ff=new float[UP];

    DailyCompact(DataInputStream input) throws IOException {
        if (input.readUnsignedShort()!=SIZE || input.readUnsignedShort()!=WIDTH
                || input.readUnsignedShort()!=WINDOW || input.readUnsignedShort()!=LAYERS)
            throw new IOException("PLT2 shape");
        bias=vector(input,SIZE-2);
        embedding=matrix(input,SIZE,WIDTH);
        for (int i=0;i<LAYERS;i++) blocks[i]=new Block(input);
        norm=vector(input,2*WIDTH);
        if (input.read()!=-1) throw new IOException("PLT2 trailing data");
    }

    private void normalize(int pos,float[] scale) {
        double mean=0, sum=0;
        for (int j=0;j<WIDTH;j++) mean+=hidden[pos+j];
        mean/=WIDTH;
        for (int j=0;j<WIDTH;j++) {
            double delta=hidden[pos+j]-mean;
            sum+=delta*delta;
        }
        double inverse=1/Math.sqrt(sum/WIDTH+1.e-5);
        for (int j=0;j<WIDTH;j++) x[j]=(float)((hidden[pos+j]-mean)*inverse*scale[j]+scale[WIDTH+j]);
    }

    private void project(int i,Block layer) {
        int start=i*UP;
        normalize(i*WIDTH,layer.norm);
        linear(x,0,layer.qkv,0,WIDTH,ZEROS,qkv,start);
        // Apply the same rotary angles to query and key. Leave values untouched.
        for (int j=start;j<start+2*WIDTH;j+=HEAD) for (int k=0;k<HEAD/2;k++) {
            int angle=i*(HEAD/2)+k;
            float a=qkv[j+k], b=qkv[j+k+HEAD/2];
            qkv[j+k]=a*COS[angle]-b*SIN[angle];
            qkv[j+k+HEAD/2]=a*SIN[angle]+b*COS[angle];
        }
    }

    private void attend(int i,Block layer) {
        Arrays.fill(x,0);
        for (int head=0;head<WIDTH;head+=HEAD) {
            float peak=-Float.MAX_VALUE;
            for (int prev=0;prev<=i;prev++) {
                float sum=0;
                int q=i*UP+head, k=prev*UP+WIDTH+head;
                for (int j=0;j<HEAD;j++) sum+=qkv[q+j]*qkv[k+j];
                weights[prev]=sum*(float)(1/Math.sqrt(HEAD));
                peak=Math.max(peak,weights[prev]);
            }
            float total=0;
            for (int prev=0;prev<=i;prev++) total+=weights[prev]=(float)Math.exp(weights[prev]-peak);
            for (int prev=0;prev<=i;prev++) {
                int v=prev*UP+2*WIDTH+head;
                float weight=weights[prev]/total;
                for (int j=0;j<HEAD;j++) x[head+j]+=weight*qkv[v+j];
            }
        }
        int pos=i*WIDTH;
        linear(x,0,layer.out,0,WIDTH,ZERO,z,0);
        for (int j=0;j<WIDTH;j++) hidden[pos+j]+=z[j];
        normalize(pos,layer.ffnorm);
        linear(x,0,layer.up,0,WIDTH,layer.upBias,ff,0);
        for (int j=0;j<UP;j++) {
            double v=ff[j];
            ff[j]=(float)(.5*v*(1+Math.tanh(.7978845608028654*(v+.044715*v*v*v))));
        }
        linear(ff,0,layer.down,0,UP,layer.downBias,z,0);
        for (int j=0;j<WIDTH;j++) hidden[pos+j]+=z[j];
    }

    synchronized float[] next(int[] ids) {
        int start=Math.max(0,ids.length-WINDOW);
        for (int i=ids.length-1;i>=start;i--) if (ids[i]==0) { start=i+1; break; }
        int last=ids.length-start;
        for (int i=0;i<=last;i++) {
            int id=i==0 ? 0 : ids[start+i-1];
            if (id<0 || id>=SIZE) id=1;
            for (int j=0;j<WIDTH;j++) hidden[i*WIDTH+j]=embedding[id*WIDTH+j]*(float)Math.sqrt(WIDTH);
        }
        for (int b=0;b<LAYERS;b++) {
            for (int i=0;i<=last;i++) project(i,blocks[b]);
            // Earlier output positions in the last block are never consumed.
            for (int i=b==LAYERS-1 ? last : 0;i<=last;i++) attend(i,blocks[b]);
        }
        normalize(last*WIDTH,norm);
        float[] result=new float[SIZE-2];
        linear(x,0,embedding,2*WIDTH,WIDTH,bias,result,0);
        float peak=-Float.MAX_VALUE;
        for (float v:result) peak=Math.max(v,peak);
        double total=0;
        for (int i=0;i<result.length;i++) total+=result[i]=(float)Math.exp(result[i]-peak);
        for (int i=0;i<result.length;i++) result[i]/=total;
        return result;
    }

    synchronized void clear() {
        Arrays.fill(hidden,0);
        Arrays.fill(qkv,0);
        Arrays.fill(weights,0);
        Arrays.fill(x,0);
        Arrays.fill(z,0);
        Arrays.fill(ff,0);
    }
}
