package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

/** Controlled taps in an isolated in-memory user model. Only ranks leave the
 * replay. Each pair shares a long suffix but calls for two different words. */
public final class DailyTransfer {
    private final Engine engine;
    private static final String SCENE="fixture";

    private DailyTransfer(Engine han) {
        engine=han;
        engine.reviewFirst=false;
    }

    private List<Engine.Candidate> predict(String[] row) {
        engine.resetSession(SCENE);
        engine.setContext(row[4]);
        return engine.predictNext(12);
    }

    private static int rank(String[] row,List<Engine.Candidate> list) {
        String[] acceptable=row[5].split("[|]");
        for (int i=0;i<list.size();i++) {
            for (String term:acceptable) if (term.equals(list.get(i).text)) return i+1;
        }
        return 0;
    }

    private void trial(String group, String[] want, String[] other, boolean switched) {
        engine.user.clear();
        int cold=rank(want,predict(want));
        String[] source=switched ? other : want;
        int before=rank(source,predict(source));
        if (before<1 || before>5) return;
        // Select exactly the same word every time, even when more than
        // one answer would be acceptable for the source prompt.
        String picked=predict(source).get(before-1).text;
        for (int n=1;n<=5;n++) {
            List<Engine.Candidate> words=predict(source);
            int at=0;
            while (at<words.size() && !picked.equals(words.get(at).text)) ++at;
            if (at==words.size() || !picked.equals(engine.select("",words.get(at),true,at>0).commit))
                throw new AssertionError("selection failed");
            if (n==1 || n==2 || n==5) {
                int after=rank(want,predict(want));
                System.out.println(group+"\t"+want[1]+"\t"+(switched ? "other" : "same")
                        +"\t"+(before==1 ? "first" : "alternative")+"\t"+n+"\t"+cold+"\t"+after);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Engine han=PredictionEval.load(new String[]{args[0],"",args[1]});
        try {
            DailyTransfer test=new DailyTransfer(han);
            for (int j=2;j<args.length;j++) {
                List<String> rows=Files.readAllLines(Paths.get(args[j],"zh.tsv"));
                if (rows.size()%2!=0) throw new IllegalArgumentException("unpaired prompts");
                for (int i=0;i<rows.size();i++) {
                    String[] want=rows.get(i).split("\t",-1);
                    if ("common".equals(want[2])) continue;
                    String[] other=rows.get(i^1).split("\t",-1);
                    if (!want[0].equals(other[0]) || !want[2].equals(other[2]))
                        throw new IllegalArgumentException("invalid prompt pair");
                    for (boolean switched:new boolean[]{false,true})
                        test.trial(Paths.get(args[j]).getFileName().toString(),want,other,switched);
                }
            }
        } finally {
            if (han.neural!=null) han.neural.close();
        }
    }
}
