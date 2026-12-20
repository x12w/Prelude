package com.shurufa.ime;

import android.os.Handler;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** Synthetic pen traces. Exercise the shipping CNN without loading a Pinyin dictionary. */
final class HandwritingTests {
    private static final float[][] EARTH = {{20,34,79,33},{50,8,52,87},{8,89,93,86}};
    private static final float[][] OX = {{29,8,22,29,12,42},{22,27,81,25},{8,54,92,55},{49,4,50,95}};
    private static final float[][] FIRE = {{9,22,26,44},{87,19,65,43},{51,6,49,36,42,60,31,75,6,91},
            {47,42,60,65,76,81,93,90}};
    private static final float[][] WATER = {{8,32,36,31,29,55,22,67,5,83},{50,5,51,89,49,95,34,87},
            {89,24,63,44},{54,31,60,51,72,66,94,82}};

    private static List<float[]> shape(float[][] part, int count, boolean full) {
        List<float[]> paths = new ArrayList<>();
        for (int i=0; i<count; i++) {
            int x = count==3 && i==0 ? 62 : i==count-1 || count==4 && i==1 ? 123 : 0;
            int y = (i<count-2 ? 0 : 122) - (full ? 600 : 0);
            for (float[] stroke : part) {
                float[] p = stroke.clone();
                for (int j=0; j<p.length; j+=2) { p[j]+=x; p[j+1]+=y; }
                paths.add(p);
            }
        }
        return paths;
    }

    private static void draw(List<float[]> paths, boolean full) throws Exception {
        ime.onKey("HW_DOWN");
        view.setInk(paths);
        ime.onStrokes(paths, full ? -1 : 240);
        flush(); // Deliberately leave the auto-commit timer pending.
    }

    private static int position(List<String> words, List<String> labels, String ch, String reading) {
        int i = words.indexOf(ch);
        check(i>=0 && i<labels.size() && labels.get(i).equals(reading),ch+" / "+reading+" "+words+" "+labels);
        return i;
    }

    static void pad() throws Exception {
        Handwriting.Readings table = ShurufaIME.readings();
        check(!view.candidates.isEmpty() && table.get("一").isEmpty(),"ordinary character");
        check(table.hints(Arrays.asList("晟","好","龘","🐖","+","焱","两个")).equals(
                Arrays.asList("shèng/chéng","","dá","","","yàn","")),"labels are not text");
        check(Handwriting.Readings.EMPTY.get("灏").isEmpty(),"optional labels");
        List<String> choice = new ArrayList<>(Arrays.asList("我","在","好","淼"));
        table.keepVisual(choice,"好",true,false);
        check(choice.get(0).equals("我"),"common shape still benefits from context");
        table.keepVisual(choice,"好",true,true);
        check(choice.get(0).equals("好"),"clear common shape beats generic sentence starter");
        table.keepVisual(choice,"淼",false,false);
        check(choice.equals(Arrays.asList("好","淼","我","在")),"uncertain rare shape stays available");
        table.keepVisual(choice,"淼",true,false);
        check(choice.equals(Arrays.asList("淼","好","我","在")),"confident rare shape survives context");
        for (String bad : new String[]{"一\tx\n一\ty\n","甲\ta//b","丙\tyi\t2甲","丁\t1","汉\t"}) {
            try {
                Handwriting.Readings.read(new ByteArrayInputStream(bad.getBytes(StandardCharsets.UTF_8)));
                throw new AssertionError("bad reading accepted");
            } catch (IOException expected) { }
        }
        ime.onKey("CLEAR");
        List<float[]> ox = shape(OX,3,false);
        CountDownLatch gate = pause();
        try {
            ime.onStrokes(ox,240);
            ime.onKey("HW_DOWN");
        } finally { gate.countDown(); }
        settled();
        check(ime.editor.fixed.isEmpty() && view.candidates.isEmpty(),"no commit during a new stroke");

        draw(shape(WATER,3,false), false);
        check(position(view.candidates,view.hints,"淼","miǎo")==0,"native visual best");
        ime.onTool("expand"); settled();
        check(view.isMore() && ime.editor.fixed.isEmpty(),"no auto commit while browsing");
        int index = position(view.groups.get(0),view.moreHints,"淼","miǎo");
        ime.onTool("more:0:"+index); settled();
        check(ime.editor.fixed.equals("淼") && !view.isMore(),"expanded pick is only text");

        draw(ox,false);
        check(position(view.candidates,view.hints,"犇","bēn")==1,"supplement is tap-only");
        String first = first();
        ime.onTool("expand"); ime.onTool("expand"); settled();
        check(ime.editor.fixed.equals("淼"+first),"collapse resumes timer");
        position(view.candidates,view.hints,"犇","bēn");
        ime.onTool("expand"); flush();
        check(view.groups.get(0).size()==15,"retain alternatives after timeout");
        index = position(view.groups.get(0),view.moreHints,"犇","bēn");
        ime.onTool("more:0:"+index); settled();
        check(ime.editor.fixed.equals("淼犇"),"replace, never append pronunciation");

        draw(ox,false);
        gate = pause();
        try {
            ime.onKey("HW_DOWN");
            List<float[]> earth = shape(EARTH,3,false);
            view.setInk(earth);
            ime.onStrokes(earth,240);
            ime.onCandidate(1);
            ime.onTool("expand");
            check(!view.isMore() && ime.editor.fixed.equals("淼犇"),"stale row cannot select a previous shape");
        } finally { gate.countDown(); }
        flush();
        ime.onCandidate(position(view.candidates,view.hints,"垚","yáo")); settled();
        check(ime.editor.fixed.equals("淼犇垚"),"ordinary tap");
        List<float[]> mixed=shape(EARTH,3,false);
        mixed.subList(0,3).clear();
        mixed.addAll(ox.subList(0,4));
        List<String> sentinel = new ArrayList<>(Arrays.asList("一","二"));
        ShurufaIME.loadHandModel(ime).suggestRepeated(mixed,table.repeats,sentinel);
        check(sentinel.equals(Arrays.asList("一","二")),"mixed components are not repeated");

        draw(ox,false);
        ime.onStrokes(Collections.<float[]>emptyList(),240); settled();
        check(view.candidates.isEmpty() && view.hints.isEmpty() && ime.editor.fixed.equals("淼犇垚"),"clear ink");
        TrialTyping trial = new TrialTyping(ime,true);
        TrialTyping.Result r = trial.input("MODE:hand",null,null);
        r = trial.input("INK",r,ox);
        int pick = position(r.labels,r.hints,"犇","bēn");
        r = trial.input("PICK:"+pick,r,null);
        check(r.text.equals("犇") && r.hints.isEmpty(),"isolated trial");
        check(ShurufaIME.engine()==null,"no Pinyin model for handwriting");
    }

    static void full() throws Exception {
        draw(shape(FIRE,3,true),true);
        check(position(view.candidates,view.hints,"焱","yàn")==0,"center full-screen ink");
        draw(shape(FIRE,4,true),true);
        position(view.candidates,view.hints,"燚","yì");
        ime.onTool("expand"); settled();
        position(view.groups.get(0),view.moreHints,"燚","yì");
        ime.onKey("CLEAR"); settled();
        ime.onTool("more:0:1");
        check(!view.isMore() && view.candidates.isEmpty() && view.hints.isEmpty()
                && ime.editor.fixed.equals("淼犇垚"),"stale grid rejected");
        draw(shape(FIRE,3,true),true);
    }
}
