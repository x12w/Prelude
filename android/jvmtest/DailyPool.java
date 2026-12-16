package com.shurufa.ime;

import java.io.BufferedReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Where did a Mandarin continuation fall out? Emit aggregate counts only.
 * With the whole-word scorer active, k clips the *sorted* predictions. Thus
 * a large k exposes the actual candidate pool before the final display cap. */
public final class DailyPool {
    private static final class Counts {
        int n, covered, net32, linked, pool, hit1, hit3, hit5, unknownHit3;
        int dictionary, noEntry, noLabel, noRecall, below3;
        void add(boolean listed, boolean known, boolean head, boolean table, int rank) {
            n++;
            if (listed) dictionary++;
            if (known) covered++;
            if (head) net32++;
            if (table) linked++;
            // Partition misses *after* checking the actual pool. Other
            // sources can recall a word absent from the neural vocabulary.
            if (rank==0) {
                if (!listed) noEntry++;
                else if (!known) noLabel++;
                else noRecall++;
            } else if (rank>3) below3++;
            if (rank>0) {
                pool++;
                if (rank==1) hit1++;
                if (rank<=3) {
                    hit3++;
                    if (!known) unknownHit3++;
                }
                if (rank<=5) hit5++;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=3) throw new IllegalArgumentException("data prediction cases/zh.tsv");
        Engine e=PredictionEval.load(new String[]{args[0],"",args[1]});
        Field f=Engine.class.getDeclaredField("daily");
        f.setAccessible(true);
        DailyWords model=(DailyWords) f.get(e);
        if (model==null) throw new IllegalStateException("no word scorer");
        Method listed=Engine.class.getDeclaredMethod("known",String.class);
        listed.setAccessible(true);
        Map<String,Counts> groups=new TreeMap<>();
        try (BufferedReader in=Files.newBufferedReader(Paths.get(args[2]))) {
            String s;
            while ((s=in.readLine())!=null) {
                String[] row=s.split("\t",-1);
                if (row.length!=7) throw new IllegalArgumentException("input row");
                String answer=row[5], part=row[0]+"\t"+row[2];
                if (answer.isEmpty() || answer.contains("|"))
                    throw new IllegalArgumentException("expected one reference word");
                e.setContext(row[4]);
                DailyWords.Scores scores=model.next(row[4].substring(Math.max(0,row[4].length()-Engine.CONTEXT_CHARS)));
                List<Engine.Candidate> list=e.predictNext(16384);
                if (list.size()>=16384) throw new IllegalStateException("clipped candidates");
                int rank=0;
                for (int i=0;i<list.size();i++) if (list.get(i).text.equals(answer)) { rank=i+1; break; }
                boolean head=scores!=null && Arrays.asList(scores.top).contains(answer);
                boolean table=scores!=null && (scores.near.containsKey(answer) ||
                        scores.far.containsKey(answer) || scores.endings.containsKey(answer));
                boolean entry=(boolean)listed.invoke(e,answer);
                for (int j=0;j<(answer.length()>1 ? 2 : 1);j++) {
                    String key=part+(j==1 ? "-multi":"");
                    groups.computeIfAbsent(key,k->new Counts()).add(entry,model.id(answer)>1,head,table,rank);
                }
            }
        } finally {
            model.close();
            if (e.neural!=null) e.neural.close();
        }
        System.out.println("corpus\tslice\tn\tvocabulary\tmodel32\tlinked\tpool\ttop1\ttop3\ttop5\toov3"
                +"\tdictionary\tmissing_entry\tmissing_label\tnot_recalled\tbelow3");
        for (Map.Entry<String,Counts> entry:groups.entrySet()) {
            Counts c=entry.getValue();
            if (c.hit3+c.noEntry+c.noLabel+c.noRecall+c.below3!=c.n || c.hit3+c.below3!=c.pool)
                throw new AssertionError("inconsistent counts");
            System.out.println(entry.getKey()+"\t"+c.n+"\t"+c.covered+"\t"+c.net32+"\t"+c.linked+
                    "\t"+c.pool+"\t"+c.hit1+"\t"+c.hit3+"\t"+c.hit5+"\t"+c.unknownHit3+
                    "\t"+c.dictionary+"\t"+c.noEntry+"\t"+c.noLabel+"\t"+c.noRecall+"\t"+c.below3);
        }
    }
}
