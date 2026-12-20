package com.shurufa.ime;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Compare fixed traces with the same Android model used by the shipping IME. */
public final class CheckInk {
    private static final float[][][] TEST = {
        {{6,49,93,46}}, {{28,20,75,17},{10,78,92,76}},
        {{22,14,79,12},{26,48,74,45},{4,82,98,81}},
        {{9,45,88,42},{52,6,49,91}},
        {{16,31,15,65},{14,31,85,29,84,66},{15,65,84,64},{51,3,49,94}},
        {{51,8,47,42,30,71,4,92},{50,37,64,62,78,78,95,91}},
        {{20,34,79,33},{50,8,52,87},{8,89,93,86}},
        {{29,8,22,29,12,42},{22,27,81,25},{8,54,92,55},{49,4,50,95}},
        {{9,22,26,44},{87,19,65,43},{51,6,49,36,42,60,31,75,6,91},{47,42,60,65,76,81,93,90}},
        {{8,32,36,31,29,55,22,67,5,83},{50,5,51,89,49,95,34,87},{89,24,63,44},{54,31,60,51,72,66,94,82}},
        {{9,26,10,84,91,82},{50,9,51,84},{91,27,91,86}},
        {{23,8,22,93},{23,10,76,8,78,92},{23,47,75,45},{25,91,77,88}}
    };

    public static void main(String[] args) throws Exception {
        Path dir=Paths.get("android/models");
        HwCnn cnn=new HwCnn(Files.readAllBytes(dir.resolve("hwcnn.onnx")),
                           Files.readString(dir.resolve("hwcnn_chars.txt")));
        try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(new FileOutputStream(args[0])))) {
            for(int i=0; i<TEST.length+5; ++i) {
                int count=i<TEST.length ? 1 : i==TEST.length+4 ? 4 : 3;
                float[][] glyph=TEST[count==1 ? i : count==4 ? 8 : 6+i-TEST.length];
                List<float[]> strokes=new ArrayList<>();
                for(int p=0;p<count;p++) for(float[] line:glyph) {
                    float[] path=line.clone();
                    for(int k=0;k<path.length;k+=2) {
                        path[k]+=count==3 && p==0 ? 62 : p==count-1 || count==4 && p==1 ? 123 : 0;
                        path[k+1]+=p<count-2 ? 0 : 122;
                    }
                    strokes.add(path);
                }
                float[] raster=HwCnn.rasterize(strokes);
                float[] scores=cnn.logProbs(strokes);
                out.writeInt(strokes.stream().mapToInt(a->a.length/2).sum());
                for(float[] path:strokes) for(int k=0;k<path.length;k+=2) {
                    out.writeFloat(path[k]);
                    out.writeFloat(path[k+1]);
                    out.writeFloat(k==0 ? 1 : 0);
                }
                for(float v:raster) out.writeByte(Math.round(v*255));
                for(float v:scores) out.writeFloat(v);
            }
        }
    }
}
