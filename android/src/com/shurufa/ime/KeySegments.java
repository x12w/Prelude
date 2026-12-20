package com.shurufa.ime;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.Collections;

/** Boundary scores for unlabeled QWERTY/T9 input. One pass, no editor text.
 * Only complete dictionary syllables and explicit initials are legal edges. */
final class KeySegments implements AutoCloseable {
    private final OrtEnvironment env;
    private final OrtSession model;
    private boolean disabled;

    KeySegments(InputStream in) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        byte[] buffer=new byte[16384];
        for (int read;(read=in.read(buffer))!=-1;) {
            if (bytes.size()+read>1024*1024) throw new IOException("混拼模型过大");
            bytes.write(buffer,0,read);
        }
        try (OrtSession.SessionOptions options=new OrtSession.SessionOptions()) {
            env=OrtEnvironment.getEnvironment();
            options.setIntraOpNumThreads(1);
            options.setMemoryPatternOptimization(false);
            model=env.createSession(bytes.toByteArray(),options);
            if (!model.getInputNames().equals(Collections.singleton("ids"))
                    || !model.getOutputNames().equals(Collections.singleton("scores"))) {
                model.close();
                throw new IOException("混拼模型接口不匹配");
            }
        } catch (Exception | LinkageError ex) { throw new IOException("混拼模型不可用",ex); }
    }

    static final class Split {
        final String[] parts;
        final int abbreviated, kind;
        final double probability, confidence;

        Split(String[] parts,int abbreviated,int kind,double probability,double confidence) {
            this.kind=kind;
            this.parts=parts;
            this.abbreviated=abbreviated;
            this.probability=probability;
            this.confidence=confidence;
        }
    }

    synchronized Split split(String code,boolean nine,AlignedInitials aligned) {
        int n=code.length();
        if (disabled || n<4 || n>40) return null;
        long[] ids=new long[n];
        for (int i=0;i<n;i++) {
            char c=code.charAt(i);
            if (nine ? c<'2' || c>'9' : c<'a' || c>'z') return null;
            ids[i]=nine ? 25+c-'0' : 1+c-'a';
        }
        try (OnnxTensor input=OnnxTensor.createTensor(env,LongBuffer.wrap(ids),new long[]{1,n});
             OrtSession.Result result=model.run(Collections.singletonMap("ids",input))) {
            OnnxTensor scores=(OnnxTensor)result.get(0);
            if (!Arrays.equals(scores.getInfo().getShape(),new long[]{1,n,13}))
                throw new IOException("混拼输出长度错误");
            return decode(code,nine,aligned,scores.getFloatBuffer());
        } catch (Exception | LinkageError ex) {
            disabled=true;
            return null;
        }
    }

    private static Split decode(String code,boolean nine,AlignedInitials aligned,FloatBuffer scores)
            throws IOException {
        int n=code.length();
        double[] modes=new double[4];
        double normalizer=0;
        for (int i=0;i<n;i++) {
            int offset=13*i;
            double max=Double.NEGATIVE_INFINITY;
            for (int j=0;j<13;j++) {
                float score=scores.get(offset+j);
                if (!Float.isFinite(score)) throw new IOException("混拼模型分数错误");
                if (j<9) max=Math.max(max,score);
                else modes[j-9]+=score/n;
            }
            double sum=0;
            for (int j=0;j<9;j++) sum+=Math.exp(scores.get(offset+j)-max);
            normalizer+=max+Math.log(sum)-scores.get(offset);
        }
        // An edge replaces the continuation logit at its first position.
        // The common sum of all continuation logits cancels across paths.
        double[] best=new double[n+1];
        int[] steps=new int[n];
        for (int i=n-1;i>=0;i--) {
            best[i]=Double.NEGATIVE_INFINITY;
            for (int j=1;j<=8;j++) {
                int size=j<=2 ? j : j-2;
                if (i+size>n) continue;
                double weight=scores.get(13*i+j)-scores.get(13*i)+best[i+size];
                if (weight<=best[i]) continue;
                if (j==2) {
                    char b=nine ? '4' : 'h';
                    if (code.charAt(i+1)!=b || (nine ? "927" : "zcs").indexOf(code.charAt(i))<0) continue;
                } else if (j==1) {
                    if (!nine && "iuv".indexOf(code.charAt(i))>=0) continue;
                } else if (!aligned.hasSyllable(code.substring(i,i+size))) continue;
                best[i]=weight;
                steps[i]=j<=2 ? -size : size;
            }
        }
        if (!Double.isFinite(best[0])) return null;
        int count=0, mask=0;
        for (int i=0;i<n;i+=Math.abs(steps[i])) {
            if (steps[i]==0 || count>=12) return null;
            if (steps[i]<0) mask|=1<<count;
            count++;
        }
        if (count<3) return null;
        int kind=mask==0 ? 0 : mask==(1<<count)-1 ? 1 : mask==1<<(count-1) ? 2 : 3;
        double sum=0;
        for (double score:modes) sum+=Math.exp(score-modes[kind]);
        String[] parts=new String[count];
        for (int i=0,at=0;i<count;i++) {
            int end=at+Math.abs(steps[at]);
            parts[i]=code.substring(at,end);
            at=end;
        }
        return new Split(parts,mask,kind,1/sum,(best[0]-normalizer)/n);
    }

    @Override public synchronized void close() {
        disabled=true;
        try { model.close(); } catch (Exception ignored) { }
    }
}
