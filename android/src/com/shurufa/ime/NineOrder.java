package com.shurufa.ime;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Digit transition odds and offline reranking for cold nine-key initials.
 * The odds distinguish a run of initials from mixed or partial pinyin. At most four
 * indices into the character beam, never words or user input. An order is
 * usable only with the same shortlist; otherwise keep the live scores.
 */
final class NineOrder {
    static final int MAGIC=0x50395232; // P9R2
    static final int SIZE=512+4096+32768+262144;
    private static final int SUFFIX=1<<15, FIRST=(SUFFIX-1)/7, HISTORIES=FIRST+SUFFIX;
    static final int ODDS_SIZE=HISTORIES*9;
    private final byte[] odds=new byte[ODDS_SIZE];
    private final ByteBuffer rows;

    NineOrder(InputStream data) throws IOException {
        DataInputStream in=new DataInputStream(data);
        if (in.readInt()!=MAGIC) throw new IOException("nine-key orders");
        byte[] table=new byte[4*SIZE];
        in.readFully(table);
        in.readFully(odds);
        if (in.read()!=-1) throw new IOException("trailing nine-key orders");
        rows=ByteBuffer.wrap(table);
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
