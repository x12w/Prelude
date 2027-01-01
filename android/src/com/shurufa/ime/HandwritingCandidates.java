package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Shared recognition, rescoring and visual safeguards for both keyboard surfaces. */
final class HandwritingCandidates {
    static final int LIVE_LIMIT = 15;
    static final int POOL = 30;
    private static final int PREVIEW_LIMIT = 20;
    private static final double HW_LM_WEIGHT = 0.2;
    private static final double CNN_LM_WEIGHT = 0.5;

    private HandwritingCandidates() {}

    private static List<String> ranked(String[] labels, final double[] scores, int limit) {
        Integer[] order=new Integer[labels.length];
        for (int i=0;i<order.length;i++) order[i]=i;
        Arrays.sort(order,new Comparator<Integer>() {
            public int compare(Integer a,Integer b) { return Double.compare(scores[b],scores[a]); }
        });
        List<String> out=new ArrayList<>();
        for (int i=0;i<Math.min(limit,order.length);i++) out.add(labels[order[i]]);
        return out;
    }

    // The offline calibration tool can reuse a single distribution over many traces.
    static List<String> rank(List<HwCnn.Result> shapes, Neural model, float[] next, int limit) {
        if (next==null) {
            List<String> out=new ArrayList<>();
            for (int i=0;i<Math.min(limit,shapes.size());i++) out.add(shapes.get(i).ch);
            return out;
        }
        String[] labels=new String[shapes.size()];
        double[] scores=new double[labels.length];
        for (int i=0;i<labels.length;i++) {
            HwCnn.Result item=shapes.get(i);
            labels[i]=item.ch;
            scores[i]=item.logp+CNN_LM_WEIGHT*model.charLogProb(next,item.ch);
        }
        return ranked(labels,scores,limit);
    }

    static void protect(Handwriting.Readings readings, List<HwCnn.Result> shapes,
                        List<String> out, boolean noContext) {
        if (shapes.isEmpty()) return;
        boolean clear=shapes.size()==1 || shapes.get(0).logp-shapes.get(1).logp>=2.3f;
        readings.keepVisual(out,shapes.get(0).ch,clear,noContext);
    }

    static List<String> preview(HwCnn net, List<float[]> ink, Handwriting.Readings readings) throws Exception {
        return cnn(net,ink,readings,null,"",null,PREVIEW_LIMIT,PREVIEW_LIMIT);
    }

    static List<String> live(HwCnn net, Handwriting fallback, List<float[]> ink, float side,
                             Handwriting.Readings readings, Neural model, String context,
                             BooleanSupplier active) throws Exception {
        if (net!=null) return cnn(net,ink,readings,model,context,active,POOL,LIVE_LIMIT);
        float sd=side>0 ? side : 300f;
        List<Handwriting.Result> shapes=fallback.classify(side>0 ? Handwriting.centerX(ink,sd)
                : Handwriting.boxFit(ink,sd,0.85f),sd,sd,POOL);
        if (!active.getAsBoolean()) return null;
        String[] labels=new String[shapes.size()];
        for (int i=0;i<labels.length;i++) labels[i]=shapes.get(i).ch;
        float[] lm=model==null || labels.length==0 ? null : model.scoreBatch(context,labels);
        double[] scores=new double[labels.length];
        for (int i=0;i<labels.length;i++)
            scores[i]=shapes.get(i).score+(lm==null ? 0 : HW_LM_WEIGHT*lm[i]);
        List<String> out=ranked(labels,scores,LIVE_LIMIT);
        if (labels.length>0) readings.keepVisual(out,labels[0],false,context.isEmpty());
        return out;
    }

    private static List<String> cnn(HwCnn net, List<float[]> ink, Handwriting.Readings readings,
                                    Neural model, String context, BooleanSupplier active,
                                    int pool, int limit) throws Exception {
        List<HwCnn.Result> shapes=net.classify(ink,pool);
        if (active!=null && !active.getAsBoolean()) return null;
        float[] next=model==null ? null : model.nextLogProbs(context);
        List<String> out=rank(shapes,model,next,limit);
        protect(readings,shapes,out,context.isEmpty());
        if (active!=null && !active.getAsBoolean()) return null;
        net.suggestRepeated(ink,readings.repeats,out);
        return out;
    }
}
