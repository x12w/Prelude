package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 英文候选：前缀补全 + 键盘距离加权的纠错 + 下一词联想，并按用户习惯调整。
 * 词频来自 wordfreq（CC BY-SA 4.0 数据），二元组来自 Gutenberg 公有领域语料。
 */
public final class EnglishEngine {
    private volatile String[] words; // 按字母序
    private double[] logf;           // 与 words 对齐
    private HashMap<String, Integer> index = new HashMap<>();
    private int[] freqRank;          // 与 words 对齐：词频名次（0 = 最常用）
    private HashMap<String, String[]> followers = new HashMap<>();
    private HashMap<String, int[]> followCounts = new HashMap<>();
    // The empty prefix spans the entire alphabetically sorted dictionary.
    // A truncated scan would give almost all first-key mass to A through C.
    private volatile float[][] starts;
    private double logTotal;
    private DailyWords daily;
    private EnglishChat chat;
    volatile boolean preferChat=true;
    // 用户习惯（本机）：词次数、二元次数
    private final HashMap<String, Double> userUni = new HashMap<>();
    private final HashMap<String, Double> userBi = new HashMap<>();
    public volatile boolean privacy = false;
    public boolean correction = true;

    public static final class Suggestion {
        public final String word; public final double score; public final boolean corrected;
        Suggestion(String w, double s, boolean c) { word = w; score = s; corrected = c; }
    }

    public synchronized void load(InputStream wordsIn, InputStream bigramIn) throws IOException {
        // The dictionary is reused across settings changes. Retire the
        // previous scorer, including any native inference session it owns.
        loadDaily(null);
        BufferedReader r = new BufferedReader(new InputStreamReader(wordsIn, "UTF-8"), 1 << 16);
        final ArrayList<String> ws = new ArrayList<>();
        final ArrayList<Long> fs = new ArrayList<>();
        String line;
        long total = 0;
        while ((line = r.readLine()) != null) {
            int t = line.indexOf('\t');
            if (t < 0) continue;
            ws.add(line.substring(0, t));
            long f = Long.parseLong(line.substring(t + 1).trim());
            fs.add(f);
            total += f;
        }
        Integer[] ord = new Integer[ws.size()];
        for (int i = 0; i < ord.length; i++) ord[i] = i;
        Arrays.sort(ord, new Comparator<Integer>() {
            public int compare(Integer a, Integer b) { return ws.get(a).compareTo(ws.get(b)); }
        });
        index.clear(); followers.clear(); followCounts.clear();
        words = new String[ord.length];
        logf = new double[ord.length];
        logTotal = Math.log(total);
        freqRank = new int[ord.length];
        double[][] head=new double[27][26];
        for (int i = 0; i < ord.length; i++) {
            words[i] = ws.get(ord[i]);
            freqRank[i] = ord[i];   // 词表文件按词频降序
            logf[i] = Math.log(fs.get(ord[i])) - logTotal;
            index.put(words[i], i);
            if (words[i].isEmpty()) continue;
            int a=words[i].charAt(0)-'a';
            if (a<0 || a>=26) continue;
            double w=Math.exp(logf[i]);
            head[0][a]+=w;
            if (words[i].length()>1) {
                int b=words[i].charAt(1)-'a';
                if (b>=0 && b<26) head[a+1][b]+=w;
            }
        }
        float[][] table=new float[head.length][];
        for (int i=0;i<head.length;i++) table[i]=letterDistribution(head[i]);
        starts=table;
        r = new BufferedReader(new InputStreamReader(bigramIn, "UTF-8"), 1 << 16);
        HashMap<String, ArrayList<String>> fl = new HashMap<>();
        HashMap<String, ArrayList<Integer>> fc = new HashMap<>();
        while ((line = r.readLine()) != null) {
            String[] p = line.split("\t");
            if (p.length < 3) continue;
            ArrayList<String> l = fl.get(p[0]);
            if (l == null) { l = new ArrayList<>(); fl.put(p[0], l); fc.put(p[0], new ArrayList<Integer>()); }
            if (l.size() < 24) { l.add(p[1]); fc.get(p[0]).add(Integer.parseInt(p[2])); } // 文件按次数降序
        }
        for (Map.Entry<String, ArrayList<String>> e : fl.entrySet()) {
            followers.put(e.getKey(), e.getValue().toArray(new String[0]));
            ArrayList<Integer> c = fc.get(e.getKey());
            int[] a = new int[c.size()];
            for (int i = 0; i < a.length; i++) a[i] = c.get(i);
            followCounts.put(e.getKey(), a);
        }
    }

