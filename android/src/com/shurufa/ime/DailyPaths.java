package com.shurufa.ime;

import java.util.Arrays;
import java.util.HashMap;

/**
 * A single causal forward pass over the distinct character prefixes in a
 * short list of pinyin paths. A node can see its ancestors only. Terms with
 * more than one possible segmentation get the sum of those probabilities.
 * Nothing about this tree is retained after the query.
 */
final class DailyPaths {
    static final int MAX_PATHS=16, MAX_LENGTH=18, MAX_STATES=72;
    private static final int MAX_TERM=5;
    private static final double UNSEEN=Math.exp(-14);

    private DailyPaths() {}

    static double[] score(DailyAttention model,DailyWords words,int[] context,String[] texts,int span) {
        if (!model.paths || texts.length<2 || texts.length>MAX_PATHS) return null;
        int root=Math.min(context.length,Math.min(span,model.window-MAX_LENGTH));
        if (root<0) return null;
        int[] parent=new int[root+MAX_STATES], token=new int[parent.length], depth=new int[parent.length];
        System.arraycopy(context,context.length-root,token,1,root);
        for (int i=0;i<=root;i++) {
            parent[i]=i-1;
            depth[i]=i;
        }

        // The root is the last history character or BOS. Terminal characters need
        // no new state, as no further prediction is requested from them.
        HashMap<String,Integer> nodes=new HashMap<>();
        int n=root+1, width=0;
        int[][] labels=new int[MAX_STATES][], edges=new int[texts.length][];
        int[] counts=new int[MAX_STATES];
        for (int i=0;i<texts.length;i++) {
            String path=texts[i];
            int len=path.length(), pos=root;
            if (len<1 || len>MAX_LENGTH) return null;
            edges[i]=new int[len*MAX_TERM];
            for (int j=0;j<len;j++) {
                int row=pos-root;
                if (labels[row]==null) labels[row]=new int[MAX_TERM*texts.length];
                for (int k=1;k<=MAX_TERM && j+k<=len;k++) {
                    int label=words.id(path.substring(j,j+k))-2;
                    if (label<0) continue;
                    int col=0;
                    while (col<counts[row] && labels[row][col]!=label) col++;
                    if (col==counts[row]) {
                        labels[row][counts[row]++]=label;
                        width=Math.max(width,counts[row]);
                    }
                    // Reserve zero for an unknown or non-existent edge.
                    edges[i][j*MAX_TERM+k-1]=1+row*(MAX_TERM*MAX_PATHS)+col;
                }
                if (j+1==len) break;
                String prefix=path.substring(0,j+1);
                Integer child=nodes.get(prefix);
                if (child==null) {
                    if (n>=parent.length) return null;
                    child=n++;
                    parent[child]=pos;
                    depth[child]=j+1+root;
                    token[child]=words.id(path.substring(j,j+1));
                    nodes.put(prefix,child);
                }
                pos=child;
            }
        }
        if (width==0) return null;
        int rows=n-root, stride=model.lexical() ? 3 : 2;
        long[] choices=new long[rows*width], input=new long[n*stride];
        float[] mask=new float[n*n];
        Arrays.fill(mask,-10000);
        for (int i=0;i<n;i++) {
            input[i*stride]=token[i];
            if (stride==3) input[i*stride+1]=suffix(words,token,parent,i);
            input[i*stride+stride-1]=depth[i];
            for (int p=i;p>=0;p=parent[p]) mask[i*n+p]=0;
            if (i>=root) {
                int row=i-root;
                for (int j=0;j<counts[row];j++) choices[row*width+j]=labels[row][j];
            }
        }
        float[] p=model.branches(input,mask,n,choices,rows);
        if (p==null) return null;
        double[] scores=new double[texts.length], mass=new double[MAX_LENGTH+1];
        for (int i=0;i<texts.length;i++) {
            int length=texts[i].length();
            Arrays.fill(mass,0);
            mass[0]=1;
            for (int j=0;j<length;j++) {
                for (int k=1;k<=MAX_TERM && j+k<=length;k++) {
                    int index=edges[i][j*MAX_TERM+k-1]-1;
                    double prob;
                    if (index<0) prob=k==1 ? UNSEEN : 0;
                    else prob=p[index/(MAX_TERM*MAX_PATHS)*width+index%(MAX_TERM*MAX_PATHS)];
                    mass[j+k]+=mass[j]*prob;
                }
            }
            scores[i]=Math.log(Math.max(1.e-100,mass[length]));
        }
        return scores;
    }

    // The longest vocabulary entry ending *here*, even at a fork.
    private static int suffix(DailyWords words,int[] token,int[] parent,int i) {
        int selected=token[i];
        StringBuilder visible=new StringBuilder(MAX_TERM);
        for (int k=0;k<MAX_TERM && i>=0;k++,i=parent[i]) {
            int id=token[i];
            if (id<=1 || words.word(id).length()!=1) break;
            visible.insert(0,words.word(id));
            if (k>0) {
                int word=words.id(visible.toString());
                if (word>1) selected=word;
            }
        }
        return selected;
    }
}
