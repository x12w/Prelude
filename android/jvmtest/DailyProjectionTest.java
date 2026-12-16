package com.shurufa.ime;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Random;

/** Compare actual decoder calls on both Android character graph signatures. */
public final class DailyProjectionTest {
    private static long count;
    private static float largest;
    private static void compare(float[] a,float[] b) {
        if (a==null || b==null || a.length!=b.length) throw new AssertionError("missing scores");
        for (int j=0;j<a.length;j++) {
            float d=Math.abs(a[j]-b[j]);
            if (!(d<=.0002f)) throw new AssertionError(j+" "+a[j]+" "+b[j]);
            largest=Math.max(d,largest);
            ++count;
        }
    }

    private static String phrase(Random r,int count) {
        StringBuilder s=new StringBuilder();
        String letters="今天下班了准备开车去学校接孩子等会上完课回家之前记得给我发个消息， 晚上出去吃饭安全";
        while (count-->0) s.append(letters.charAt(r.nextInt(letters.length())));
        return s.toString();
    }

    private static void batch(Neural a,Neural b,String history,String[] paths) {
        Neural.BoundaryScores left=new Neural.BoundaryScores(paths.length,history.length());
        Neural.BoundaryScores right=new Neural.BoundaryScores(paths.length,history.length());
        compare(a.scoreBatch(history,paths,left),b.scoreBatch(history,paths,right));
        compare(left.first,right.first);
        compare(left.last,right.last);
    }

    public static void main(String[] args) throws Exception {
        String labels=new String(Files.readAllBytes(Paths.get(args[0])),StandardCharsets.UTF_8);
        Neural a=new Neural(Files.readAllBytes(Paths.get(args[1])),labels);
        Neural b=new Neural(Files.readAllBytes(Paths.get(args[2])),labels);
        try {
            Random r=new Random(218373);
            for (int i=0;i<97;i++) {
                String history=phrase(r,i);
                compare(a.nextLogProbs(history),b.nextLogProbs(history));
                String[] paths={"", " 好", "好的", "好啊", "好啊", "好呀", "好啊 明天",
                        "好啊 我先回家", "𠮷", phrase(r,i%17), phrase(r,i+1)};
                for (int n:new int[]{3,8,paths.length}) batch(a,b,history,Arrays.copyOf(paths,n));
            }
            // Exercise both limits independently. A large batch of very
            // similar paths can fit in a single tree but exceed 16 rows.
            for (int length:new int[]{1,16,31,32,47,48,63}) {
                String[] many=new String[43];
                for (int i=0;i<many.length;i++) many[i]=i%9==0 ? "" : phrase(r,length);
                many[40]=many[4];
                batch(a,b,phrase(r,48),many);
                String shared=phrase(r,length-1);
                for (int i=0;i<many.length;i++) many[i]=shared+phrase(r,1);
                batch(a,b,"我先",many);
            }
        } finally {
            a.close(); b.close();
        }
        System.out.println("character projection scores="+count+" max_abs_error="+largest);
    }
}
