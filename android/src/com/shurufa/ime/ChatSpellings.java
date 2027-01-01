package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Full readings in a closed chat vocabulary. No strings or user data in the asset.
 * The two indexes use the same postings. Check every syllable after a hash hit. */
final class ChatSpellings {
    static final int MAX=24;
    private final List<short[]> readings;
    private final List<String> names;
    private final char[][] heads=new char[2][65536], next;
    private final int[] offset, terms;
    private final byte[] frequency, initial;

    ChatSpellings(InputStream src,int size,List<short[]> readings,List<String> names) throws IOException {
        this.readings=readings;
        this.names=names;
        DataInputStream in=new DataInputStream(new BufferedInputStream(src));
        if (in.readInt()!=0x50435331 || in.readInt()!=size) throw new IOException("PCS1 lexicon");
        int count=in.readInt();
        if (count<1 || count>65535) throw new IOException("PCS1 size");
        offset=new int[count+1];
        frequency=new byte[count];
        initial=new byte[count];
        next=new char[2][count];
        int[] items=new int[count*5];
        int used=0;
        for (int i=0;i<count;i++) {
            int all=in.readUnsignedByte(), first=in.readUnsignedByte(), n=in.readUnsignedByte();
            if (first>all || n<1 || n>5 || all<1) throw new IOException("PCS1 row");
            frequency[i]=(byte)all;
            initial[i]=(byte)first;
            int alpha=0, digits=0, length=0;
            for (int j=0;j<n;j++) {
                int id=in.readInt();
                if (id<0 || id>=size) throw new IOException("PCS1 entry");
                items[used++]=id;
                short[] sy=readings.get(id);
                if (n==1 ? sy.length<2 || sy.length>5 : sy.length!=1) throw new IOException("PCS1 term");
                for (short k:sy) {
                    String p=names.get(k);
                    length+=p.length();
                    for (int b=0;b<p.length();b++) {
                        char c=p.charAt(b);
                        alpha=31*alpha+c;
                        digits=31*digits+KeyGeometry.t9Digit(c);
                    }
                }
            }
            offset[i+1]=used;
            if (length<=MAX) {
                index(0,alpha,i);
                index(1,digits,i);
            }
        }
        if (in.read()!=-1) throw new IOException("PCS1 trailing");
        terms=Arrays.copyOf(items,used);
    }

    private void index(int mode,int hash,int i) {
        int bucket=(hash^(hash>>>16))&65535;
        next[mode][i]=heads[mode][bucket];
        heads[mode][bucket]=(char)(i+1);
    }

    static final class Match {
        final int[] ids;
        final double prior;
        Match(int[] ids,double prior) { this.ids=ids; this.prior=prior; }
    }

    static boolean bounced(String input,String full) {
        if (input.length()!=full.length()+1) return false;
        int i=0;
        while (i<full.length() && input.charAt(i)==full.charAt(i)) i++;
        return i>0 && input.charAt(i)==input.charAt(i-1)
                && input.regionMatches(i+1,full,i,full.length()-i);
    }

    static boolean hasRepeat(String code) {
        for (int i=1;i<code.length();i++) if (code.charAt(i)==code.charAt(i-1)) return true;
        return false;
    }

    List<Match> find(String code,boolean nine,boolean opening) {
        ArrayList<Match> out=new ArrayList<>();
        if (nine) {
            for (int i=0;i<code.length();i++)
                if (code.charAt(i)<'2' || code.charAt(i)>'9') return out;
            lookup(code,true,opening,out);
        } else {
            // One bounce only. Don't erase both occurrences, collapse a
            // run of three, or reinterpret explicit boundaries.
            for (int i=1;i<code.length();i++) if (code.charAt(i)==code.charAt(i-1)
                    && (i<2 || code.charAt(i-2)!=code.charAt(i))) {
                lookup(code.substring(0,i)+code.substring(i+1),false,opening,out);
            }
        }
        return out;
    }

    private void lookup(String code,boolean nine,boolean opening,List<Match> out) {
        int h=code.hashCode(), mode=nine ? 1 : 0;
        rows: for (int j=heads[mode][(h^(h>>>16))&65535];j>0;j=next[mode][j-1]) {
            int i=j-1, pos=0;
            for (int t=offset[i];t<offset[i+1];t++) for (short sy:readings.get(terms[t])) {
                String py=names.get(sy);
                for (int k=0;k<py.length();k++) {
                    char c=py.charAt(k);
                    if (pos==code.length() || code.charAt(pos++)!=(nine ? KeyGeometry.t9Digit(c) : c)) continue rows;
                }
            }
            if (pos!=code.length()) continue;
            double log=(frequency[i]&255)/16.;
            if (opening) log=Math.log(Math.exp(log)+4*Math.expm1((initial[i]&255)/16.))-.6;
            out.add(new Match(Arrays.copyOfRange(terms,offset[i],offset[i+1]),log-18));
        }
    }
}
