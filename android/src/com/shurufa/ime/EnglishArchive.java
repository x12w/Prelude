package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * English uses the same signed language catalog, with a permanent offline
 * fallback. The keyboard owns the networks. PLE1 carries numeric parameters,
 * never operators, tensor shapes, paths or offsets supplied by the server.
 */
final class EnglishArchive {
    static final int BUILTIN=1;
    interface Assets { InputStream open(String name) throws IOException; }
    private final Assets assets;
    private final byte[] words, pairs, labels, wordWeights, keyWeights;
    private final Template wordTemplate, keyTemplate;
    final String notice;

    EnglishArchive(Assets assets) {
        this.assets=assets;
        words=pairs=labels=wordWeights=keyWeights=null;
        wordTemplate=keyTemplate=null;
        notice="";
    }

    EnglishArchive(Assets assets,int version,String sha,byte[] blob) throws IOException {
        this.assets=assets;
        if (version<=BUILTIN || blob.length>LanguageArchive.MAX_BYTES || !LanguageArchive.digest(blob).equals(sha))
            throw new IOException("English digest");
        byte[] local=read(assets,"en-slots.bin",8192);
        try (DataInputStream template=stream(local);
             DataInputStream in=new DataInputStream(new BufferedInputStream(new GZIPInputStream(stream(blob))))) {
            if (in.readInt()!=0x504c4531 || in.readInt()!=version || in.readUnsignedShort()!=0x656e)
                throw new IOException("PLE1 header");
            byte[] fingerprint=new byte[32];
            in.readFully(fingerprint);
            if (!MessageDigest.isEqual(fingerprint,sha256(local)) || template.readInt()!=0x50455431)
                throw new IOException("English model schema");
            wordTemplate=new Template(template,3<<20);
            keyTemplate=new Template(template,2<<20);
            if (template.read()!=-1) throw new IOException("English schema size");
            words=LanguageArchive.part(in,3<<20);
            pairs=LanguageArchive.part(in,4<<20);
            labels=LanguageArchive.part(in,256<<10);
            wordWeights=wordTemplate.weights(in);
            keyWeights=keyTemplate.weights(in);
            notice=LanguageArchive.utf8(LanguageArchive.part(in,192<<10));
            if (in.read()!=-1 || notice.trim().isEmpty() || notice.indexOf(0)>=0) throw new IOException("PLE1 trailer");
        }
    }

    private static DataInputStream stream(byte[] data) {
        return new DataInputStream(new ByteArrayInputStream(data));
    }

    private static byte[] sha256(byte[] data) throws IOException {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (java.security.NoSuchAlgorithmException bad) { throw new IOException(bad); }
    }

    private static byte[] read(Assets assets,String name,int max) throws IOException {
        try (InputStream in=assets.open(name)) {
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            byte[] block=new byte[16384];
            int n;
            while ((n=in.read(block))!=-1) {
                if (n>max-bytes.size()) throw new IOException("English asset size");
                bytes.write(block,0,n);
            }
            return bytes.toByteArray();
        }
    }

    private static final class Template {
        final int size,total;
        final int[] offset, length, kind;
        final byte[] graph=new byte[32];

        Template(DataInputStream in,int max) throws IOException {
            size=in.readInt();
            int rows=in.readUnsignedShort();
            if (size<=0 || size>max || rows<1 || rows>160) throw new IOException("English model size");
            in.readFully(graph);
            offset=new int[rows]; length=new int[rows]; kind=new int[rows];
            int end=0, n=0;
            for (int i=0;i<rows;i++) {
                int at=offset[i]=in.readInt(), count=length[i]=in.readInt(), type=kind[i]=in.readUnsignedByte();
                if (at<end || count<1 || at>size-count || type>2 || type>0 && count%4!=0)
                    throw new IOException("English template range");
                end=at+count;
                n+=count;
            }
            total=n;
        }

        byte[] weights(DataInputStream in) throws IOException {
            if (in.readInt()!=total) throw new IOException("English weight length");
            byte[] bytes=new byte[total];
            in.readFully(bytes);
            ByteBuffer values=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            int at=0;
            for (int i=0;i<offset.length;i++) {
                if (kind[i]!=0) for (int j=at;j<at+length[i];j+=4) {
                    float v=values.getFloat(j);
                    if (!Float.isFinite(v) || Math.abs(v)>128 || kind[i]==2 && !(v>0 && v<=1))
                        throw new IOException("English weight range");
                }
                at+=length[i];
            }
            return bytes;
        }

        byte[] restore(byte[] base,byte[] data) throws IOException {
            if (base.length!=size || data.length!=total) throw new IOException("English graph length");
            for (int i=0;i<offset.length;i++) Arrays.fill(base,offset[i],offset[i]+length[i],(byte)0);
            if (!MessageDigest.isEqual(sha256(base),graph)) throw new IOException("English graph changed");
            int at=0;
            for (int i=0;i<offset.length;i++) {
                System.arraycopy(data,at,base,offset[i],length[i]);
                at+=length[i];
            }
            return base;
        }
    }

    private static int count(String row,int at) throws IOException {
        int size=row.length()-at;
        if (size<1 || size>9 || row.charAt(at)=='0') throw new IOException("English count");
        int v=0;
        for (int j=at;j<row.length();j++) {
            int d=row.charAt(j)-'0';
            if (d<0 || d>9) throw new IOException("English frequency");
            v=10*v+d;
        }
        return v;
    }

