package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;

/** PDL1 / PFL1. Every character and reading must be in the pinned base dictionary.
 * A query narrows by three keystrokes, then verifies every syllable. This keeps
 * arbitrary mixtures of whole syllables and initials linear in storage. */
final class DialogueModel {
    private static final int ALPHA=26*26*26, LIMIT=4;
    private final boolean fields;
    private final int maxLength, width;
    private final String[] words, sounds, digits;
    private final char[] alternate;
    private final char[] symbols, postings;
    private final byte[] meta;
    private final int[] index=new int[ALPHA+8*8*8+1];

    DialogueModel(InputStream data,List<String> base,int count,List<short[]> readings,List<String> names)
            throws IOException {
        this(data,base,count,readings,names,false);
    }

    DialogueModel(InputStream data,List<String> base,int count,List<short[]> readings,List<String> names,
                  boolean fields) throws IOException {
        this.fields=fields;
        maxLength=fields ? 12 : 10;
        width=fields ? 12 : 8;
        DataInputStream header=new DataInputStream(new BufferedInputStream(data,32768));
        if (header.readInt()!=(fields ? 0x50464c31 : 0x50444c31) || header.readInt()!=count)
            throw new IOException("对话模型与词典不匹配");
        int alphabet=header.readInt(), n=header.readInt(), sum=header.readInt();
        if (alphabet<1 || alphabet>8192 || n<1 || n>65535)
            throw new IOException("对话模型大小错误");
        CRC32 crc=new CRC32();
        DataInputStream in=new DataInputStream(new CheckedInputStream(header,crc));
        char[] han=new char[alphabet];
        sounds=new String[alphabet];
        digits=new String[alphabet];
        alternate=new char[alphabet];
        for (int i=0;i<alphabet;i++) {
            int id=in.readInt();
            char ch=han[i]=in.readChar();
            int length=in.readUnsignedByte();
            if (id<0 || id>=count || ch<'一' || ch>'鿿' || length<1 || length>6
                    || base.get(id).length()!=1 || base.get(id).charAt(0)!=ch || readings.get(id).length!=1)
                throw new IOException("对话字典索引错误");
            String py=names.get(readings.get(id)[0]);
            if (py.length()!=length) throw new IOException("对话读音长度错误");
            for (int j=0;j<length;j++) {
                int c=in.readUnsignedByte();
                if (c<'a' || c>'z' || c!=py.charAt(j)) throw new IOException("对话读音错误");
            }
            sounds[i]=py;
            digits[i]=KeyGeometry.toT9(py);
            if (py.length()==2 && py.charAt(1)=='u' && Engine.usesUmlaut(ch,py.charAt(0))) alternate[i]='v';
            if (py.equals("nve") || py.equals("lve")) alternate[i]='u';
        }
        words=new String[n];
        symbols=new char[maxLength*n];
        meta=new byte[width*n];
        char[] text=new char[maxLength];
        for (int row=0;row<n;row++) {
            in.readFully(meta,row*width,width);
            int len=value(row,0)&15;
            if (len<(fields ? 3 : 2) || len>maxLength || (value(row,0)>>4)>5
                    || value(row,1)==0 || value(row,3)>value(row,2)
                    || fields && value(row,4)!=0 && (len<4 || (value(row,0)>>4)!=1 && (value(row,0)>>4)!=2))
                throw new IOException("对话分数错误");
            for (int size=1;size<=width-4;size++)
                if (value(row,3+size)>0 && (len-size<2 || len-size>8))
                    throw new IOException("对话续写长度错误");
            for (int j=0;j<len;j++) {
                char id=in.readChar();
                if (id>=alphabet) throw new IOException("对话读音越界");
                symbols[maxLength*row+j]=id;
                text[j]=han[id];
            }
            String word=words[row]=new String(text,0,len);
            if (!ReviewHistory.eligible(word) || row>0 && words[row-1].compareTo(word)>=0)
                throw new IOException("对话短句格式错误");
            index(row,false,null);
            index(row,true,null);
        }
        if (in.read()!=-1 || (int)crc.getValue()!=sum) throw new IOException("对话模型校验失败");
        // Count, then fill backwards. After filling, index[k] is the start of bucket k.
        for (int i=1;i<index.length;i++) index[i]+=index[i-1];
        postings=new char[index[index.length-1]];
        for (int row=n-1;row>=0;row--) {
            index(row,false,postings);
            index(row,true,postings);
        }
    }

