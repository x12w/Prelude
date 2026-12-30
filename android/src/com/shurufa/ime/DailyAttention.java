package com.shurufa.ime;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Arrays;
import java.util.Collections;

import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

/** Causal graph embedded in built-in assets only. The
 * downloadable packs use data-only tensors and cannot select an operator graph. */
final class DailyAttention {
    static final int MAGIC=0x504c5131; // PLQ1
    static final int LEXICAL=0x504c5132; // PLQ2, interleaved character and dictionary IDs
    static final int PATHS=0x504c5133; // PLQ3, shared history and independent candidate branches
    final int window;
    final boolean paths;
    private final int size;
    private final boolean lexical;
    private final OrtEnvironment env;
    private final OrtSession session;
    private boolean failed;

    DailyAttention(DataInputStream in,int size,int format) throws IOException {
        if ((size!=16384 && (size!=12288 || format!=MAGIC)) || in.readInt()!=size) throw new IOException("PLQ vocabulary");
        this.size=size;
        paths=format==PATHS;
        window=in.readInt();
        int length=in.readInt();
        // Only the Mandarin shared-prefix graph uses the wider 6-head network.
        int limit=paths && size==16384 && window==64 ? 6000000 : 3500000;
        if ((window!=32 && !(size==16384 && window==64)) || paths && window!=64 || length<1 || length>limit)
            throw new IOException("PLQ size");
        byte[] asset=new byte[length];
        in.readFully(asset);
        if (in.read()!=-1) throw new IOException("PLQ trailing bytes");
        try (OrtSession.SessionOptions o=new OrtSession.SessionOptions()) {
            // Avoid additional rounding from fused low precision operations.
            o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            o.setIntraOpNumThreads(paths ? 2 : 1);
            o.setInterOpNumThreads(1);
            o.addConfigEntry("session.intra_op.allow_spinning","0");
            // Only PLQ3 repeatedly scores branches. DailyPaths caps the tree
            // at 72 states plus history, so its scratch buffer can be reused.
            o.setCPUArenaAllocator(paths);
            // Fold the fixed dequantized weights in the PLQ3 path model.
            // Leave the streaming and legacy formats on their original plan.
            if (paths) {
                o.addConfigEntry("session.disable_quant_qdq", "1");
                // Keep fixed tensors out of the growing scratch arena.
                o.addConfigEntry("session.use_device_allocator_for_initializers", "1");
            }
            o.setMemoryPatternOptimization(false);
            env=OrtEnvironment.getEnvironment();
            OrtSession created=env.createSession(asset,o);
            try {
                if (created.getNumInputs()!=(paths ? 3 : 1) || created.getNumOutputs()!=1
                        || !created.getInputNames().contains("ids")
                        || !created.getOutputNames().contains("probabilities"))
                    throw new IOException("PLQ signature");
                TensorInfo input=(TensorInfo)created.getInputInfo().get("ids").getInfo();
                TensorInfo output=(TensorInfo)created.getOutputInfo().get("probabilities").getInfo();
                lexical=format==LEXICAL || paths && Arrays.equals(input.getShape(),new long[]{-1,3});
                long[] dims=paths ? new long[]{-1,lexical ? 3 : 2} : lexical ? new long[]{-1,2} : new long[]{-1};
                if (input.type!=OnnxJavaType.INT64 || output.type!=OnnxJavaType.FLOAT
                        || !Arrays.equals(input.getShape(),dims)
                        || !Arrays.equals(output.getShape(),paths ? new long[]{-1,-1} : new long[]{1,size-2}))
                    throw new IOException("PLQ shape");
                if (paths) {
                    for (String name:new String[]{"mask","choices"}) {
                        TensorInfo info=(TensorInfo)created.getInputInfo().get(name).getInfo();
                        if (info.type!=("mask".equals(name) ? OnnxJavaType.FLOAT : OnnxJavaType.INT64)
                                || !Arrays.equals(info.getShape(),new long[]{-1,-1}))
                            throw new IOException("PLQ branch input");
                    }
                }
            } catch (Exception | LinkageError bad) {
                created.close();
                throw bad;
            }
            session=created;
        } catch (Exception | LinkageError bad) { throw new IOException("PLQ unavailable",bad); }
    }

    // Every match ends at the current character. In particular a future
    // dictionary word cannot change any ID used for an earlier position.
    static long[] lexicalIds(int[] history,int start,DailyWords words) {
        long[] result=new long[2*(history.length-start+1)];
        StringBuilder visible=new StringBuilder(5);
        int pos=2;
        for (int i=start;i<history.length;i++) {
            int id=history[i];
            if (id<1 || id>=16384) id=1;
            int selected=id;
            if (id==1 || words.word(id).length()!=1) {
                visible.setLength(0);
            } else {
                if (visible.length()==5) visible.deleteCharAt(0);
                visible.append(words.word(id));
                for (int j=0;j<visible.length()-1;j++) {
                    int term=words.id(visible.substring(j));
                    if (term>1) { selected=term; break; }
                }
            }
            result[pos++]=id;
            result[pos++]=selected;
        }
        return result;
    }

