package com.shurufa.ime;

/** Prefix lookup for the probability of the next physical key.
 * Only the bundled lexicon and its public readings enter this index. */
final class DailyLetters {
    static final int WIDTH=13;
    private static final int INITIALS=5;
    private final byte[] spelling, initials;
    private final char[] syllableStarts;
    // 26 letter buckets followed by 8 buckets for digits 2 through 9.
    private final int[] start=new int[35];
    private final char[] ids;

    DailyLetters(String[] labels, Engine han) {
        spelling=new byte[labels.length*WIDTH];
        initials=han==null ? null : new byte[labels.length*INITIALS];
        syllableStarts=han==null ? null : new char[labels.length];
        for (int j=0;j<labels.length;j++) {
            String text=han==null ? labels[j] : han.inferReading(labels[j]);
            int n=0,m=0;
            boolean first=true;
            for (int k=0;k<text.length();k++) {
                char letter=text.charAt(k);
                if (letter==' ' || letter=='/' || letter=='\'') { first=true; continue; }
                if (letter<'a' || letter>'z') { n=0; break; }
                if (first && initials!=null && m<INITIALS) {
                    if (n<WIDTH) syllableStarts[j]|=1<<n;
                    initials[INITIALS*j+m++]=(byte)letter;
                }
                if (n<WIDTH) spelling[WIDTH*j+n++]=(byte)letter;
                first=false;
            }
            if (n>0) {
                char c=(char)spelling[WIDTH*j];
                ++start[c-'a'+1];
                if (initials!=null) ++start[27+KeyGeometry.t9Digit(c)-'2'];
            } else spelling[WIDTH*j]=0;
        }
        for (int j=1;j<start.length;j++) start[j]+=start[j-1];
        ids=new char[start[34]];
        int[] at=start.clone();
        for (int j=0;j<labels.length;j++) {
            char c=(char)spelling[WIDTH*j];
            if (c==0) continue;
            ids[at[c-'a']++]=(char)j;
            if (initials!=null) ids[at[26+KeyGeometry.t9Digit(c)-'2']++]=(char)j;
        }
    }

    void addFirst(float[] keys,int id,boolean nine,float weight) {
        char c=(char)spelling[WIDTH*id];
        if (c!=0) keys[nine ? KeyGeometry.t9Digit(c)-'2' : c-'a']+=weight;
    }

    // A mismatch is -1. A completed spelling is -2 minus the number of
    // matching letters, including when more keys have already followed it.
    private int next(byte[] text,int offset,String prefix,boolean nine) {
        for (int j=0;j<=prefix.length();j++) {
            char c=(char)text[offset+j];
            if (c==0) return -2-j;
            if (nine) c=KeyGeometry.t9Digit(c);
            if (j==prefix.length()) return c-(nine ? '2' : 'a');
            if (c!=prefix.charAt(j)) break;
        }
        return -1;
    }

    float[] mass(float[] prob,String prefix,boolean nine,double share) {
        return mass(prob,prefix,nine,share,null,false);
    }

    // The current input may span more than one word. At an exact match,
    // distribute the completed word's probability over possible next onsets.
    // If it ended earlier, leave more of the decision to the key model.
    private static final double[] PAST={0,.039,.012,.0042,.0012,.00039,.00012};

    private static double completed(float[] keys,int id,int gap,boolean nine,byte[] onsets,
                                    double mass,boolean initial) {
        if (gap>0) return gap<PAST.length ? mass*PAST[gap]*(initial ? .45 : 1) : 0;
        double scale=mass*(initial ? .35 : .40)/(255*255);
        for (int j=0;j<26;j++) {
            int v=onsets[26*id+j]&255;
            keys[nine ? KeyGeometry.t9Digit((char)('a'+j))-'2' : j]+=scale*v*v;
        }
        return 0;
    }