    private int value(int row,int field) { return meta[width*row+field]&255; }

    private static int key(char a,char b,char c,boolean nine) {
        if (nine) return ALPHA+((a-'2')*8+b-'2')*8+c-'2';
        return ((a-'a')*26+b-'a')*26+c-'a';
    }

    private static boolean two(String s) {
        return s.length()>2 && s.charAt(1)=='h' && "zcs".indexOf(s.charAt(0))>=0;
    }

    private void index(int row,boolean nine,char[] out) {
        // Backoff and learned endings are context-only. Keep them out of
        // the typing index even if they have an unambiguous pronunciation.
        int kind=value(row,0)>>4;
        if (fields && (kind==0 || kind==5)) return;
        String[] table=nine ? digits : sounds;
        int start=maxLength*row, end=start+words[row].length()-1;
        String first=table[symbols[start]], last=table[symbols[end]];
        char a=first.charAt(0), b=table[symbols[start+1]].charAt(0);
        char c=last.charAt(0), d=last.charAt(last.length()-1);
        char alias=nine ? 0 : alternate[symbols[start]];
        for (int j=0;j<(alias!=0 ? 3 : 2);j++) {
            if (j==1 && (first.length()<2 || first.charAt(1)==b)) continue;
            if (j==2 && b==alias) continue;
            char second=j==0 ? b : j==1 ? first.charAt(1) : alias;
            for (int k=0;k<(!nine && alternate[symbols[end]]=='v' ? 4 : 3);k++) {
                if (k==1 && c==d || k==2 && !two(sounds[symbols[end]])) continue;
                char tail=k==0 ? c : k==1 ? d : k==2 ? last.charAt(1) : 'v';
                if (k==2 && (tail==c || tail==d)) continue;
                int hash=key(a,second,tail,nine);
                if (out==null) index[hash]++;
                else out[--index[hash]]=(char)row;
            }
        }
    }

    // Minimum omitted finals over all legal segmentations. A syllable consumes
    // its whole spelling, one key, or zh/ch/sh. No fuzzy or partial matches.
    private int match(int row,int at,String input,int pos,boolean nine,boolean abbreviate) {
        return match(row,at,words[row].length(),input,pos,nine,abbreviate);
    }

    private int match(int row,int at,int end,String input,int pos,boolean nine,boolean abbreviate) {
        int remaining=end-at, keys=input.length()-pos;
        if (keys<remaining || keys>6*remaining) return 99;
        if (remaining==0) return 0;
        int id=symbols[maxLength*row+at];
        String py=nine ? digits[id] : sounds[id];
        if (input.charAt(pos)!=py.charAt(0)) return 99;
        boolean full=input.startsWith(py,pos);
        if (!full && !nine && alternate[id]!=0 && keys>=py.length()
                && input.charAt(pos+1)==alternate[id] && (py.length()==2 || input.charAt(pos+2)=='e')) full=true;
        int best=full ? match(row,at+1,end,input,pos+py.length(),nine,abbreviate) : 99;
        if (best==0 || !abbreviate || py.length()==1) return best;
        best=Math.min(best,1+match(row,at+1,end,input,pos+1,nine,true));
        if (two(sounds[id]) && keys>=2 && input.charAt(pos+1)==py.charAt(1))
            best=Math.min(best,1+match(row,at+1,end,input,pos+2,nine,true));
        return best;
    }

    final class Match {
        final String text, phrase;
        final int row, skip, omitted, frequency, confidence, ending, strength, kind;
        final boolean pure, recentTail;
        Match(int r,int prefix,int missing,int length,boolean nine) {
            row=r;
            skip=prefix;
            phrase=words[r];
            text=phrase.substring(skip);
            kind=value(r,0)>>4;
            frequency=value(r,1);
            omitted=missing;
            pure=length==text.length() && missing>0;
            confidence=value(r,nine ? 3 : 2);
            ending=skip>0 ? value(r,3+text.length()) : 0;
            recentTail=!fields && length==0 && kind>=4 && text.length()>=2 && recent(text);
            if (fields) {
                strength=(length==0 ? ending + frequency/4 : frequency
                        + (missing==0 ? 180 : pure ? confidence/3 : 56-3*missing) + ending/2)
                        + 24*prefix + (kind==3 || kind==4 ? 32 : 0);
            } else if (length==0)
                strength=ending+frequency/2+18*skip-(text.length()==1 ? 48 : 0)+(recentTail ? 158 : 0)
                        +(kind>=3 ? 32 : 0)-(kind==0 ? 12 : 0);
            else
                strength=frequency+(omitted==0 ? 140 : pure ? confidence/4 : 32-4*omitted)
                        +(kind==5 ? 25 : kind>=3 ? 14 : 0)+(skip>0 ? ending/2+18*skip : 0)
                        +(nine && pure && kind>=3 && length>3 ? 12 : 0);
        }