    float[] next(int[] history,DailyWords words) { return next(history,words,1); }

    // The final row is the regular next-word distribution. Earlier rows
    // read the same causal states without re-running the history encoder.
    synchronized float[] next(int[] history,DailyWords words,int positions) {
        if (failed) return null;
        int start=Math.max(0,history.length-window);
        for (int i=history.length-1;i>=start;i--) {
            if (history[i]==0) { start=i+1; break; }
        }
        long[] ids=lexical ? lexicalIds(history,start,words) : new long[history.length-start+1];
        if (!lexical) for (int i=start;i<history.length;i++) {
            int id=history[i];
            ids[i-start+1]=id>0 && id<size ? id : 1;
        }
        int n=history.length-start+1;
        float[] p;
        if (paths) {
            int stride=lexical ? 3 : 2;
            long[] rows=new long[stride*n];
            float[] mask=new float[n*n];
            for (int i=0;i<n;i++) {
                rows[i*stride]=ids[lexical ? 2*i : i];
                if (lexical) rows[i*stride+1]=ids[2*i+1];
                rows[i*stride+stride-1]=i;
                Arrays.fill(mask,i*n+i+1,(i+1)*n,-10000);
            }
            if (positions<1 || positions>3 || positions>n) return null;
            p=readBranches(rows,mask,n,Full.labels(positions),positions);
        } else {
            long[] dims=lexical ? new long[]{n,2} : new long[]{n};
            try (OnnxTensor x=OnnxTensor.createTensor(env,LongBuffer.wrap(ids),dims);
                 OrtSession.Result result=session.run(Collections.singletonMap("ids",x))) {
                p=read(result,1,size-2);
            } catch (Exception | LinkageError unavailable) {
                failed=true;
                return null;
            }
        }
        if (p==null) return null;
        for (int from=0;from<p.length;from+=size-2) {
            double sum=0;
            for (int i=from;i<from+size-2;i++) sum+=p[i];
            if (Math.abs(sum-1.)>.001) { failed=true; return null; }
        }
        return p;
    }

    private static final class Full {
        // A single immutable sequence of output indices. A direct view avoids
        // allocating and copying up to 384 KiB for each cursor movement.
        private static final LongBuffer LABELS=ByteBuffer.allocateDirect(3*(16384-2)*8)
                .order(ByteOrder.nativeOrder()).asLongBuffer();
        static {
            for (int i=0;i<LABELS.capacity();i++) LABELS.put(i,i%(16384-2));
        }
        static LongBuffer labels(int rows) {
            LongBuffer result=LABELS.duplicate();
            result.limit(rows*(16384-2));
            return result;
        }
    }

    private static float[] read(OrtSession.Result result,int rows,int columns) throws IOException {
        OnnxTensor y=(OnnxTensor)result.get(0);
        if (!Arrays.equals(y.getInfo().getShape(),new long[]{rows,columns})) throw new IOException("PLQ shape");
        float[] p=new float[rows*columns];
        y.getFloatBuffer().get(p);
        for (float v:p) if (!(v>=0 && v<=1)) throw new IOException("PLQ value");
        return p;
    }

    boolean lexical() { return lexical; }

    synchronized float[] branches(long[] ids,float[] mask,int n,long[] choices,int rows) {
        return readBranches(ids,mask,n,LongBuffer.wrap(choices),rows);
    }

    private float[] readBranches(long[] ids,float[] mask,int n,LongBuffer choices,int rows) {
        if (failed || !paths) return null;
        int columns=choices.remaining()/rows;
        try (OnnxTensor x=OnnxTensor.createTensor(env,LongBuffer.wrap(ids),new long[]{n,lexical ? 3 : 2});
             OnnxTensor m=OnnxTensor.createTensor(env,FloatBuffer.wrap(mask),new long[]{n,n});
             OnnxTensor y=OnnxTensor.createTensor(env,choices,new long[]{rows,columns})) {
            HashMap<String,OnnxTensor> feed=new HashMap<>();
            feed.put("ids",x);
            feed.put("mask",m);
            feed.put("choices",y);
            try (OrtSession.Result result=session.run(feed)) { return read(result,rows,columns); }
        } catch (Exception | LinkageError unavailable) {
            // A scorer failure must not crash the decoder.
            if (rows==1) failed=true;
            return null;
        }
    }

    synchronized void close() {
        failed=true;
        try { session.close(); } catch (Exception ignored) { }
    }
}
