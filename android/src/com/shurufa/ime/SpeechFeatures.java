package com.shurufa.ime;

/**
 * Kaldi style log mel filter bank, as used to train the speech models: 25 ms povey windows every
 * 10 ms, 0.97 pre-emphasis, no dither and frames centred on their step (snip_edges=false).
 * Samples are scaled to -1..1. Belongs to one thread.
 */
final class SpeechFeatures {
    static final int BINS=80;
    private static final int FRAME=400, SHIFT=160, SIZE=512;
    private static final double FLOOR=1.1920928955078125e-7;

    private final double[] window=new double[FRAME];
    private final double[] cos=new double[SIZE/2], sin=new double[SIZE/2];
    private final double[] re=new double[SIZE], im=new double[SIZE], power=new double[SIZE/2];
    /** The first FFT bin of each triangle, then its weights. */
    private final int[] first=new int[BINS];
    private final double[][] weight=new double[BINS][];

    SpeechFeatures(double low,double high) {
        for (int i=0;i<FRAME;i++) window[i]=Math.pow(.5-.5*Math.cos(2*Math.PI*i/(FRAME-1)),.85);
        for (int i=0;i<SIZE/2;i++) { cos[i]=Math.cos(2*Math.PI*i/SIZE); sin[i]=-Math.sin(2*Math.PI*i/SIZE); }
        double bottom=mel(low), step=(mel(high)-bottom)/(BINS+1);
        for (int b=0;b<BINS;b++) {
            double left=bottom+b*step, centre=left+step, right=centre+step;
            int from=-1, to=0;
            double[] w=new double[SIZE/2];
            for (int k=0;k<SIZE/2;k++) {
                double m=mel(k*(double)SpeechEngine.SAMPLE_RATE/SIZE);
                if (m<=left || m>=right) continue;
                w[k]=m<=centre ? (m-left)/step : (right-m)/step;
                if (from<0) from=k;
                to=k+1;
            }
            first[b]=Math.max(0,from);
            weight[b]=java.util.Arrays.copyOfRange(w,first[b],Math.max(first[b],to));
        }
    }

    private static double mel(double hz) { return 1127*Math.log(1+hz/700); }

    static int frames(int samples) { return (samples+SHIFT/2)/SHIFT; }

    /** @return frames(count) rows of BINS values. */
    float[] compute(short[] samples,int from,int count) {
        int rows=count<1 ? 0 : frames(count);
        float[] out=new float[rows*BINS];
        double[] frame=new double[FRAME];
        for (int r=0;r<rows;r++) {
            int start=r*SHIFT+SHIFT/2-FRAME/2;
            double mean=0;
            for (int i=0;i<FRAME;i++) {
                int at=start+i;
                // Sound beyond either end is the mirrored sound.
                while (at<0 || at>=count) at=at<0 ? -at-1 : 2*count-1-at;
                mean+=frame[i]=samples[from+at]/32768.0;
            }
            mean/=FRAME;
            for (int i=0;i<FRAME;i++) frame[i]-=mean;
            for (int i=FRAME-1;i>0;i--) frame[i]-=.97*frame[i-1];
            frame[0]-=.97*frame[0];
            java.util.Arrays.fill(re,0);
            java.util.Arrays.fill(im,0);
            for (int i=0;i<FRAME;i++) re[i]=frame[i]*window[i];
            transform();
            for (int k=0;k<SIZE/2;k++) power[k]=re[k]*re[k]+im[k]*im[k];
            for (int b=0;b<BINS;b++) {
                double sum=0;
                double[] w=weight[b];
                for (int k=0;k<w.length;k++) sum+=w[k]*power[first[b]+k];
                out[r*BINS+b]=(float)Math.log(Math.max(sum,FLOOR));
            }
        }
        return out;
    }

    private void transform() {
        for (int i=1,j=0;i<SIZE;i++) {
            int bit=SIZE>>1;
            for (;(j&bit)!=0;bit>>=1) j^=bit;
            j^=bit;
            if (i<j) { double t=re[i]; re[i]=re[j]; re[j]=t; }
        }
        for (int n=2;n<=SIZE;n<<=1) {
            int half=n/2, step=SIZE/n;
            for (int at=0;at<SIZE;at+=n) for (int k=0;k<half;k++) {
                int a=at+k, b=a+half;
                double c=cos[k*step], s=sin[k*step];
                double x=re[b]*c-im[b]*s, y=re[b]*s+im[b]*c;
                re[b]=re[a]-x; im[b]=im[a]-y;
                re[a]+=x; im[a]+=y;
            }
        }
    }
}
