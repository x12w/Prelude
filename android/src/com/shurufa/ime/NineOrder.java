package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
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

    // A P9C1/P9C2 record refers to at most six labels in the word model.
    // No tokenizer state or preceding user input is stored here.
    static final class Reply {
        final String text;
        final boolean joined;
        int weight;

        Reply(String text,int weight,boolean joined) {
            this.text=text;
            this.weight=weight;
            this.joined=joined;
        }
    }

    static final class Clauses {
        // round(16 * log(1 + 6)). Lower weights must never enter the
        // leading reply comparison or change its runner-up margin.
        private static final int ESTABLISHED = 31;
        private static final int STRIDE=19;
        private final ByteBuffer rows;
        private final int count,tag;

        Clauses(InputStream source) throws IOException {
            DataInputStream in=new DataInputStream(source);
            int magic=in.readInt();
            boolean packed=magic==0x50394332;
            if (!packed && magic!=0x50394331) throw new IOException("T9 clause header");
            count=in.readInt();
            if (count<1 || count>130000) throw new IOException("T9 clause count");
            int expected=in.readInt(),size=4+count*STRIDE;
            int length=packed?in.readInt():size;
            if (length<4+9*count || length>size) throw new IOException("T9 clause size");
            byte[] data=new byte[size];
            int start=size-length;
            in.readFully(data,start,length);
            java.util.zip.CRC32 crc=new java.util.zip.CRC32();
            crc.update(data,start,length);
            if (in.read()!=-1 || (int)crc.getValue()!=expected) throw new IOException("T9 clause checksum");
            if (packed) expand(data,start);
            rows=ByteBuffer.wrap(data);
            tag=rows.getInt(0);
            for (int i=0;i<count;i++) {
                int key=key(i),bits=31-Integer.numberOfLeadingZeros(key);
                if (bits<6 || bits>30 || bits%3!=0 || (bits<9 && weight(i,0)!=0)
                        || (weight(i,0)|weight(i,1)|weight(i,2))==0
                        || i>0 && (key(i-1)>key || key(i-1)==key && weight(i-1,0)<weight(i,0))
                        || i>=13 && key(i-13)==key) throw new IOException("T9 clause key");
                boolean pad=false;
                for (int j=0;j<6;j++) {
                    int id=id(i,j);
                    if (j>0 && id==0) pad=true;
                    else if (pad || id<2 || id>=16384) throw new IOException("T9 clause token");
                }
            }
        }

        // P9C2 drops trailing zeros and marks the last token of each
        // record. Expand in place once, without a second model buffer.
        private static void expand(byte[] data,int src) throws IOException {
            System.arraycopy(data,src,data,0,4);
            src+=4;
            for (int dst=4;dst<data.length;dst+=STRIDE) {
                if (src>data.length-9) throw new IOException("short T9 clause");
                System.arraycopy(data,src,data,dst,7);
                src+=7;
                int end=dst+STRIDE,pos=dst+7;
                boolean last=false;
                while (pos<end && !last) {
                    if (src>data.length-2) throw new IOException("short T9 clause token");
                    int high=data[src++]&255,low=data[src++]&255;
                    if ((high&127)==0 && low==0) throw new IOException("zero T9 clause token");
                    data[pos++]=(byte)(high&127);
                    data[pos++]=(byte)low;
                    last=(high&128)!=0;
                }
                if (!last || src<end) throw new IOException("bad T9 clause boundary");
                Arrays.fill(data,pos,end,(byte)0);
            }
            if (src!=data.length) throw new IOException("trailing T9 clauses");
        }

        private int key(int i) { return rows.getInt(4+i*STRIDE); }
        private int weight(int i,int column) { return rows.get(8+i*STRIDE+column)&255; }
        private int id(int i,int j) { return rows.getChar(11+i*STRIDE+2*j); }

        private static int code(String keys,int start,int end) {
            if (end-start>10) return 0;
            int key=1;
            for (int i=start;i<end;i++) key=(key<<3)+(keys.charAt(i)-'2');
            return key;
        }

        private int first(int key) {
            int lo=0,hi=count;
            while (lo<hi) {
                int mid=(lo+hi)>>>1;
                if (key(mid)<key) lo=mid+1; else hi=mid;
            }
            return lo;
        }

        private String text(int row,DailyWords words) {
            StringBuilder out=new StringBuilder();
            for (int j=0;j<6;j++) {
                int id=id(row,j);
                if (id==0) break;
                out.append(words.word(id));
            }
            return out.toString();
        }

        private static final Comparator<Reply> BY_WEIGHT = new Comparator<Reply>() {
            @Override public int compare(Reply a, Reply b) {
                return Integer.compare(b.weight, a.weight);
            }
        };

        String fallback(String keys, DailyWords words) {
            if (tag != words.vocabularyTag) return null;
            int key = code(keys, 0, keys.length()), i = first(key);
            if (i == count || key(i) != key || weight(i, 0) == 0 || weight(i, 0) >= ESTABLISHED) return null;
            String text = text(i, words);
            return text.length() == keys.length() ? text : null;
        }

        List<Reply> replies(String keys,DailyWords words,boolean join) {
            int n=keys.length();
            if (words==null || tag!=words.vocabularyTag || n<3 || n>16) return Collections.emptyList();
            int key=code(keys,0,n);
            ArrayList<Reply> out=new ArrayList<>();
            for (int i=first(key);i<count && key(i)==key && weight(i,0)>=ESTABLISHED && out.size()<5;i++) {
                String text=text(i,words);
                if (text.length()==n) out.add(new Reply(text,weight(i,0),false));
            }
            int from=out.size();
            if (!join || n<7 || from>=3) return out;
            // The two fragments must share 1..3 actual Han characters,
            // with at least two more on either side of their overlap.
            for (int left=3;left<=Math.min(9,n-2);left++) {
                int a=code(keys,0,left),start=first(a);
                if (start==count || key(start)!=a) continue;
                for (int overlap=1;overlap<=Math.min(3,left-2);overlap++) {
                    int right=left-overlap,b=code(keys,right,n),end=first(b);
                    if (end==count || key(end)!=b) continue;
                    for (int i=start;i<count && key(i)==a;i++) {
                        if (weight(i,1)==0) continue;
                        String prefix=text(i,words);
                        if (prefix.length()!=left) continue;
                        suffixes: for (int j=end;j<count && key(j)==b;j++) {
                            if (weight(j,2)==0) continue;
                            String suffix=text(j,words);
                            if (suffix.length()!=n-right || !prefix.regionMatches(right,suffix,0,overlap)) continue;
                            String text=prefix+suffix.substring(overlap);
                            int score=weight(i,1)+weight(j,2)+30*overlap;
                            for (Reply r:out) if (text.equals(r.text)) {
                                if (r.joined) r.weight=Math.max(r.weight,score);
                                continue suffixes;
                            }
                            out.add(new Reply(text,score,true));
                        }
                    }
                }
            }
            Collections.sort(out.subList(from,out.size()),BY_WEIGHT);
            if (out.size()>from+2) out.subList(from+2,out.size()).clear();
            return out;
        }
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
        return support(text, 0, text.length());
    }

    // A frequent opening or ending also supports replies longer than
    // the standalone usage table. Only probe spans on a close decision.
    boolean familiarSpan(String text) {
        for (int start = 0; start + 3 <= text.length(); start++) {
            for (int end = start + 3; end <= Math.min(start + 5, text.length()); end++)
                if (support(text, start, end) >= 4) return true;
        }
        return false;
    }

    private double support(String text, int start, int end) {
        long hash=0xcbf29ce484222325L;
        for (int i=start;i<end;i++) hash=(hash^text.charAt(i))*0x100000001b3L;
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
        apply(code,texts,pool,null);
    }

    void apply(String code,String[] texts,List<Engine.Candidate> pool,Integer shortOrder) {
        if (code.length()<3 || code.length()>6 || pool.size()<2) return;
        int row=shortOrder!=null ? shortOrder : rows.getInt(index(code)*4);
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