        // Only verified full readings or sufficiently distinct shortcuts.
        // Positions are zero-based. The engine can move a reliable term
        // above a head assembled from several unsupported pieces.
        int fieldSlot(boolean nine,int length,int context) {
            if (length==0) {
                if (text.length()==1) return context==skip || skip>=4 ? 2 : -1;
                if (kind==5) return 3;
                if (skip<4 && context!=skip && (kind!=0 || ending<120)) return -1;
                if (kind==0 && ending<76) return -1;
                if (context!=skip) return 3;
                return ending>=120 && skip>=3 ? 1 : ending>=90 ? 2 : 3;
            }
            if (omitted==0) return 1;
            if (skip>0) return length>=3 && ending>=90 ? 1 : 3;
            if (nine) {
                if (length<5 || pure && confidence<(length==5 ? 36 : 8)) return -1;
                return pure ? 4 : 3;
            }
            if (pure && confidence<(length==3 ? 96 : length==4 ? 32 : 6)) return -1;
            return length==3 ? 4 : 3;
        }

        String[] reading() {
            String[] py=new String[text.length()];
            for (int i=0;i<py.length;i++) py[i]=sounds[symbols[maxLength*row+skip+i]];
            return py;
        }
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
        if (at<LIMIT) {
            out.add(at,m);
            if (out.size()>LIMIT) out.remove(LIMIT);
        }
    }

    // Only extend the actual, fully aligned conversion at the head of the
    // list. The returned path is the entire phrase, including the typed part.
    Match completion(String prefix,String code,boolean nine,boolean abbreviate) {
        if (prefix.length()<3 || prefix.length()>8 || code.length()<4) return null;
        int lo=first(prefix);
        Match best=null;
        for (int r=lo;r<words.length && words[r].startsWith(prefix);r++) {
            int tail=words[r].length()-prefix.length();
            if (tail<1 || tail>3 || value(r,3+tail)<(tail==1 ? 125 : 75)
                    || value(r,0)>>4<3 && value(r,1)<48) continue;
            int missing=match(r,0,prefix.length(),code,0,nine,abbreviate);
            if (missing>maxLength) continue;
            Match m=new Match(r,prefix.length(),missing,0,nine);
            if (best==null || m.strength>best.strength) best=m;
        }
        return best==null ? null : new Match(best.row,0,best.omitted,code.length(),nine);
    }

    // Daily expressions (kind 3) with corpus evidence and at least
    // one quarter of the probability mass on the letter initials.
    boolean dailyReply(String word) {
        int r = first(word);
        return r < words.length && words[r].equals(word) && value(r, 0) >> 4 == 3
                && value(r, 1) > 56 && value(r, 2) >= 64 && value(r, 3) >= 4;
    }

    // Only independently usable domain terms. First/second/last keys
    // narrow the bucket, then n initials must match exactly n syllables.
    List<Match> fieldInitials(String code, boolean nine) {
        List<Match> hits = new ArrayList<>();
        int n = code.length();
        if (!fields || n < 3 || n > maxLength) return hits;
        int k = key(code.charAt(0), code.charAt(1), code.charAt(n - 1), nine);
        for (int i = index[k]; i < index[k + 1]; i++) {
            int r = postings[i];
            if (words[r].length() != n || value(r, 0) >> 4 != 1) continue;
            int missing = match(r, 0, code, 0, nine, true);
            if (missing <= maxLength) offer(hits, new Match(r, 0, missing, n, nine));
        }
        return hits;
    }

