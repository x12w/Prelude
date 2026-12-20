package com.shurufa.ime;

import java.io.*;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;
import java.nio.charset.StandardCharsets;

/** Golden values for the native PLP1 reader, produced by the mobile networks. */
public final class CheckNetworks {
    public static void main(String[] args) throws Exception {
        for (int i=1; i<args.length; ++i) {
            Path src=Paths.get(args[i]);
            try (DataInputStream in=new DataInputStream(new GZIPInputStream(Files.newInputStream(src)))) {
                if (in.readInt()!=0x504c5031) continue;
                in.readInt();
                in.skipBytes(in.readUnsignedByte());
                byte[][] fields=new byte[8][];
                for(int j=0; j<8; ++j) {
                    int size=in.readInt();
                    if (size<1 || size>3*1024*1024) throw new IOException("section length");
                    in.readFully(fields[j]=new byte[size]);
                }
                int n=0;
                for (byte b:fields[2]) if (b=='\n') ++n;
                int keys=new String(fields[1], StandardCharsets.UTF_8).length();
                try (DataOutputStream out=new DataOutputStream(Files.newOutputStream(Paths.get(args[0]).resolve(src.getFileName())))) {
                    for (LanguageNetwork model:new LanguageNetwork[]{new LanguageNetwork(fields[5],n,false),new LanguageNetwork(fields[6],keys,true)}) {
                        for(int[] ids:new int[][]{{},{2,3,5,7,11},{4,8,0,2,1,97891,12}}) {
                            for(float value:model.next(ids)) out.writeFloat(value);
                            model.clear();
                        }
                    }
                }
            }
        }
    }
}
