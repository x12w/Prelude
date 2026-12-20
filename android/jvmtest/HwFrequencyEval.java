package com.shurufa.ime;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.font.GlyphVector;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Local font diagnostic for the handwriting prior, not a human handwriting benchmark.
 * Reports counts only. No fonts, glyphs or generated paths are saved.
 */
public final class HwFrequencyEval {
    private static final int SIDE = 154, SIZE=SIDE*SIDE;
    private static final int[] D={-SIDE,1-SIDE,1,SIDE+1,SIDE,SIDE-1,-1,-SIDE-1};
    // Zhang-Suen thinning supplies a centerline for the raster classifier.
    private static void thin(boolean[] pixels) {
        int[] erase=new int[pixels.length];
        boolean changed=true;
        while (changed) {
            changed=false;
            for (int pass=0; pass<2; pass++) {
                int n=0;
                for (int i=SIDE+1;i<SIZE-SIDE-1;i++) if (pixels[i]){
                    int count=0,steps=0;
                    boolean prev=pixels[i+D[7]];
                    for (int d:D) {
                        boolean ink=pixels[i+d];
                        if (ink){count++;if (!prev)steps++;}
                        prev=ink;
                    }
                    if (steps!=1 || count<2 || count>6) continue;
                    boolean t=pixels[i-SIDE],b=pixels[i+SIDE],l=pixels[i-1],r=pixels[i+1];
                    if (pass==0 ? (t&&r&&b || r&&b&&l) : (t&&r&&l || t&&b&&l))continue;
                    erase[n++]=i;
                }
                if (n>0)changed=true;
                for (int i=0;i<n;i++)pixels[erase[i]]=false;
            }
        }
    }
    private static List<float[]> paths(Font font,String word) {
        BufferedImage image=new BufferedImage(SIDE,SIDE,BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g=image.createGraphics();
        g.setFont(font);
        GlyphVector gv=font.createGlyphVector(g.getFontRenderContext(),word);
        Rectangle bounds=gv.getPixelBounds(g.getFontRenderContext(),0,0);
        g.setColor(Color.WHITE);
        g.drawGlyphVector(gv,(SIDE-bounds.width)/2-bounds.x,(SIDE-bounds.height)/2-bounds.y);
        g.dispose();
        boolean[] pixels=new boolean[SIZE];
        for (int j=3;j<SIDE-3;j++)for (int i=3;i<SIDE-3;i++)pixels[j*SIDE+i]=image.getRaster().getSample(i,j,0)>100;
        thin(pixels);
        List<float[]> paths=new ArrayList<>();
        float[] points=new float[2*SIZE];
        // Trace endpoints first, then loops and branches. Prefer straight runs.
        for (int pass=0;pass<2;pass++) for (int i=SIDE+1;i<SIZE-SIDE-1;i++) if (pixels[i]){
            int count=0;
            for (int d:D) if (pixels[i+d])count++;
            if (pass==0&&count>1)continue;
            int p=i,offset=0,len=0;
            while (pixels[p]) {
                points[len++]=p%SIDE;
                points[len++]=p/SIDE;
                pixels[p]=false;
                int chosen=0;
                double best=-10;
                for (int d:D) if (pixels[p+d]){
                    int dx=(p+d)%SIDE-p%SIDE,dy=(p+d)/SIDE-p/SIDE;
                    double score=((p%SIDE-(p-offset)%SIDE)*dx+(p/SIDE-(p-offset)/SIDE)*dy)/Math.hypot(dx,dy);
                    if (score>best){chosen=d;best=score;}
                }
                if (chosen==0)break;
                p+=chosen;offset=chosen;
            }
            if (len>2)paths.add(Arrays.copyOf(points,len));
        }
        return paths;
    }

    private static void perturb(List<float[]> strokes, Random random) {
        double slant=random.nextGaussian()*.07, rot=random.nextGaussian()*.04;
        for (float[] stroke:strokes) {
            float xoff=(float)(random.nextGaussian()*1.9), yoff=(float)(random.nextGaussian()*1.9);
            for (int j=0; j<stroke.length; j+=2) {
                float x=stroke[j]-SIDE/2f, y=stroke[j+1]-SIDE/2f;
                stroke[j]+=xoff+y*slant+.68*random.nextGaussian();
                stroke[j+1]+=yoff+x*rot+.68*random.nextGaussian();
            }
        }
    }

    private static final class Counts {
        int total, visual, labeled, gained, lost;
        final int[] limits={1,3,5,15};
        final int[] before=new int[limits.length], after=new int[limits.length];

        void add(int oldRank, int newRank) {
            total++;
            for (int i=0; i<limits.length; i++) {
                if (oldRank>=0 && oldRank<limits[i]) before[i]++;
                if (newRank>=0 && newRank<limits[i]) after[i]++;
            }
            if (oldRank==0 && newRank!=0) lost++;
            if (oldRank!=0 && newRank==0) gained++;
        }

        void print(String name, String group) {
            StringBuilder line=new StringBuilder(name).append('\t').append(group)
                    .append('\t').append(total).append('\t').append(visual);
            for (int[] values:Arrays.asList(before,after))
                for (int n:values) line.append('\t').append(n);
            System.out.println(line.append('\t').append(labeled).append('\t').append(gained).append('\t').append(lost));
        }
    }

    private static void evaluate(Font font, HwCnn cnn, Neural lm, Handwriting.Readings table) throws Exception {
        Counts ordinary=new Counts(), annotated=new Counts();
        Random random=new Random(23);
        float[] next=lm.nextLogProbs("");
        int stride=Integer.getInteger("stride",1);
        if (stride<1 || stride>cnn.size()) throw new IllegalArgumentException("stride");
        for (int i=0; i<cnn.size(); i+=stride) {
            String word=cnn.charAt(i);
            if (!font.canDisplay(word.charAt(0))) continue;
            Counts counts=table.get(word).isEmpty() ? ordinary : annotated;
            List<float[]> strokes=paths(font,word);
            if (strokes.isEmpty()) continue;
            if (Boolean.getBoolean("jitter")) perturb(strokes,random);
            List<HwCnn.Result> shapes=cnn.classify(strokes,30);
            // Recreate pre-calibration ranking on the same 30 raw shapes.
            Map<String,Double> scores=new HashMap<>();
            List<String> list=new ArrayList<>();
            for (HwCnn.Result r:shapes) {
                list.add(r.ch);
                scores.put(r.ch,r.logp+.5*lm.charLogProb(next,r.ch));
            }
            String best=shapes.get(0).ch;
            if (best.equals(word)) counts.visual++;
            list.sort(Comparator.comparingDouble(s->-scores.get(s)));
            list.subList(15,list.size()).clear();
            int before=list.indexOf(word);
            table.keepVisual(list,best,shapes.get(0).logp-shapes.get(1).logp>=2.3f,true);
            String top=list.get(0);
            cnn.suggestRepeated(strokes,table.repeats,list);
            if (!top.equals(list.get(0))) throw new AssertionError("Component suggestion changed the winner");
            int after=list.indexOf(word);
            counts.add(before,after);
            if (after>=0 && !table.hints(list).get(after).isEmpty()) counts.labeled++;
        }
        if (annotated.labeled!=annotated.after[3] || ordinary.labeled!=0)
            throw new AssertionError("Misaligned handwriting labels");
        ordinary.print(font.getFontName(),"ordinary");
        annotated.print(font.getFontName(),"annotated");
    }

    public static void main(String... args) throws Exception {
        if (args.length==0) throw new IllegalArgumentException("Pass one or more local TTF files");
        Path models=Paths.get("android/models");
        HwCnn cnn=new HwCnn(Files.readAllBytes(models.resolve("hwcnn.onnx")),
                new String(Files.readAllBytes(models.resolve("hwcnn_chars.txt")),"UTF-8"));
        Handwriting.Readings table;
        try (InputStream in=Files.newInputStream(Paths.get("prediction/hand-readings.tsv"))) {
            table=Handwriting.Readings.read(in);
        }
        Neural lm=new Neural(Files.readAllBytes(Paths.get("prediction/candidates.onnx")),
                new String(Files.readAllBytes(Paths.get("data/lm/vocab.txt")),"UTF-8"));
        try {
            System.out.println("font\tgroup\tn\tvisual1\told1\told3\told5\told15\tnew1\tnew3\tnew5\tnew15\tlabeled\tgained1\tlost1");
            for (String path:args)
                evaluate(Font.createFont(Font.TRUETYPE_FONT,new File(path)).deriveFont(128f),cnn,lm,table);
        } finally { lm.close(); }
    }
}
