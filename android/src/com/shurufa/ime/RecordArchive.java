package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/** Portable PLR1 container. No record-lock secret, editor context, app identifiers,
 * training authorizations, model weights or keyboard settings cross this boundary. */
final class RecordArchive {
    static final int HISTORY=1, CHINESE=2, ENGLISH=4, ALL=7;
    static final int MAX_HISTORY=20000, MAX_WORDS=50000;
    static final int MIN_PASSWORD=8, MAX_PASSWORD=128;
    private static final int MAGIC=0x504c5231, ROUNDS=600000, SALT=16, NONCE=12, TAG=16;
    private static final int HEADER=4+SALT+NONCE+4, MAX_BYTES=8*1024*1024, MAX_TEXT=65536;
    static final class Invalid extends IOException { }
    static final class Limit extends IOException { }

    static final class Word {
        final double count;
        final long last;
        final String reading;
        Word(double count,long last,String reading) {
            this.count=count;
            this.last=last;
            this.reading=reading==null ? "" : reading;
        }
    }

    // Rows in original order. These collections are owned by one transfer, not the live IME.
    final List<ReviewHistory.Row> history=new ArrayList<>();
    final Map<String,Word> chinese=new LinkedHashMap<>();
    final Map<String,Double> english=new LinkedHashMap<>();

    int count(int section) {
        if (section==HISTORY) return history.size();
        if (section==CHINESE) return chinese.size();
        if (section==ENGLISH) return english.size();
        throw new IllegalArgumentException();
    }
    int sections() {
        return (history.isEmpty()?0:HISTORY) | (chinese.isEmpty()?0:CHINESE) | (english.isEmpty()?0:ENGLISH);
    }

    static boolean password(char[] secret) {
        if (secret==null || secret.length>2*MAX_PASSWORD) return false;
        int n=Character.codePointCount(secret,0,secret.length);
        if (n<MIN_PASSWORD || n>MAX_PASSWORD) return false;
        boolean visible=false;
        for (int i=0;i<secret.length;i++) {
            if (Character.isSurrogate(secret[i])) {
                if (i+1>=secret.length || !Character.isSurrogatePair(secret[i],secret[i+1])) return false;
                i++;
            }
            if (Character.isISOControl(secret[i])) return false;
            if (!Character.isWhitespace(secret[i]) && !Character.isSpaceChar(secret[i])) visible=true;
        }
        return visible;
    }

