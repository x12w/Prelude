package com.shurufa.ime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;

/** A compact U-mode dictionary. Keys are ASCII, results are a short UTF-8 list. */
final class ShapeIndex {
    private final byte[] data;
    private final int[] rows;

    static ShapeIndex load(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1280*1024);
        int n;
        byte[] block = new byte[16384];
        while ((n = in.read(block)) > 0) {
            if (n + buf.size() > 2*1024*1024) throw new IOException("字形索引过大");
            buf.write(block,0,n);
        }
        return new ShapeIndex(buf.toByteArray());
    }

    private ShapeIndex(byte[] bytes) throws IOException {
        data = bytes;
        int count=0;
        for (byte value : bytes) if (value == '\n') count++;
        if (count == 0 || count > 120000 || bytes[bytes.length-1] != '\n') throw new IOException("字形索引长度异常");
        rows = new int[count+1];
        int at=0;
        for (int i=0; i<count; i++) {
            int start = rows[i] = at;
            if ("cps".indexOf(bytes[at]) < 0) throw new IOException("字形索引类别异常");
            while (bytes[at] >= 'a' && bytes[at] <= 'z') at++;
            if (at-start<2 || at-start>41 || bytes[at++]!='\t') throw new IOException("字形索引编码异常");
            if (i>0 && compare(rows[i-1],start) >= 0) throw new IOException("字形索引顺序异常");
            int from = at;
            while (bytes[at] != '\n') at++;
            if (at==from || at-from>96 || (at-from)%3 != 0) throw new IOException("字形索引候选异常");
            for (int k=from; k<at; k+=3) {
                int a=bytes[k]&255, b=bytes[k+1]&255, c=bytes[k+2]&255;
                int value = (a&15)<<12 | (b&63)<<6 | (c&63);
                if ((a&240)!=224 || (b&192)!=128 || (c&192)!=128 || value<0x4e00 || value>0x9fff)
                    throw new IOException("字形索引单字异常");
            }
            at++;
        }
        rows[count] = at;
    }

    private int compare(int i, int j) {
        while (data[i] == data[j] && data[i]!='\t') { i++; j++; }
        return data[i]-data[j];
    }

    private void add(LinkedHashSet<String> out,String key) {
        int low=0, high=rows.length-2;
        while (low<=high) {
            int mid=(low+high)>>>1, start=rows[mid], len=0;
            while (len<key.length() && data[start+len]==key.charAt(len)) len++;
            int diff=data[start+len]-(len<key.length() ? key.charAt(len) : '\t');
            if (diff>0) high=mid-1;
            else if (diff<0) low=mid+1;
            else {
                int offset=start+len+1;
                String chars = new String(data, offset, rows[mid+1]-1-offset, StandardCharsets.UTF_8);
                for (int i=0; i<chars.length() && out.size()<16; i++) out.add(chars.substring(i,i+1));
                break;
            }
        }
    }

    void lookup(String code, LinkedHashSet<String> out) {
        if (code.length() > 40) return;
        add(out,"c"+code.replace("'",""));
        String strokes = code.replace('d','n').replace('1','h').replace('2','s')
                .replace('3','p').replace('4','n').replace('5','z');
        for (int i=0; i<strokes.length(); i++) if ("hspnz".indexOf(strokes.charAt(i))<0) return;
        add(out,"s"+strokes);
        add(out,"p"+strokes);
    }
}