    public boolean ready() { return words != null; }

    // Take ownership of a private, fully prepared snapshot. The live object
    // also owns imported records and learning; neither is replaced on update.
    synchronized void adopt(EnglishEngine prepared) {
        if (prepared==this) return;
        DailyWords prior=daily;
        chat=prepared.chat;
        daily=prepared.daily;
        prepared.daily=null;
        logf=prepared.logf;
        index=prepared.index;
        freqRank=prepared.freqRank;
        followers=prepared.followers;
        followCounts=prepared.followCounts;
        starts=prepared.starts;
        logTotal=prepared.logTotal;
        words=prepared.words;
        if (prior!=null) prior.close();
    }

    synchronized boolean probe() {
        return daily!=null && daily.next(daily.word(2))!=null;
    }

    synchronized void loadDaily(InputStream data) throws IOException {
        chat=null;
        DailyWords old = daily;
        daily = data == null ? null : new DailyWords(data, false);
        if (old != null) old.close();
    }

    synchronized void loadChat(InputStream data) throws IOException {
        chat=data==null ? null : new EnglishChat(data);
    }

    private EnglishChat conversation() { return preferChat && !privacy ? chat : null; }

    synchronized float[] keyMass(String previous,String typed) {
        if (privacy || daily==null || previous==null) return null;
        DailyWords.Scores scores=daily.cached(WordContext.english(previous));
        return scores==null ? null : scores.keyMass(null,typed.toLowerCase(java.util.Locale.ROOT).replace("'",""),false);
    }

    synchronized void clearContext() {
        if (daily != null) daily.clear();
    }

