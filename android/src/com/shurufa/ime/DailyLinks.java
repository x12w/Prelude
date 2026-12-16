package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Map;

/** Sparse training-only continuations keyed by a character suffix, optionally
 * paired with an earlier dictionary word. See training/daily/count_links.cpp. */
final class DailyLinks {
    private static final long MASK=(1L<<46)-1;
    // PLS5 adds direct whole terms outside the neural vocabulary. The
    // remaining bits contain 2..4 exact character IDs, oldest first.
    private static final long DIRECT=1L<<56;
    private final long[] groups;
    private final char[] terms;
    private final byte[] levels;
    private final Pairs topics, adjacent;
    private final String[] extra;
    private final DailyReuse reuse;
    // PLS6. The squared bytes estimate the distribution of the first
    // key after a complete word, in the same order as the word softmax.
    final byte[] onsets;

    int localWindow(int length) { return reuse==null ? length : Math.min(length,50); }
    boolean wordEndings() { return extra!=null; }

    Map<String,Double> earlier(int[] history,int boundary,String current,DailyWords vocab,DailyWords.Scores scores) {
        return reuse.earlier(history,boundary,current,vocab,scores);
    }

    /** Compressed rows of conditional evidence, always in the same vocabulary. */
    private static final class Pairs {
        final int[] offsets=new int[16385];
        final short[] ids;
        final byte[] values;

        Pairs(DataInputStream in, int limit) throws IOException {
            int n=in.readInt();
            if (n<1 || n>limit) throw new IOException("PLS2 size");
            for (int i=1;i<offsets.length;i++) {
                int count=in.readUnsignedShort();
                if (count>1024 || i<=2 && count!=0) throw new IOException("PLS2 count");
                offsets[i]=offsets[i-1]+count;
            }
            if (offsets[16384]!=n) throw new IOException("PLS2 index");
            ids=new short[n];
            for (int id=2;id<16384;id++) {
                int previous=1;
                for (int i=offsets[id];i<offsets[id+1];i++) {
                    int value=ids[i]=in.readShort();
                    if (value<=previous || value>=16384) throw new IOException("PLS2 entries");
                    previous=value;
                }
            }
            values=new byte[n];
            in.readFully(values);
            for (byte b:values) if (b==0) throw new IOException("PLS2 weight");
        }

        void merge(int id,byte[] result) {
            for (int i=offsets[id];i<offsets[id+1];i++) {
                int j=ids[i]-2;
                if ((values[i]&255)>(result[j]&255)) result[j]=values[i];
            }
        }
    }

    private static boolean validPrefix(long group,DailyWords vocab) {
        if (group>=2*DIRECT || group<DIRECT+(1<<14)) return false;
        for (long x=group-DIRECT;x>0;x>>=14) {
            int id=(int)(x&16383);
            if (id<2 || vocab.word(id).length()!=1) return false;
        }
        return true;
    }

    DailyLinks(InputStream asset, byte[] vocabulary, DailyWords vocab) throws IOException {
        DataInputStream in=new DataInputStream(new BufferedInputStream(asset,65536));
        int format=in.readInt();
        boolean direct=format==0x504c5335 || format==0x504c5336;
        boolean extended=direct || format==0x504c5334;
        if (format!=0x504c5331 && format!=0x504c5332 && !extended) throw new IOException("PLS magic");
        for (byte b:vocabulary) if (b!=in.readByte()) throw new IOException("PLS1 vocabulary");
        int n=in.readInt();
        if (n<1 || n>210000) throw new IOException("PLS1 length");
        groups=new long[n];
        terms=new char[n];
        levels=new byte[n];
        int runs=0;
        for (int i=0;i<n;i++) {
            long g=groups[i]=in.readLong();
            int t=terms[i]=in.readChar();
            levels[i]=in.readByte();
            boolean same=i>0 && g==groups[i-1];
            runs=same ? runs+1 : 1;
            // IDs 2..16383 are predictions. Bit 14 indicates a cut into
            // a known word. Bit 15 selects a supplementary word instead.
            if (g>=DIRECT) {
                if (!direct || t<32768 || !validPrefix(g,vocab)) throw new IOException("PLS5 prefix");
            } else if (g>>46<1 || g>>46>7 || t>=32768 && (!extended || g>>46>5))
                throw new IOException("PLS group");
            if (t<2 || t==16384 || t==16385 || levels[i]==0 || runs>128
                    || t>=16384 && t<32768 && vocab.word(t&16383).length()<3
                    || i>0 && g<groups[i-1] || same && t<=terms[i-1])
                throw new IOException("PLS1 record");
        }
        topics=format>=0x504c5332 ? new Pairs(in,128000) : null;
        adjacent=format>=0x504c5332 ? new Pairs(in,96000) : null;
        reuse=extended ? new DailyReuse(in,vocabulary) : null;
        if (extended) {
            int count=in.readInt();
            if (count<0 || count>32768) throw new IOException("PLS4 dictionary size");
            extra=new String[count];
            HashSet<String> unique=new HashSet<>();
            for (int i=0;i<count;i++) {
                int length=in.readUnsignedByte();
                if (length<(direct ? 2 : 3) || length>6) throw new IOException("PLS4 length");
                StringBuilder word=new StringBuilder(length);
                for (int j=0;j<length;j++) {
                    int letter=in.readUnsignedShort();
                    if (letter<2 || letter>=16384 || vocab.word(letter).length()!=1)
                        throw new IOException("PLS4 character");
                    word.append(vocab.word(letter));
                }
                extra[i]=word.toString();
                if (vocab.id(extra[i])>1 || !unique.add(extra[i])) throw new IOException("PLS4 duplicate");
            }
            for (int i=0;i<n;i++) {
                int j=terms[i]-32768;
                if (j>=count || j>=0 && groups[i]<DIRECT && extra[j].length()<3)
                    throw new IOException("PLS4 word");
            }
        } else extra=null;
        if (format==0x504c5336) {
            onsets=new byte[16382*26];
            in.readFully(onsets);
            for (int i=0;i<onsets.length;i+=26) {
                int sum=0;
                for (int j=i;j<i+26;j++) {
                    int a=onsets[j]&255;
                    sum+=a*a;
                }
                if (sum<63600 || sum>66400) throw new IOException("PLS6 onset mass");
            }
        } else onsets=null;
        if (in.read()!=-1) throw new IOException("PLS trailing bytes");
    }