    // Within a mixed spelling, any syllable may be shortened to its initial.
    // The all-full and all-initial readings already have their own scores.
    private static final float[][] MIXED=mixedWeights();
    private static float[][] mixedWeights() {
        float[][] table=new float[INITIALS+1][];
        for (int n=2;n<=INITIALS;n++) {
            float[] row=table[n]=new float[1<<n];
            double mixed=1-Math.pow(.42,n)-Math.pow(.58,n);
            for (int i=1;i<row.length-1;i++) {
                int k=Integer.bitCount(i);
                row[i]=(float)(.075*Math.pow(.42,k)*Math.pow(.58,n-k)/mixed);
            }
        }
        return table;
    }

    private void mixed(float[] keys,int id,String prefix,float mass) {
        int starts=syllableStarts[id], n=Integer.bitCount(starts);
        if (n<2 || mass<=0) return;
        float[] weights=MIXED[n];
        for (int mask=1;mask<weights.length-1;mask++) {
            int syllable=0, matched=0;
            boolean shorten=false;
            for (int i=0;i<WIDTH;i++) {
                int c=spelling[WIDTH*id+i];
                if (c==0) break;
                if ((starts&(1<<i))!=0) shorten=(mask&(1<<syllable++))!=0;
                else if (shorten) continue;
                if (matched==prefix.length()) {
                    keys[c-'a']+=weights[mask]*mass;
                    break;
                }
                if (prefix.charAt(matched++)!=c) break;
            }
        }
    }

    float[] mass(float[] prob,String prefix,boolean nine,double share,byte[] onsets,boolean allowMixed) {
        if (prefix.length()>=WIDTH || nine && initials==null) return null;
        int bin=prefix.isEmpty() ? -1 : prefix.charAt(0)-(nine ? '2' : 'a');
        if (bin<0 && !prefix.isEmpty() || bin>=(nine ? 8 : 26)) return null;
        float[] keys=new float[nine ? 8 : 26];
        if (nine && bin>=0) bin+=26;
        boolean any=false;
        if (bin<0) {
            for (int j=0;j<keys.length;j++) {
                int k=nine ? 26+j : j;
                for (int i=start[k];i<start[k+1];i++) keys[j]+=prob[ids[i]];
                if (keys[j]>0) any=true;
            }
        } else {
            double past=0;
            boolean continuous=onsets!=null && initials!=null && prefix.length()>=2;
            float[] following=continuous ? new float[keys.length] : null;
            for (int i=start[bin];i<start[bin+1];i++) {
                int id=ids[i];
                if (continuous && allowMixed && !nine) mixed(keys,id,prefix,prob[id]);
                if (share>0 && prefix.length()<INITIALS && initials!=null && !nine) {
                    int letter=next(initials,id*INITIALS,prefix,false);
                    if (letter>=0) { keys[letter]+=share*prob[id]; any=true; }
                    else if (continuous && letter<-2)
                        past+=completed(following,id,prefix.length()+letter+2,false,onsets,share*prob[id],true);
                }
                if (share<1) {
                    int letter=next(spelling,id*WIDTH,prefix,nine);
                    if (letter>=0) { keys[letter]+=(1-share)*prob[id]; any=true; }
                    else if (continuous && letter<-2)
                        past+=completed(following,id,prefix.length()+letter+2,nine,onsets,(1-share)*prob[id],false);
                }
            }
            if (continuous) {
                // A short spelling can also be the start of a much more
                // likely longer word. Avoid displacing its remaining keys.
                double complete=0, partial=0;
                for (int j=0;j<keys.length;j++) {
                    complete+=following[j];
                    partial+=keys[j];
                }
                double weight=complete/(complete+.85*partial+.0001);
                for (int j=0;j<keys.length;j++) keys[j]+=following[j]*weight;
            }
            if (past>0) {
                double floor=KeyPredictor.wordFloor(nine ? KeyPredictor.T9 : KeyPredictor.PINYIN,prefix.length());
                double factor=floor/(floor+past);
                for (int j=0;j<keys.length;j++) keys[j]*=factor;
            }
            if (continuous && !any) for (float v:keys) if (v>0) return keys;
        }
        return any ? keys : null;
    }
}
