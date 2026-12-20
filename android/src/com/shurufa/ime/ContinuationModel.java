package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;

/** Small, optional PLG1 expert for the next word and short conversational
 * endings. It sees only a contiguous Han suffix and never keeps a prefix. */
final class ContinuationModel {
    private static final int SIZE=12288, WINDOW=16, TOP=16;
    private final RecurrentNetwork net;
    private final String[] words;
    private final char[] ids=new char[0xa000-0x4e00];

    ContinuationModel(InputStream data) throws IOException {
        DataInputStream header=new DataInputStream(new BufferedInputStream(data,32768));
        if (header.readInt()!=0x50444331) throw new IOException("接续模型格式错误");
        int checksum=header.readInt();
        CRC32 crc=new CRC32();
        DataInputStream in=new DataInputStream(new CheckedInputStream(header,crc));
        int n=in.readInt();
        if (n<(SIZE-2)*4 || n>(SIZE-2)*13) throw new IOException("接续词表长度错误");
        byte[] labels=new byte[n];
        in.readFully(labels);
        words=new String(labels,"UTF-8").split("\n");
        if (words.length!=SIZE-2 || labels[n-1]!='\n' || labels[n-2]=='\n') throw new IOException("接续词表大小错误");
        HashSet<String> seen=new HashSet<>();
        Arrays.fill(ids,(char)1);
        for (int i=0;i<words.length;i++) {
            String w=words[i];
            if (w.length()<1 || w.length()>4 || !seen.add(w) || ReviewHistory.sensitive(w))
                throw new IOException("接续词表错误");
            for (int j=0;j<w.length();j++) if (w.charAt(j)<'一' || w.charAt(j)>'鿿')
                throw new IOException("接续词表不是汉字");
            if (w.length()==1) ids[w.charAt(0)-0x4e00]=(char)(i+2);
        }
        if (in.readInt()!=RecurrentNetwork.MAGIC) throw new IOException("接续模型类型错误");
        net=new RecurrentNetwork(in,SIZE,96,192,WINDOW,false);
        if ((int)crc.getValue()!=checksum) throw new IOException("接续模型校验失败");
    }

    static final class Result {
        final String[] text=new String[TOP];
        final float[] mass=new float[TOP];
    }

    synchronized Result next(String left) {
        int start=left.length();
        while (start>0 && start>left.length()-WINDOW) {
            char c=left.charAt(start-1);
            if (c<'一' || c>'鿿') break;
            start--;
        }
        if (left.length()-start<2 || ReviewHistory.sensitive(left)) return null;
        int[] history=new int[left.length()-start];
        for (int j=0;j<history.length;j++) history[j]=ids[left.charAt(start+j)-0x4e00];
        if (history[history.length-1]==1) return null;
        float[] scores;
        try { scores=net.next(history); }
        finally { net.clear(); }
        Result best=new Result();
        for (int i=0;i<scores.length;i++) {
            float p=scores[i];
            if (p<=best.mass[TOP-1]) continue;
            if (!Float.isFinite(p)) return null;
            int j=TOP-1;
            while (j>0 && p>best.mass[j-1]) {
                best.mass[j]=best.mass[j-1];
                best.text[j]=best.text[j-1];
                j--;
            }
            best.text[j]=words[i];
            best.mass[j]=p;
        }
        return best;
    }
}