    private int lowerBound(String key) {
        int lo = 0, hi = words.length;
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (words[m].compareTo(key) < 0) lo = m + 1; else hi = m;
        }
        return lo;
    }

    /** 词频名次（0 起）；用户用过的词视为常用；不认识返回 Integer.MAX_VALUE */
    public synchronized int rank(String w) {
        String l = w.toLowerCase(Locale.ROOT);
        if (!privacy && userUni.containsKey(l)) return 0;
        return dictionaryRank(l);
    }

    // Mixed Chinese typing can see the active English lexicon only. Never
    // toggle the shared model's privacy flag or read learned words and pairs.
    synchronized int dictionaryRank(String word) {
        Integer i = index.get(word.toLowerCase(Locale.ROOT));
        return i == null || freqRank == null ? Integer.MAX_VALUE : freqRank[i];
    }

    public synchronized boolean known(String w) {
        String l = w.toLowerCase(Locale.ROOT);
        return index.containsKey(l) || userUni.containsKey(l);
    }

    private double base(String w) {
        Integer i = index.get(w);
        double s = i == null ? Math.log(1e-9) : logf[i];
        if (!privacy) {
            Double u = userUni.get(w);
            if (u != null) s += Math.log(1 + u); // 用过的词往前排
        }
        return s;
    }

    private double bigram(String prev, String w) {
        if (prev == null) return 0;
        double b = 0;
        String[] f = followers.get(prev);
        if (f != null) {
            int[] c = followCounts.get(prev);
            long sum = 0;
            for (int x : c) sum += x;
            for (int i = 0; i < f.length; i++) if (f[i].equals(w)) { b = Math.log(1 + 20.0 * c[i] / sum); break; }
        }
        if (!privacy) {
            Double u = userBi.get(prev + " " + w);
            if (u != null) b += Math.log(1 + u);
        }
        return b;
    }

    /** Space uses the separate correction path, independent of the word model. */
    public synchronized List<Suggestion> suggest(String typed, String context, int k) {
        String history = privacy ? null : WordContext.english(context);
        return suggest(typed,WordContext.last(history),k,false,daily == null || privacy ? null : daily.next(history),conversation());
    }

    synchronized List<Suggestion> dictionaryCompletions(String typed,int k) {
        return suggest(typed,null,k,true,null,null);
    }

    private List<Suggestion> suggest(String typed,String prev,int k,boolean dictionary,DailyWords.Scores scores,EnglishChat speech) {
        ArrayList<Suggestion> out = new ArrayList<>();
        if (!ready() || typed.isEmpty()) return out;
        String in = typed.toLowerCase(Locale.ROOT);
        HashMap<String, Suggestion> best = new HashMap<>();
        // 补全：前缀区间里取分数最高的若干个
        int lo = lowerBound(in);
        ArrayList<Integer> range = new ArrayList<>();
        for (int i = lo; i < words.length && words[i].startsWith(in) && range.size() < 6000; i++) range.add(i);
        for (int i : range) {
            String w = words[i];
            double s = (dictionary ? logf[i] : base(w)+bigram(prev,w));
            s-=(speech==null || scores!=null ? .25 : .13)*(w.length()-in.length());
            if (speech!=null && scores==null) s+=speech.adjustment(w,logf[i]);
            if (scores != null) s += .82 * Math.log1p(scores.probability(w) / Math.max(1e-7, Math.exp(logf[i])));
            if (w.equals(in)) s += 2; // 原样就是一个词时优先
            put(best, new Suggestion(w, s, false));
        }
        if (!dictionary && !privacy) for (Map.Entry<String, Double> e : userUni.entrySet()) {
            String w = e.getKey();
            if (w.startsWith(in) && !index.containsKey(w)) put(best, new Suggestion(w, Math.log(1e-7) + Math.log(1 + e.getValue()) + (w.equals(in) ? 2 : 0), false));
        }
        if (speech!=null) for (Map.Entry<String,Double> e:speech.completions(in).entrySet()) {
            String w=e.getKey();
            double s=e.getValue()-.25*(w.length()-in.length())+(w.equals(in) ? 2 : 0);
            if (scores!=null) {
                if (in.length()<3 || index.containsKey(w)) continue;
                s-=2;
            } else if (in.length()<3) s-=.75;
            put(best,new Suggestion(w,s,false));
        }
        // 纠错：一次编辑（相邻键替换代价低）
        if (!dictionary && correction && in.length() >= 2) {
            for (Object[] v : edits(in)) {
                String w = (String) v[0];
                if (!index.containsKey(w) && (privacy || !userUni.containsKey(w))) continue;
                double s = base(w) + bigram(prev, w) - (Double) v[1];
                if (speech!=null && scores==null) s-=.65;
                put(best, new Suggestion(w, s, true));
            }
        }
        out.addAll(best.values());
        Collections.sort(out, new Comparator<Suggestion>() {
            public int compare(Suggestion a, Suggestion b) { return Double.compare(b.score, a.score); }
        });
        while (out.size() > k) out.remove(out.size() - 1);
        return out;
    }

    private static void put(HashMap<String, Suggestion> m, Suggestion s) {
        Suggestion o = m.get(s.word);
        if (o == null || o.score < s.score) m.put(s.word, s);
    }

    /** 单步编辑变体与代价：替换（按键盘距离）、删除、插入、相邻颠倒 */
    private List<Object[]> edits(String w) {
        ArrayList<Object[]> out = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        int n = w.length();
        for (int i = 0; i < n; i++) {
            char c = w.charAt(i);
            for (char d = 'a'; d <= 'z'; d++) {
                if (d == c) continue;
                double dist = KeyGeometry.distance(c, d);
                String v = w.substring(0, i) + d + w.substring(i + 1);
                if (seen.add(v)) out.add(new Object[]{v, dist <= TypingRules.SLIP_RADIUS ? 2.5 + dist : 6.0});
            }
            String del = w.substring(0, i) + w.substring(i + 1);
            if (seen.add(del)) out.add(new Object[]{del, (i > 0 && w.charAt(i - 1) == c) ? 2.5 : 4.0});
            if (i + 1 < n) {
                String tr = w.substring(0, i) + w.charAt(i + 1) + c + w.substring(i + 2);
                if (seen.add(tr)) out.add(new Object[]{tr, 2.0}); // 颠倒很常见（recieve）
            }
        }
        for (int i = 0; i <= n; i++) for (char d = 'a'; d <= 'z'; d++) {
            String ins = w.substring(0, i) + d + w.substring(i);
            if (seen.add(ins)) out.add(new Object[]{ins, 4.0});
        }
        out.add(new Object[]{w.replace("'", ""), 9.0});
        // 常见缩写不打撇号：dont → don't
        for (int i = 1; i < n; i++) {
            String ap = w.substring(0, i) + "'" + w.substring(i);
            if (seen.add(ap)) out.add(new Object[]{ap, 1.0});
        }
        return out;
    }

    /**
     * 判断是否将纠错建议排在原词之前，如 teh、recieve。
     * 用户自己用过的词不改。
     */
    public synchronized String autoCorrect(String typed, String prev) {
        String in = typed.toLowerCase(Locale.ROOT);
        if (!correction || in.length() < 2 || mixedCase(typed) || (!privacy && userUni.containsKey(in))) return null;
        EnglishChat speech=conversation();
        if (speech!=null && speech.literal(in)) return null;
        double typedScore = Double.NEGATIVE_INFINITY;
        Suggestion bestC = null;
        for (Suggestion s : suggest(in, WordContext.last(prev), 8, false, null, null)) {
            if (s.word.equals(in)) typedScore = s.score;
            else if (s.corrected && bestC == null && !(in.length() <= 3 && s.word.length() < in.length())) bestC = s;
        }
        if (bestC == null) return null;
        // 漏打撇号（dont → don't）：撇号形式更常见就改
        if (bestC.word.indexOf('\'') >= 0 && in.indexOf('\'') < 0 && bestC.word.replace("'", "").equals(in) && base(bestC.word) > base(in)) return bestC.word;
        typedScore -= 2; // 去掉"原样是词"的展示加分，只比较语言模型分
        if (Double.isInfinite(typedScore) || bestC.score - typedScore > AUTO_MARGIN) return bestC.word;
        return null;
    }

    static final double AUTO_MARGIN = 5.0;

    /** 下一词联想 */
    synchronized List<String> predict(String context,int k,InterestLexicon interests) {
        List<String> base=predict(context,k);
        if (privacy || context==null || !ready() || k<=0 || !"en".equals(interests.language)) return base;
        int at=1;
        for (InterestLexicon.Entry term:interests.after(WordContext.last(WordContext.english(context)))) {
            int old=-1;
            for (int i=0;i<base.size();i++) if (base.get(i).equalsIgnoreCase(term.word)) { old=i; break; }
            if (old>=0 && old<=at) continue;
            if (old>=0) base.remove(old);
            base.add(Math.min(at,base.size()),term.word);
            if (base.size()>k) base.remove(k);
            if ((at+=2)>=Math.min(k,6)) break;
        }
        return base;
    }

    public synchronized List<String> predict(String context, int k) {
        ArrayList<String> out = new ArrayList<>();
        if (privacy || context == null || !ready() || k <= 0) return out;
        String history = WordContext.english(context);
        String prev = WordContext.last(history);
        if (prev == null) return out;
        final HashMap<String, Double> sc = new HashMap<>();
        String[] f = followers.get(prev);
        if (f != null) for (String w : f) sc.put(w, bigram(prev, w) + 0.3 * base(w));
        if (!privacy) {
            String p = prev + " ";
            for (Map.Entry<String, Double> e : userBi.entrySet())
                if (e.getKey().startsWith(p)) { String w = e.getKey().substring(p.length()); sc.put(w, bigram(prev, w) + 0.3 * base(w)); }
        }
        DailyWords.Scores scores = daily == null ? null : daily.next(history);
        if (scores != null) {
            for (String w : scores.top)
                if (index.containsKey(w) && !sc.containsKey(w)) sc.put(w, bigram(prev,w) + .3*base(w));
            for (Map.Entry<String,Double> entry : sc.entrySet()) {
                String w = entry.getKey();
                Double count = privacy ? null : userBi.get(prev+" "+w);
                double learned = count == null ? 0 : Math.min(.6,.14*count);
                entry.setValue(scores.probability(w) + .01 * Math.exp(entry.getValue()) + learned);
            }
            // A new collocation may have no label in the model yet. Give
            // a concentrated dictionary distribution a small share when
            // there is only one word of context. Shrink low-count evidence.
            if (f!=null && f.length<=8 && scores.length==1) {
                int[] counts=followCounts.get(prev);
                long mass=16;
                for (int c:counts) mass+=c;
                for (int i=0;i<f.length;i++)
                    sc.put(f[i],sc.get(f[i])+.09*counts[i]/mass);
            }
        }
        out.addAll(sc.keySet());
        Collections.sort(out, new Comparator<String>() {
            public int compare(String a, String b) { return Double.compare(sc.get(b), sc.get(a)); }
        });
        while (out.size() > k) out.remove(out.size() - 1);
        return out;
    }

    /** P(下一个字母 | 已输入前缀)，供触摸纠错 */
    public float[] nextLetterPrior(String prefix) {
        if (!ready()) return null;
        String in = prefix.toLowerCase(Locale.ROOT);
        if (in.isEmpty() || in.length()==1 && in.charAt(0)>='a' && in.charAt(0)<='z') {
            float[][] table=starts;
            if (table==null) return null;
            float[] row=table[in.isEmpty() ? 0 : 1+in.charAt(0)-'a'];
            return row==null ? null : row.clone();
        }
        return longerPrefix(in);
    }

    private synchronized float[] longerPrefix(String in) {
        if (!ready()) return null;
        double[] w = new double[26];
        int lo = lowerBound(in), cnt = 0;
        for (int i = lo; i < words.length && words[i].startsWith(in) && cnt < 8000; i++, cnt++) {
            if (words[i].length() <= in.length()) continue;
            char c = words[i].charAt(in.length());
            if (c >= 'a' && c <= 'z') w[c - 'a'] += Math.exp(logf[i]);
        }
        return letterDistribution(w);
    }

    private static float[] letterDistribution(double[] w) {
        float[] out = new float[26];
        double tot = 0;
        for (double x : w) tot += x;
        if (tot <= 0) return null;
        for (int c = 0; c < 26; c++) out[c] = (float) (0.85 * w[c] / tot + 0.15 / 26);
        return out;
    }

    public synchronized void learn(String prev, String w) {
        if (privacy || w.isEmpty()) return;
        w = w.toLowerCase(Locale.ROOT);
        Double u = userUni.get(w);
        userUni.put(w, (u == null ? 0 : u) + 1);
        link(prev,w,true);
    }

    /** 撤回一次 learn */
    public synchronized void unlearn(String prev, String w) {
        if (w == null || w.isEmpty()) return;
        w = w.toLowerCase(Locale.ROOT);
        Double u = userUni.get(w);
        if (u != null) { if (u <= 1) userUni.remove(w); else userUni.put(w, u - 1); }
        link(prev,w,false);
    }

    synchronized void link(String prev,String word,boolean present) {
        if (prev==null) return;
        String key=prev.toLowerCase(Locale.ROOT)+" "+word.toLowerCase(Locale.ROOT);
        Double value=userBi.get(key);
        if (present) userBi.put(key,(value==null ? 0 : value)+1);
        else if (value!=null && value<=1) userBi.remove(key);
        else if (value!=null) userBi.put(key,value-1);
    }

    public synchronized List<Object[]> userWords() {
        ArrayList<Object[]> v = new ArrayList<>();
        for (Map.Entry<String, Double> e : userUni.entrySet()) v.add(new Object[]{e.getKey(), e.getValue()});
        Collections.sort(v, new Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) { return Double.compare((Double) b[1], (Double) a[1]); }
        });
        return v;
    }

    private int editEpoch;
    synchronized int editEpoch() { return editEpoch; }

    public synchronized void forget(String w) {
        editEpoch++;
        userUni.remove(w);
        java.util.Iterator<String> it = userBi.keySet().iterator();
        while (it.hasNext()) { String k = it.next(); if (k.startsWith(w + " ") || k.endsWith(" " + w)) it.remove(); }
    }

    public synchronized void clearUser() { editEpoch++; userUni.clear(); userBi.clear(); }

    synchronized void exportRecords(RecordArchive out) { out.english.putAll(userUni); }
    synchronized boolean hasUserWord(String word) { return userUni.containsKey(word); }
    synchronized int userWordCount() { return userUni.size(); }
    synchronized void publishImport(Map<String,Double> additions) { editEpoch++; userUni.putAll(additions); }

    public synchronized void save(File f) throws IOException {
        stageImport(f,Collections.<String,Double>emptyMap());
    }

    synchronized void stageImport(File file,Map<String,Double> additions) throws IOException {
        File tmp=new File(file.getPath()+".tmp");
        try {
            try (FileOutputStream out=new FileOutputStream(tmp); Writer w=new OutputStreamWriter(out,"UTF-8")) {
                for (Map.Entry<String,Double> e:userUni.entrySet()) w.write("U\t"+e.getKey()+"\t"+e.getValue()+"\n");
                for (Map.Entry<String,Double> e:additions.entrySet()) w.write("U\t"+e.getKey()+"\t"+e.getValue()+"\n");
                for (Map.Entry<String,Double> e:userBi.entrySet()) w.write("B\t"+e.getKey()+"\t"+e.getValue()+"\n");
                w.flush();
                out.getFD().sync();
            }
            if (!tmp.renameTo(file)) throw new IOException("save English records");
        } finally { tmp.delete(); }
    }

    public synchronized void loadUser(File f) {
        if (!f.exists()) return;
        editEpoch++;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String l;
            while ((l = r.readLine()) != null) {
                String[] p = l.split("\t");
                if (p.length != 3) continue;
                try { (p[0].equals("U") ? userUni : userBi).put(p[1], Double.parseDouble(p[2])); } catch (NumberFormatException ignored) { }
            }
            r.close();
        } catch (IOException ignored) { }
    }

    /** Capital letters inside a word usually carry meaning (iPhone, GitHub).
     * Offer alternatives but never replace that spelling automatically. */
    private static boolean mixedCase(String s) {
        boolean lower=false, innerUpper=false;
        for (int i=0; i<s.length(); i++) {
            char c=s.charAt(i);
            if (Character.isLowerCase(c)) lower=true;
            if (i>0 && Character.isUpperCase(c)) innerUpper=true;
        }
        return lower && innerUpper;
    }

    public static String matchCase(String typed,String word) {
        return matchCase(typed,word,false);
    }

    static String matchCase(String typed,String word,boolean locked) {
        if (word.isEmpty()) return word;
        boolean prefix=word.regionMatches(true,0,typed,0,typed.length());
        if (locked) {
            String upper=word.toUpperCase(Locale.ROOT);
            return prefix ? typed+upper.substring(typed.length()) : upper;
        }
        if (prefix && mixedCase(typed)) return typed+word.substring(typed.length());
        // A single initial followed by an apostrophe (I') is still title case.
        int capitals=0;
        for (int i=0;i<typed.length();i++) if (Character.isUpperCase(typed.charAt(i))) capitals++;
        boolean upper=capitals>1 && typed.equals(typed.toUpperCase(Locale.ROOT));
        return nextCase(word,!typed.isEmpty() && Character.isUpperCase(typed.charAt(0)),upper);
    }

    static String nextCase(String word,boolean shift,boolean locked) {
        if (word.isEmpty()) return word;
        if (locked) return word.toUpperCase(Locale.ROOT);
        if (shift || word.equals("i") || word.startsWith("i'"))
            return Character.toUpperCase(word.charAt(0))+word.substring(1);
        return word;
    }
}