    private static BufferedReader lines(byte[] data) throws IOException {
        if (data[data.length-1]!='\n') throw new IOException("English terminator");
        for (byte b:data) if (b=='\r') throw new IOException("English CR");
        return new BufferedReader(new InputStreamReader(stream(data),StandardCharsets.UTF_8));
    }

    // Validate before activation, without retaining a second copy of the
    // dictionary or the editor's learned counts. The archive is immutable
    // and its signed digest is verified again on every cold load.
    void validateText() throws IOException {
        Pattern word=Pattern.compile("[a-z]+(?:'[a-z]+)?");
        HashMap<String,Integer> ids=new HashMap<>();
        int prior=Integer.MAX_VALUE;
        try (BufferedReader in=lines(words)) {
            String row;
            while ((row=in.readLine())!=null) {
                int t=row.indexOf('\t');
                if (t<1 || t>32 || ids.size()>=90000) throw new IOException("English word size");
                String w=row.substring(0,t);
                int n=count(row,t+1);
                if (n>prior || !word.matcher(w).matches() || ids.put(w,ids.size())!=null)
                    throw new IOException("English lexicon");
                prior=n;
            }
        }
        int[] last=new int[ids.size()];
        int n=0;
        try (BufferedReader in=lines(labels)) {
            String row;
            while ((row=in.readLine())!=null) {
                Integer id=ids.get(row);
                if (id==null || row.length()>24 || last[id]!=0) throw new IOException("English model labels");
                last[id]=1;
                n++;
            }
        }
        if (n!=12286) throw new IOException("English model vocabulary");
        Arrays.fill(last,Integer.MAX_VALUE);
        long[] seen=new long[Math.min(250000,pairs.length/6)];
        n=0;
        try (BufferedReader in=lines(pairs)) {
            String row;
            while ((row=in.readLine())!=null) {
                int t=row.indexOf('\t'), u=row.indexOf('\t',t+1);
                if (n>=seen.length || t<1 || u<=t+1 || u>65) throw new IOException("English transition");
                Integer a=ids.get(row.substring(0,t)), b=ids.get(row.substring(t+1,u));
                int freq=count(row,u+1);
                if (a==null || b==null || freq>last[a]) throw new IOException("English transition vocabulary");
                last[a]=freq;
                seen[n++]=((long)a<<32)|b;
            }
        }
        Arrays.sort(seen,0,n);
        for (int i=1;i<n;i++) if (seen[i]==seen[i-1]) throw new IOException("English duplicate transition");
    }

    InputStream candidates() throws IOException {
        if (wordTemplate==null) return assets.open("daily-en.bin");
        byte[] graph=new byte[wordTemplate.size];
        try (DataInputStream base=new DataInputStream(new BufferedInputStream(assets.open("daily-en.bin")))) {
            if (base.readInt()!=0x504c5731 || base.readUnsignedShort()!=0x656e) throw new IOException("PLW1en base");
            LanguageArchive.part(base,256<<10);
            if (base.readInt()!=DailyAttention.MAGIC || base.readInt()!=12288 || base.readInt()!=32
                    || base.readInt()!=graph.length) throw new IOException("PLQ1 base");
            base.readFully(graph);
            if (base.read()!=-1) throw new IOException("PLQ1 trailer");
        }
        wordTemplate.restore(graph,wordWeights);
        byte[] header=ByteBuffer.allocate(10).putInt(0x504c5731).putShort((short)0x656e).putInt(labels.length).array();
        byte[] shape=ByteBuffer.allocate(16).putInt(DailyAttention.MAGIC).putInt(12288).putInt(32).putInt(graph.length).array();
        return new java.io.SequenceInputStream(java.util.Collections.enumeration(
                Arrays.<InputStream>asList(stream(header),stream(labels),stream(shape),stream(graph))));
    }

    byte[] keys() throws IOException {
        byte[] base=read(assets,"keys.onnx",2<<20);
        return keyTemplate==null ? base : keyTemplate.restore(base,keyWeights);
    }

    EnglishEngine open(boolean model) throws IOException {
        EnglishEngine next=new EnglishEngine();
        try (InputStream w=words==null ? assets.open("en_words.tsv") : stream(words);
             InputStream p=!model ? stream(new byte[0]) : pairs==null ? assets.open("en_bigram.tsv") : stream(pairs)) {
            next.load(w,p);
        }
        if (model) {
            try (InputStream data=candidates()) { next.loadDaily(data); }
            catch (IOException bad) {
                if (wordTemplate!=null) throw bad; // The built-in pair predictor works without ORT.
            }
            try (InputStream data=assets.open("spoken-en.tsv")) { next.loadChat(data); }
            catch (IOException bad) { /* Optional conversational layer. Keep the signed model. */ }
        }
        return next;
    }

    KeyPredictor openKeys() throws IOException {
        try { return new KeyPredictor(keys()); }
        catch (Exception | LinkageError bad) { throw new IOException("English keys",bad); }
    }

    void verify() throws IOException {
        validateText();
        EnglishEngine check=open(true);
        try (KeyPredictor key=openKeys()) {
            if (!check.probe() || key.next(KeyPredictor.ENGLISH,"","he")==null)
                throw new IOException("English inference");
        } finally { check.loadDaily(null); }
    }
}
