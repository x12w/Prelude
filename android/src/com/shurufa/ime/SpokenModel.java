package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Quantized whole-reply counts, code competition and conditional suffix probabilities.
 * Only references into the pinned base lexicon are accepted. No training utterances. */
final class SpokenModel {
    private static final int FULL=0, LAST=1, FIRST=2, INITIAL=3, NINE=4, NEXT=8, STRIDE=12;
    private static final int MASK=65535;
    private final int[] buckets=new int[MASK+1], links;
    private final Row[] rows;

    private static final class Row {
        final String text, full, initials;
        final int[] ids;
        final int kind, support, confidence, numeric, endings, first, last;

        Row(DataInputStream in,List<String> words,int count,List<short[]> readings,List<String> names)
                throws IOException {
            int checksum=in.readInt(), syllables=in.readInt();
            int n=in.readUnsignedByte();
            kind=in.readUnsignedByte();
            support=in.readUnsignedByte();
            confidence=in.readUnsignedByte();
            numeric=in.readUnsignedByte();
            endings=in.readInt();
            if (n<1 || n>12 || kind>2 || support==0 || numeric>confidence)
                throw new IOException("口语模型参数错误");
            ids=new int[n];
            StringBuilder chars=new StringBuilder(), py=new StringBuilder(), key=new StringBuilder();
            int start=0, end=0;
            for (int i=0;i<n;i++) {
                int id=ids[i]=in.readInt();
                if (id<0 || id>=count) throw new IOException("口语词典索引越界");
                chars.append(words.get(id));
                for (short index:readings.get(id)) {
                    String s=names.get(index);
                    if (s.isEmpty()) throw new IOException("口语读音为空");
                    if (py.length()>0) py.append(' ');
                    else start=s.length();
                    py.append(s);
                    key.append(s.charAt(0));
                    end=s.length();
                }
            }
            text=chars.toString();
            initials=key.toString();
            if (text.length()!=initials.length() || text.length()>12 || !ReviewHistory.eligible(text)
                    || text.hashCode()!=checksum || py.toString().hashCode()!=syllables)
                throw new IOException("口语词典或读音不匹配");
            full=py.toString().replace(" ","");
            first=start;
            last=end;
        }

        int ending(int size) { return (endings >>> (8*(4-size))) & 255; }

        String code(int mode) {
            switch (mode) {
                case FULL: return full;
                case LAST: return full.substring(0,full.length()-last+1);
                case FIRST: return full.substring(0,first)+initials.substring(1);
                default: return initials;
            }
        }
    }

    static final class Match {
        final String text;
        final int[] ids;
        final int omitted, confidence;
        final boolean whole, authored, casual, tail;
        final double strength;
        Match(Row r,int mode,boolean nine) {
            text=r.text;
            ids=r.ids;
            authored=r.kind>0;
            casual=r.kind==2;
            whole=mode==FULL;
            tail=mode==LAST;
            omitted=whole ? 0 : tail ? 1 : mode==FIRST ? text.length()-1 : text.length();
            confidence=mode==INITIAL ? (nine ? r.numeric : r.confidence) : 255;
            // Complete spellings take precedence. The prior uses one bit per
            // doubling. Reward precise codes without privileging short strings.
            strength=r.support/8.0 + (whole ? 14 : tail ? 7 : mode==FIRST ? 4 : confidence/42.5)
                    + (authored ? 1.5 : 0) + (casual ? 1 : 0);
        }
        Match(Row r,int size) {
            text=r.text.substring(r.text.length()-size);
            ids=new int[0];
            omitted=0;
            whole=authored=casual=tail=false;
            confidence=r.ending(size);
            strength=confidence/16.0 + r.support/16.0 + .9*(r.text.length()-size)
                    + (size==1 ? -2.0 : 0);
        }
    }

    SpokenModel(InputStream data,List<String> words,int count,List<short[]> readings,List<String> names)
            throws IOException {
        DataInputStream in=new DataInputStream(new BufferedInputStream(data,32768));
        if (in.readInt()!=0x50535231 || in.readInt()!=count) throw new IOException("口语模型版本不匹配");
        int n=in.readInt();
        if (n<1 || n>8192) throw new IOException("口语模型大小错误");
        rows=new Row[n];
        links=new int[n*STRIDE];
        for (int i=0;i<n;i++) {
            Row r=rows[i]=new Row(in,words,count,readings,names);
            if (i>0 && rows[i-1].text.compareTo(r.text)>=0) throw new IOException("口语模型重复条目");
            for (int mode=0;mode<4;mode++) {
                String code=r.code(mode);
                if (mode!=FULL && (code.equals(r.full) || r.text.length()<3 && r.kind!=2)) continue;
                if (mode==FIRST && r.text.length()==2) continue;
                if ((mode==FIRST || mode==LAST) && code.equals(r.initials)) continue;
                add(code,i*STRIDE+mode);
                add(KeyGeometry.toT9(code),i*STRIDE+mode+NINE);
            }
            for (int size=1;size<=4;size++) if (r.ending(size)>0) {
                int length=r.text.length()-size;
                if (length<2 || length>8) throw new IOException("口语接续长度错误");
                add(r.text.substring(0,length),i*STRIDE+NEXT+size-1);
            }
        }
        if (in.read()!=-1) throw new IOException("口语模型尾部多余数据");
    }

    private void add(String key,int index) {
        int hash=key.hashCode() & MASK;
        links[index]=buckets[hash];
        buckets[hash]=index+1;
    }

    private static void offer(List<Match> out,Match m) {
        int at=0;
        for (int i=0;i<out.size();i++) {
            Match old=out.get(i);
            if (old.text.equals(m.text)) {
                if (old.strength>=m.strength) return;
                out.remove(i);
                break;
            }
            if (old.strength>=m.strength) at++;
        }
        if (at<3) {
            out.add(at,m);
            if (out.size()>3) out.remove(3);
        }
    }

    List<Match> typed(String code,boolean nine,boolean abbreviated) {
        if (code.length()<2 || code.length()>72 || code.indexOf('\'')>=0) return null;
        List<Match> out=null;
        for (int i=buckets[code.hashCode() & MASK]-1;i>=0;i=links[i]-1) {
            int type=i%STRIDE, mode=type%4;
            if (type>=NEXT || (type>=NINE)!=nine || mode!=FULL && !abbreviated) continue;
            Row r=rows[i/STRIDE];
            String key=r.code(mode);
            if (key.length()!=code.length() || !code.equals(nine ? KeyGeometry.toT9(key) : key)) continue;
            if (out==null) out=new ArrayList<>(4);
            offer(out,new Match(r,mode,nine));
        }
        return out;
    }

    List<Match> next(String left) {
        List<Match> out=null;
        for (int n=2;n<=Math.min(8,left.length());n++) {
            String prefix=left.substring(left.length()-n);
            for (int i=buckets[prefix.hashCode() & MASK]-1;i>=0;i=links[i]-1) {
                int size=i%STRIDE-NEXT+1;
                if (size<=0) continue;
                Row r=rows[i/STRIDE];
                if (r.text.length()!=n+size || !r.text.startsWith(prefix)) continue;
                if (out==null) out=new ArrayList<>(4);
                offer(out,new Match(r,size));
            }
        }
        return out;
    }
}
