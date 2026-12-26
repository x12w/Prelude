package com.shurufa.ime;

import java.util.Arrays;
import java.util.HashMap;

/**
 * A single causal forward pass over the distinct character prefixes in a
 * short list of pinyin paths. A node can see its ancestors only. Terms with
 * more than one possible segmentation get the sum of those probabilities.
 * Reuse selected probabilities of the two last trees in this input session.
 * The cache holds vocabulary IDs and model outputs only, never editor text.
 */
final class DailyPaths {
    static final int MAX_PATHS=16, MAX_LENGTH=18, MAX_STATES=72;
    private static final int MAX_TERM=5;
    private static final double UNSEEN=Math.exp(-14);

    private DailyPaths() {}

    // Owned by one DailyWords instance and accessed under its lock. Match
    // the entire visible token ancestry, not just the final character, the
    // branch index or its hash. A new sibling can request different labels.
    static final class Cache {
        // Word-lattice and aligned-sentence calls interleave. Saving just
        // one tree makes them evict each other on every keystroke.
        private Tree newest, previous;

        void clear() { newest=previous=null; }

        void reuse(int root,int size,int[] token,int[] parent,int[][] labels,int[] counts,
                   int width,float[] values,boolean[] hits) {
            if (newest!=null) newest.reuse(root,size,token,parent,labels,counts,width,values,hits);
            if (previous!=null) previous.reuse(root,size,token,parent,labels,counts,width,values,hits);
        }

        void save(int root,int size,int[] token,int[] parent,int[][] labels,int[] counts,
                  int width,float[] values) {
            previous=newest;
            newest=new Tree(root,size,token,parent,labels,counts,width,values);
        }
    }

    private static final class Tree {
        final int root, size, width;
        final int[] token, parent, counts;
        final int[][] labels;
        final float[] values;

        Tree(int root,int size,int[] token,int[] parent,int[][] labels,int[] counts,
             int width,float[] values) {
            this.root=root;
            this.size=size;
            this.token=token;
            this.parent=parent;
            this.labels=labels;
            this.counts=counts;
            this.width=width;
            this.values=values;
        }

        void reuse(int start,int n,int[] ids,int[] parents,int[][] wanted,int[] lengths,
                   int stride,float[] dest,boolean[] hits) {
            if (start!=root) return;
            for (int i=1;i<=root;i++) if (token[i]!=ids[i]) return;
            int[] previous=new int[n];
            previous[root]=root;
            for (int i=root;i<n;i++) {
                if (i!=root) {
                    int ancestor=previous[parents[i]];
                    int j=ancestor+1;
                    while (j<size && (parent[j]!=ancestor || token[j]!=ids[i])) j++;
                    previous[i]=j;
                    if (j>=size) continue;
                }
                int row=i-root, old=previous[i]-root;
                if (hits[row] || lengths[row]>counts[old]) continue;
                int k=0;
                for (;k<lengths[row];k++) {
                    int j=0;
                    while (j<counts[old] && labels[old][j]!=wanted[row][k]) j++;
                    if (j==counts[old]) break;
                    dest[row*stride+k]=values[old*width+j];
                }
                hits[row]=k==lengths[row];
            }
        }
    }

    static double[] score(DailyAttention model,DailyWords words,int[] context,String[] texts,int span,Cache cache) {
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
        float[] p=new float[rows*width];
        boolean[] hits=new boolean[rows];
        cache.reuse(root,n,token,parent,labels,counts,width,p,hits);
        int missing=0;
        boolean[] needed=new boolean[n];
        for (int i=root;i<n;i++) if (!hits[i-root]) {
            missing++;
            for (int j=i;j>=0 && !needed[j];j=parent[j]) needed[j]=true;
        }
        if (missing!=0) {
            // PLQ reads the final 'missing' rows. Positions and visibility
            // are explicit inputs, so cached ancestors can go first and
            // branches with no missing descendant can be omitted entirely.
            int[] slot=new int[n];
            int count=0;
            for (int i=0;i<n;i++) if (needed[i] && (i<root || hits[i-root])) slot[i]=count++;
            int offset=count;
            for (int i=root;i<n;i++) if (!hits[i-root]) slot[i]=count++;
            long[] choices=new long[missing*width], input=new long[count*stride];
            float[] mask=new float[count*count];
            Arrays.fill(mask,-10000);
            for (int i=0;i<n;i++) if (needed[i]) {
                int at=slot[i];
                input[at*stride]=token[i];
                if (stride==3) input[at*stride+1]=suffix(words,token,parent,i);
                input[at*stride+stride-1]=depth[i];
                for (int j=i;j>=0;j=parent[j]) mask[at*count+slot[j]]=0;
                if (at>=offset) {
                    int row=i-root;
                    for (int j=0;j<counts[row];j++) choices[(at-offset)*width+j]=labels[row][j];
                }
            }
            float[] fresh=model.branches(input,mask,count,choices,missing);
            if (fresh==null) return null;
            for (int row=0;row<rows;row++) if (!hits[row]) {
                System.arraycopy(fresh,(slot[root+row]-offset)*width,p,row*width,counts[row]);
            }
        }
        cache.save(root,n,token,parent,labels,counts,width,p);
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