    private void add(long group, int[] history, DailyWords vocab, Map<String,Double> scores,
                     Map<String,Double> endings) {
        int lo=0, hi=groups.length;
        while (lo<hi) {
            int mid=(lo+hi)>>>1;
            if (groups[mid]<group) lo=mid+1; else hi=mid;
        }
        for (int i=lo;i<groups.length && groups[i]==group;i++) {
            String w=terms[i]>=32768 ? extra[terms[i]-32768] : vocab.word(terms[i]&16383);
            double s=(levels[i]&255)/255.;
            if (group>=DIRECT) {
                // More specific prefixes override shorter ones. A direct
                // term is not a partial word and never needs to be cut.
                // q is a discounted frequency over all outcomes. Express
                // it as odds against the in-vocabulary softmax, then cap it.
                double q=s*s;
                scores.put(w,Math.min(4,3.2*q/Math.max(.01,1-q)));
                continue;
            }
            Map<String,Double> dest=scores;
            if (terms[i]>=16384) {
                // Only complete the exact visible prefix. Never append the
                // entire word again or show a suffix in an unrelated context.
                int order=(int)(group>>46);
                int cut=Math.min(w.length()-2,order>5 ? order-5 : order);
                while (cut>0 && !matches(w,cut,history,vocab)) cut--;
                if (cut==0) continue;
                w=w.substring(cut);
                dest=endings;
            }
            Double prev=dest.get(w);
            if (prev==null || prev<s*s) dest.put(w,s*s);
        }
    }

    private static boolean matches(String word,int cut,int[] history,DailyWords vocab) {
        for (int i=0; i<cut; ++i) {
            int id=history[history.length-cut+i];
            if (id<2 || vocab.word(id).charAt(0)!=word.charAt(i)) return false;
        }
        return true;
    }

    void lookup(int[] history, DailyWords vocab, DailyWords.Scores scores) {
        long suffix=0, exact=DIRECT;
        int n=history.length;
        for (int size=1;size<=Math.min(n,5);size++) {
            int id=history[n-size];
            if (id<2) break;
            suffix=(suffix*16387+id)&MASK;
            add(((long)size<<46)|suffix,history,vocab,scores.near,scores.endings);
            if (size<=4 && groups[groups.length-1]>=DIRECT) {
                exact|=(long)id<<(14*(size-1));
                if (size>=2) add(exact,history,vocab,scores.near,scores.endings);
            }
            if (size>2) continue;
            // Infer possible prior words from the same input IDs. No segmenter
            // dependency, speaker history, or text from another field.
            int used=0;
            for (int end=n-size-1;end>=2 && used<4;--end) {
                String cue="";
                int best=1;
                for (int j=end-1;j>=Math.max(n-24,end-5) && j>=0;j--) {
                    if (history[j]<2) break;
                    cue=vocab.word(history[j])+cue;
                    if (cue.length()>=2) {
                        int term=vocab.id(cue);
                        if (term>1) best=term;
                    }
                }
                if (best>1) {
                    add(((long)(5+size)<<46)|((suffix*16387+best)&MASK),history,vocab,scores.far,scores.endings);
                    ++used;
                }
            }
        }
    }

    // Consider only earlier complete dictionary terms with a gap before
    // the current character. Overlapping terms never accumulate boosts.
    void adjust(int[] history,DailyWords vocab,float[] p) {
        int n=history.length;
        if (reuse!=null) reuse.adjust(history,vocab,p);
        if (topics==null || n<5 || history[n-1]<2) return;
        byte[] cues=new byte[p.length], grammar=new byte[p.length];
        adjacent.merge(history[n-1],grammar);
        for (int start=0;start<=n-4;start++) {
            if (history[start]<2) continue;
            String term=vocab.word(history[start]);
            for (int j=start+1;j<Math.min(start+5,n-2);j++) {
                if (history[j]<2) break;
                term+=vocab.word(history[j]);
                int id=vocab.id(term);
                if (id>1) topics.merge(id,cues);
            }
        }
        for (int i=0;i<p.length;i++) {
            if (cues[i]==0) continue;
            double relevance=Math.max(0,Math.min(4.2,(cues[i]&255)/32.-.8));
            double local=Math.min(2,(grammar[i]&255)/32.);
            // A strong topic association alone can otherwise force an
            // implausible word ahead of a good local continuation.
            double support=Math.min(1,p[i]/.0006);
            p[i]+=relevance*(.30*p[i]+.007*relevance*local*support);
        }
    }
}
