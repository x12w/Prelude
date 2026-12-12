import com.shurufa.ime.*;
import java.io.*;
import java.util.*;
public class T9Demo {
    public static void main(String[] a) throws Exception {
        Engine e = new Engine();
        e.load(new FileInputStream("../data/lexicon.tsv"), new FileInputStream("../data/bigram.tsv"));
        e.t9 = true;
        for (String in : new String[]{"64426", "9466448", "zhong'48", "94'664", "4264", "742634"}) {
            List<Engine.Candidate> c = e.query(in);
            StringBuilder b = new StringBuilder(in + " → ");
            for (int i = 0; i < Math.min(6, c.size()); i++) b.append(c.get(i).text).append('(').append(e.pinyinOf(c.get(i))).append(") ");
            int[] sp = new int[1];
            b.append(" | 拼音栏 ").append(e.t9Syllables(in, sp).subList(0, Math.min(8, e.t9Syllables(in, sp).size()))).append(" @").append(sp[0]);
            System.out.println(b);
        }
        // 选首词后剩余
        List<Engine.Candidate> c = e.query("9466448");
        Engine.Candidate pick = null;
        for (Engine.Candidate x : c) if (x.text.equals("中")) pick = x;
        if (pick != null) { Engine.SelectResult r = e.select("9466448", pick); System.out.println("选 中 → 剩余 " + r.remaining + " 候选 " + e.query(r.remaining).get(0).text + " 已选 " + e.pendingText()); }
    }
}