    private static Cipher cipher(int mode,char[] password,byte[] salt,byte[] nonce,byte[] header)
            throws GeneralSecurityException,Invalid {
        if (!password(password)) throw new Invalid();
        PBEKeySpec spec=new PBEKeySpec(password,salt,ROUNDS,256);
        byte[] key=null;
        try {
            key=SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,new SecretKeySpec(key,"AES"),new GCMParameterSpec(8*TAG,nonce));
            cipher.updateAAD(header);
            return cipher;
        } finally {
            spec.clearPassword();
            if (key!=null) Arrays.fill(key,(byte)0);
        }
    }

    /** Only ciphertext leaves this method. The provider is opened after encryption succeeds. */
    byte[] seal(char[] password) throws IOException,GeneralSecurityException {
        Payload plain=new Payload();
        try {
            encode(new DataOutputStream(plain));
            byte[] salt=new byte[SALT], nonce=new byte[NONCE];
            SecureRandom random=new SecureRandom();
            random.nextBytes(salt); random.nextBytes(nonce);
            byte[] header=ByteBuffer.allocate(HEADER).putInt(MAGIC).put(salt).put(nonce)
                    .putInt(plain.size()+TAG).array();
            Cipher cipher=cipher(Cipher.ENCRYPT_MODE,password,salt,nonce,header);
            byte[] out=Arrays.copyOf(header,HEADER+plain.size()+TAG);
            if (cipher.doFinal(plain.bytes(),0,plain.size(),out,HEADER)!=plain.size()+TAG) throw new Invalid();
            return out;
        } finally { Arrays.fill(plain.bytes(),(byte)0); }
    }

    static RecordArchive open(InputStream input,char[] password) throws IOException,GeneralSecurityException {
        return read(input).open(password);
    }

    static final class Sealed {
        private final byte[] header,salt,nonce,encrypted;
        private Sealed(byte[] h,byte[] s,byte[] n,byte[] contents) {
            header=h; salt=s; nonce=n; encrypted=contents;
        }
        RecordArchive open(char[] password) throws IOException,GeneralSecurityException {
            byte[] plain=cipher(Cipher.DECRYPT_MODE,password,salt,nonce,header).doFinal(encrypted);
            try { return decode(plain); }
            finally { Arrays.fill(plain,(byte)0); }
        }
    }

    static Sealed read(InputStream input) throws IOException {
        DataInputStream in=new DataInputStream(input);
        byte[] header=new byte[HEADER], salt=new byte[SALT], nonce=new byte[NONCE];
        in.readFully(header);
        ByteBuffer b=ByteBuffer.wrap(header);
        if (b.getInt()!=MAGIC) throw new Invalid();
        b.get(salt); b.get(nonce);
        int size=b.getInt();
        if (size<12+TAG || size>MAX_BYTES+TAG) throw new Invalid();
        byte[] encrypted=new byte[size];
        in.readFully(encrypted);
        if (in.read()!=-1) throw new Invalid();
        return new Sealed(header,salt,nonce,encrypted);
    }

    private static final class Payload extends ByteArrayOutputStream {
        byte[] bytes() { return buf; }
    }

    private static void string(DataOutputStream out,String s,int limit) throws IOException {
        if (s.length()>limit) throw new Limit();
        byte[] bytes=s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length>limit || out.size()>MAX_BYTES-32-bytes.length) throw new Limit();
        if (!s.equals(new String(bytes,StandardCharsets.UTF_8))) throw new Invalid();
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String string(DataInputStream in,int limit) throws IOException {
        int size=bounded(in.readInt(),limit);
        if (size>in.available()) throw new Invalid(); // backing stream is always in-memory
        byte[] bytes=new byte[size];
        in.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static int bounded(int n,int limit) throws Invalid {
        if (n<0 || n>limit) throw new Invalid();
        return n;
    }
    private static void word(String word,double count) throws Invalid {
        if (word.isEmpty() || word.length()>512 || !(count>0 && count<=1e9)) throw new Invalid();
        for (int i=0;i<word.length();i++) if (Character.isISOControl(word.charAt(i))) throw new Invalid();
    }
    private static void english(String key,double count) throws Invalid {
        word(key,count);
        // Keys are the lowercase ASCII tokens produced by EnglishEngine.learn.
        // Never import whole messages or a foreign-language row as a token.
        boolean letter=false;
        for (int i=0;i<key.length();i++) {
            char c=key.charAt(i);
            if (c>='a' && c<='z') letter=true;
            else if (c!='\'') throw new Invalid();
        }
        if (!letter) throw new Invalid();
    }

    private static void chinese(String word,Word w) throws Invalid {
        word(word,w.count);
        if (w.last<0 || w.last>253402300799L || !w.reading.isEmpty()
                && (word.length()<2 || word.length()>8 || !WordPack.validReading(word,w.reading))) throw new Invalid();
    }

    // No serialized Java objects. Counts and byte lengths are bounded before allocation.
    void encode(DataOutputStream out) throws IOException {
        if (sections()==0) throw new Invalid();
        if (history.size()>MAX_HISTORY || chinese.size()>MAX_WORDS || english.size()>MAX_WORDS) throw new Limit();
        out.writeInt(history.size());
        ReviewHistory.Row previous=null;
        for (ReviewHistory.Row r:history) {
            if (r.text.isEmpty()) throw new Invalid();
            string(out,r.text,MAX_TEXT);
            string(out,r.reading,MAX_TEXT);
            out.writeBoolean(r.follows && previous!=null && ReviewHistory.eligible(previous.text)
                    && ReviewHistory.eligible(r.text));
            previous=r;
        }
        out.writeInt(chinese.size());
        for (Map.Entry<String,Word> e:chinese.entrySet()) {
            Word w=e.getValue();
            chinese(e.getKey(),w);
            string(out,e.getKey(),2048);
            out.writeDouble(w.count);
            out.writeLong(w.last);
            string(out,w.reading,512);
        }
        out.writeInt(english.size());
        for (Map.Entry<String,Double> e:english.entrySet()) {
            english(e.getKey(),e.getValue());
            string(out,e.getKey(),2048);
            out.writeDouble(e.getValue());
        }
    }

    static RecordArchive decode(byte[] plain) throws IOException {
        DataInputStream in=new DataInputStream(new ByteArrayInputStream(plain));
        RecordArchive data=new RecordArchive();
        int histories=bounded(in.readInt(),MAX_HISTORY);
        ReviewHistory.Row previous=null;
        for (int i=0;i<histories;i++) {
            String text=string(in,MAX_TEXT), reading=string(in,MAX_TEXT);
            int follows=bounded(in.readUnsignedByte(),1);
            if (text.isEmpty() || follows!=0 && (previous==null || !ReviewHistory.eligible(previous.text)
                    || !ReviewHistory.eligible(text))) throw new Invalid();
            ReviewHistory.Row row=new ReviewHistory.Row(text,reading,0,follows==1);
            if (!reading.equals(row.reading)) throw new Invalid();
            data.history.add(row);
            previous=row;
        }
        int cn=bounded(in.readInt(),MAX_WORDS);
        for (int i=0;i<cn;i++) {
            String word=string(in,2048);
            Word w=new Word(in.readDouble(),in.readLong(),string(in,512));
            chinese(word,w);
            if (data.chinese.put(word,w)!=null) throw new Invalid();
        }
        int en=bounded(in.readInt(),MAX_WORDS);
        for (int i=0;i<en;i++) {
            String word=string(in,2048);
            double count=in.readDouble();
            english(word,count);
            if (data.english.put(word,count)!=null) throw new Invalid();
        }
        if (in.read()!=-1 || data.sections()==0) throw new Invalid();
        return data;
    }
}