    // A cut made by the user can resolve even a repeated pair of
    // initials. Check the selected reading and every remaining key.
    List<Match> pickedTerms(String prefix, String[] reading, String code, boolean nine) {
        int cut = prefix.length(), n = code.length();
        List<Match> matches = new ArrayList<>();
        if (!fields || cut == 0 || cut != reading.length || n < 1 || n > 8 || cut + n > maxLength)
            return matches;
        scan: for (int r = first(prefix); r < words.length && words[r].startsWith(prefix); r++) {
            if (words[r].length() != cut + n || value(r, 0) >> 4 != 1) continue;
            for (int j = 0; j < cut; j++)
                if (!sounds[symbols[maxLength * r + j]].equals(reading[j])) continue scan;
            int missing = match(r, cut, code, 0, nine, true);
            if (missing <= maxLength) offer(matches, new Match(r, cut, missing, n, nine));
        }
        return matches;
    }

    // Four-character PFL1 entries without an approved ending can be
    // fragments of a longer phrase. Keep them eligible in the usual slots.
    boolean spelledDigitTerm(String word, String code) {
        if (!fields || word.length() < 3 || word.length() > 4) return false;
        int r = first(word);
        return r < words.length && words[r].equals(word) && value(r, 0) >> 4 == 1
                && (word.length() == 3 || value(r, 4) != 0)
                && match(r, 0, code, 0, true, false) == 0;
    }

    boolean domainTerm(String word) {
        if (!fields) return false;
        int r = first(word);
        return r < words.length && words[r].equals(word) && value(r, 0) >> 4 == 1;
    }

    boolean contains(String word) {
        int r = first(word);
        return r < words.length && words[r].equals(word);
    }

    boolean spoken(String word) {
        int r = first(word);
        return r < words.length && words[r].equals(word) && value(r, 1) >= 40;
    }

    private boolean recent(String word) {
        int row=first(word);
        return row<words.length && words[row].equals(word) && value(row,0)>>4==5;
    }

    private int first(String prefix) {
        int lo=0, hi=words.length;
        while (lo<hi) {
            int mid=(lo+hi)>>>1;
            if (words[mid].compareTo(prefix)<0) lo=mid+1;
            else hi=mid;
        }
        return lo;
    }

    List<Match> lookup(String code,boolean nine,boolean abbreviate,String left) {
        int n=code.length();
        List<Match> out=new ArrayList<>(LIMIT+1);
        if (n>maxLength*6 || n==1) return out;
        for (int i=0;i<n;i++) {
            char c=code.charAt(i);
            if (nine ? c<'2' || c>'9' : c<'a' || c>'z') return out;
        }
        if (n>=3 || !fields && n==2 && abbreviate && left.isEmpty()) {
            int k=key(code.charAt(0),code.charAt(1),code.charAt(n-1),nine);
            Match brief=null;
            for (int i=index[k];i<index[k+1];i++) {
                int row=postings[i];
                int missing=match(row,0,code,0,nine,abbreviate);
                if (missing>maxLength) continue;
                if (missing>0 && words[row].length()==2 && n>2) {
                    if (missing==1 && !nine && left.isEmpty() && value(row,1)>=70) {
                        Match m=new Match(row,0,missing,n,nine);
                        if (brief==null || m.strength>brief.strength) brief=m;
                    }
                    continue;
                }
                Match candidate=new Match(row,0,missing,n,nine);
                if (!fields || candidate.fieldSlot(nine,n,left.length())>=0) offer(out,candidate);
            }
            if (out.isEmpty() && brief!=null) out.add(brief);
        }
        // A committed prefix is matched against the sorted phrase table. Only
        // the uncommitted tail is ever displayed or attached to the input.
        for (int size=2;size<=Math.min(8,left.length());size++) {
            String prefix=left.substring(left.length()-size);
            for (int r=first(prefix);r<words.length && words[r].startsWith(prefix);r++) {
                int tail=words[r].length()-size;
                if (tail<1 || tail>width-4 || value(r,3+tail)==0) continue;
                if (fields && n>0 && value(r,0)>>4==5) continue;
                int missing=n==0 ? 0 : match(r,size,code,0,nine,abbreviate);
                if (missing>maxLength) continue;
                Match candidate=new Match(r,size,missing,n,nine);
                if (!fields || candidate.fieldSlot(nine,n,left.length())>=0) offer(out,candidate);
            }
        }
        return out;
    }
}
