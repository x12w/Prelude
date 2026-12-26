package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Digit transition odds and offline reranking for cold nine-key initials.
 * P9R2 contains at most four indices into the character beam for each
 * short code. P9R3 adds quantized usage and an optional index of existing
 * word-model tokens. Every combination needs a current reading check.
 */
final class NineOrder {
    static final int MAGIC=0x50395232; // P9R2
    static final int WITH_USAGE=0x50395233;
    static final int SIZE=512+4096+32768+262144;
    private static final int SUFFIX=1<<15, FIRST=(SUFFIX-1)/7, HISTORIES=FIRST+SUFFIX;
    static final int ODDS_SIZE=HISTORIES*9;
    private final byte[] odds=new byte[ODDS_SIZE];
    private final ByteBuffer rows;
    private final long[] usage;
    private final boolean pinned;
    private final int vocabularyTag;
    private final int[] codes;
    private final long[] phrases;

    NineOrder(InputStream data) throws IOException {
        // AssetInputStream crosses JNI on each read. Buffer the small
        // integer reads for usage and openings without copying the table.
        DataInputStream in=new DataInputStream(new BufferedInputStream(data,32768));
        int magic=in.readInt();
        if (magic!=MAGIC && magic!=WITH_USAGE) throw new IOException("nine-key orders");
        byte[] table=new byte[4*SIZE];
        in.readFully(table);
        in.readFully(odds);
        int size=magic==WITH_USAGE ? in.readInt() : 0;
        if (magic==WITH_USAGE && (size<1 || size>100000)) throw new IOException("nine-key usage size");
        usage=new long[size];
        for (int i=0;i<size;i++) {
            long value=in.readLong();
            if (value<0 || (value&255)==0 || i>0 && (value>>>8)<=(usage[i-1]>>>8))
                throw new IOException("nine-key usage order");
            usage[i]=value;
        }
        // Early P9R3 tables end immediately after usage. Once the first
        // count byte is present, require the entire index, even on streams
        // without mark/reset or an accurate available() implementation.
        int first=magic==WITH_USAGE ? in.read() : -1;
        int n=first<0 ? 0 : (first<<24) | (in.readUnsignedByte()<<16) | in.readUnsignedShort();
        // Newer tables bind the word IDs to a particular label order.
        pinned=n==0x564f4331; // VOC1
        vocabularyTag=pinned ? in.readInt() : 0;
        if (pinned) n=in.readInt();
        if (n<0 || n>size) throw new IOException("nine-key opening count");
        codes=new int[n];
        phrases=new long[n];
        for (int i=0;i<n;i++) {
            int code=in.readInt(), shift=31-Integer.numberOfLeadingZeros(code);
            if (shift<9 || shift>24 || shift%3!=0 || i>0 && codes[i-1]>code || i>=4 && codes[i-4]==code)
                throw new IOException("nine-key opening code");
            codes[i]=code;
            long phrase=in.readLong();
            boolean padding=false;
            for (int j=48;j>=0;j-=16) {
                int id=(int)(phrase>>>j)&65535;
                if (id==0 && j<48) padding=true;
                else if (padding || id<2 || id>=16384) throw new IOException("nine-key word id");
            }
            phrases[i]=phrase;
        }
        if (in.read()!=-1) throw new IOException("trailing nine-key orders");
        rows=ByteBuffer.wrap(table);
    }

    boolean hasUsage() { return usage.length>0; }

    List<String> openings(String code,DailyWords words) {
        if (words==null || pinned && words.vocabularyTag!=vocabularyTag || codes.length==0
                || code.length()<3 || code.length()>8) return Collections.emptyList();
        int key=1;
        for (int i=0;i<code.length();i++) key=(key<<3)+(code.charAt(i)-'2');
        int start=Arrays.binarySearch(codes,key);
        if (start<0) return Collections.emptyList();
        while (start>0 && codes[start-1]==key) start--;
        List<String> result=new ArrayList<>(4);
        for (int i=start;i<codes.length && codes[i]==key;i++) {
            StringBuilder text=new StringBuilder();
            for (int j=48;j>=0;j-=16) {
                int id=(int)(phrases[i]>>>j)&65535;
                if (id==0) break;
                text.append(words.word(id));
            }
            // The word vocabulary can be updated separately from the
            // digit model. A stale word index must not invent a new text.
            if (text.length()==code.length() && support(text.toString())>0) result.add(text.toString());
        }
        return result;
    }

    double support(String text) {
        if (usage.length==0 || text.length()<3 || text.length()>8) return 0;
        long hash=0xcbf29ce484222325L;
        for (int i=0;i<text.length();i++) hash=(hash^text.charAt(i))*0x100000001b3L;
        long key=hash&0x7fffffffffffff00L;
        int lo=0, hi=usage.length;
        while (lo<hi) {
            int mid=(lo+hi)>>>1;
            if (usage[mid]<key) lo=mid+1;
            else hi=mid;
        }
        return lo<usage.length && (usage[lo]&~255L)==key ? (usage[lo]&255)/16. : 0;
    }

    // One signed log-likelihood ratio per next digit or end of input.
    // Use up to five preceding digits, never previous editor contents.
    double initialsOdds(String code) {
        int history=0, score=0;
        for (int i=0;i<code.length();i++) {
            int digit=code.charAt(i)-'2';
            score+=odds[history*9+digit];
            int next=1+8*history+digit;
            history=next<HISTORIES ? next : FIRST+(next-HISTORIES)%SUFFIX;
        }
        return (score+odds[history*9+8])/16.;
    }

    // A collision can never supply a new string or an unverified reading.
    // It could only reorder four of the already validated alternatives.
    static int tag(String[] texts) {
        int hash=1;
        for (String text:texts) hash=31*hash+text.hashCode();
        return (hash^(hash>>>16))<<16;
    }

    static int index(String code) {
        int key=0;
        for (int i=0;i<code.length();i++) key=key*8+(code.charAt(i)-'2')+(i>=3 ? 512 : 0);
        return key;
    }

    void apply(String code,String[] texts,List<Engine.Candidate> pool) {
        if (code.length()<3 || code.length()>6 || pool.size()<2) return;
        int row=rows.getInt(index(code)*4);
        if (row==0 || (row&0xffff0000)!=tag(texts)) return;
        int at=0;
        for (int j=0;j<4;j++) {
            int id=(row>>>(j*4))&15;
            if (id>=texts.length) continue;
            for (int i=at;i<pool.size();i++) if (pool.get(i).text.equals(texts[id])) {
                if (i>at) pool.add(at,pool.remove(i));
                at++;
                break;
            }
        }
    }
}
