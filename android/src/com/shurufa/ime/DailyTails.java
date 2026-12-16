package com.shurufa.ime;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Resolve the ambiguous boundary at the Chinese cursor. The last one or
 * two characters may already be the beginning of a word. Only the missing
 * part can be offered. All strings come from the bundled dictionary.
 */
final class DailyTails {
    private static final int SIZE=16384, WIDTH=SIZE-2;
    private final char[] head=new char[SIZE], next=new char[SIZE];

    DailyTails(DailyWords vocab) {
        for (int i=2;i<SIZE;i++) {
            String word=vocab.word(i);
            if (word.length()<2) continue;
            int start=vocab.id(word.substring(0,1));
            if (start>1) {
                next[i]=head[start];
                head[start]=(char)i;
            }
        }
    }

    int positions(int[] input) {
        int n=input.length;
        if (n==0 || input[n-1]<2) return 1;
        if (n>1 && input[n-2]>1) return 3;
        return head[input[n-1]]==0 ? 1 : 2;
    }

    HashMap<String,Double> suggest(DailyWords vocab,int[] h,float[] p,int rows) {
        int n=h.length, last=h[n-1];
        int recent=(rows-2)*WIDTH;
        // For visible A,B there are two complete segmentations, A|B and AB.
        // Compare their joint probability to A|B… and AB… at the same cursor.
        int first=rows==3 ? h[n-2] : 0;
        double left=rows==3 ? p[first-2] : 1;
        double total=left*p[recent+last-2], single=0;
        if (rows==3) {
            int pair=vocab.id(vocab.word(first)+vocab.word(last));
            if (pair>1) total+=p[pair-2];
        }
        HashMap<String,Double> result=new HashMap<>();
        for (int pass=1;pass<rows;pass++) {
            int offset=pass==1 ? recent : 0;
            double prefix=pass==1 ? left : 1;
            for (int i=head[pass==1 ? last : first];i!=0;i=next[i]) {
                String word=vocab.word(i);
                if (pass==2 && (word.length()<=2 || word.charAt(1)!=vocab.word(last).charAt(0))) continue;
                double joint=prefix*p[offset+i-2];
                total+=joint;
                if (word.length()==pass+1) single+=joint;
                if (joint<=.0005*total) continue;
                String rest=word.substring(pass);
                Double old=result.get(rest);
                result.put(rest,old==null ? joint : old+joint);
            }
        }
        if (total<=0) return new HashMap<>();
        for (Iterator<Map.Entry<String,Double>> it=result.entrySet().iterator();it.hasNext();) {
            Map.Entry<String,Double> e=it.next();
            // Single missing characters are much less common in normal
            // word-by-word typing. Discount them most at uncertain cuts.
            boolean lastCharacter=e.getKey().length()==1;
            double evidence=lastCharacter ? .16*e.getValue()/(total-.75*single) :
                    2*e.getValue()/total;
            // Taper weak evidence before it can displace a likely next word.
            double confidence=Math.min(1,evidence/.14);
            double score=(lastCharacter ? 1.5 : 1)*evidence*confidence*confidence;
            if (score<.001) it.remove();
            else e.setValue(score);
        }
        return result;
    }
}
