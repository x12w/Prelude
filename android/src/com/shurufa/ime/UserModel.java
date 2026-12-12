package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 本地用户模型（与 engine/src/user.rs 一致）：衰减计数、场景、造词、历史。数据只存在本机。 */
public final class UserModel {
    static final class Stat {
        double count; long last;
        double eff(long now, double hl) { return count * Math.pow(0.5, Math.max(0, now - last) / hl); }
        void bump(long now, double hl) { count = eff(now, hl) + 1; last = now; }
    }

    double halfLife = 30 * 86400.0;
    private final HashMap<String, Stat> uni = new HashMap<>();
    private final HashMap<String, Stat> bi = new HashMap<>();      // prev \1 w
    private final HashMap<String, Stat> sceneMap = new HashMap<>(); // scene \1 w
    private Stat total = new Stat();
    private final HashMap<String, Stat> leftTotal = new HashMap<>();
    private final HashMap<String, Stat> sceneTotal = new HashMap<>();
    final HashMap<String, String> phrases = new HashMap<>();
    /** 忘词/清空时通知词典删除对应的自造词条（由 Engine 设置） */
    interface Listener { void forgot(String w); void cleared(); }
    Listener listener;
    final ArrayList<String> history = new ArrayList<>();
    int maxHistory = 20000;

    private static Stat get(HashMap<String, Stat> m, String k) {
        Stat s = m.get(k);
        if (s == null) { s = new Stat(); m.put(k, s); }
        return s;
    }

    synchronized void learnWord(String prev, String w, String scene, long now) {
        get(uni, w).bump(now, halfLife);
        total.bump(now, halfLife);
        if (prev != null) {
            get(bi, prev + "\u0001" + w).bump(now, halfLife);
            get(leftTotal, prev).bump(now, halfLife);
        }
        if (scene != null && !scene.isEmpty()) {
            get(sceneMap, scene + "\u0001" + w).bump(now, halfLife);
            get(sceneTotal, scene).bump(now, halfLife);
        }
    }

    /** 撤回一次 learnWord（上屏后马上删掉，多半是选错了） */
    synchronized void unlearnWord(String prev, String w, String scene, long now) {
        dec(uni, w, now); decStat(total, now);
        if (prev != null) { dec(bi, prev + "\u0001" + w, now); dec(leftTotal, prev, now); }
        if (scene != null && !scene.isEmpty()) { dec(sceneMap, scene + "\u0001" + w, now); dec(sceneTotal, scene, now); }
    }

    private void dec(HashMap<String, Stat> m, String k, long now) {
        Stat s = m.get(k);
        if (s == null) return;
        decStat(s, now);
        if (s.count < 1e-3) m.remove(k);
    }

    private void decStat(Stat s, long now) { s.count = Math.max(0, s.eff(now, halfLife) - 1); s.last = now; }

    synchronized void removeLastHistory(String text) {
        if (!history.isEmpty() && history.get(history.size() - 1).equals(text)) history.remove(history.size() - 1);
    }

    synchronized void learnSentence(String s) {
        if (s.length() < 2) return;
        history.add(s);
        while (history.size() > maxHistory) history.remove(0);
    }

    private double eff(Stat s, long now) { return s == null ? 0 : s.eff(now, halfLife); }

    /** 返回 [[P_user(w), 证据], [P_user(w|prev), 证据], [P_scene(w), 证据]] */
    synchronized double[][] probs(String prev, String w, String scene, long now) {
        double tu = total.eff(now, halfLife);
        double pu = tu > 0 ? eff(uni.get(w), now) / tu : 0;
        double pb = 0, tb = 0;
        if (prev != null) {
            tb = eff(leftTotal.get(prev), now);
            if (tb > 0) pb = eff(bi.get(prev + "\u0001" + w), now) / tb;
        }
        double ts = eff(sceneTotal.get(scene), now);
        double ps = ts > 0 ? eff(sceneMap.get(scene + "\u0001" + w), now) / ts : 0;
        return new double[][]{{pu, tu}, {pb, tb}, {ps, ts}};
    }

    synchronized List<String> followers(String prev, long now) {
        final ArrayList<Object[]> v = new ArrayList<>();
        String p = prev + "\u0001";
        for (Map.Entry<String, Stat> e : bi.entrySet()) {
            if (e.getKey().startsWith(p)) v.add(new Object[]{e.getKey().substring(p.length()), e.getValue().eff(now, halfLife)});
        }
        java.util.Collections.sort(v, new java.util.Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) { return Double.compare((Double) b[1], (Double) a[1]); }
        });
        ArrayList<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(16, v.size()); i++) out.add((String) v.get(i)[0]);
        return out;
    }

    synchronized void clear() {
        uni.clear(); bi.clear(); sceneMap.clear(); leftTotal.clear(); sceneTotal.clear();
        phrases.clear(); history.clear(); total = new Stat();
        if (listener != null) listener.cleared();
    }

    synchronized int wordCount() { return uni.size(); }

    // ================= 记录管理（设置页"记录"） =================

    /** 输入历史，最新的在前 */
    public synchronized List<String> historyNewestFirst() {
        ArrayList<String> out = new ArrayList<>(history);
        java.util.Collections.reverse(out);
        return out;
    }

    /** idx 为 historyNewestFirst 中的位置 */
    public synchronized void removeHistory(int idx) {
        int i = history.size() - 1 - idx;
        if (i >= 0 && i < history.size()) history.remove(i);
    }

    public synchronized void editHistory(int idx, String text) {
        int i = history.size() - 1 - idx;
        if (i < 0 || i >= history.size()) return;
        if (text == null || text.trim().isEmpty()) history.remove(i); else history.set(i, text.trim());
    }

    public synchronized void clearHistory() { history.clear(); }

    /** 学到的词，按当前（衰减后）次数降序：[词, 次数] */
    public synchronized List<Object[]> wordsByCount() {
        long now = System.currentTimeMillis() / 1000;
        ArrayList<Object[]> v = new ArrayList<>();
        for (Map.Entry<String, Stat> e : uni.entrySet()) v.add(new Object[]{e.getKey(), e.getValue().eff(now, halfLife)});
        java.util.Collections.sort(v, new java.util.Comparator<Object[]>() {
            public int compare(Object[] a, Object[] b) { return Double.compare((Double) b[1], (Double) a[1]); }
        });
        return v;
    }

    public synchronized boolean isPhrase(String w) { return phrases.containsKey(w); }

    /** 忘掉一个词：删除它的计数、相关的二元/场景记录和自造词 */
    public synchronized void forgetWord(String w) {
        Stat s = uni.remove(w);
        if (s != null) total.count = Math.max(0, total.count - s.count);
        String tail = "\u0001" + w;
        java.util.Iterator<Map.Entry<String, Stat>> it = bi.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Stat> e = it.next();
            String k = e.getKey();
            if (k.endsWith(tail)) {
                Stat lt = leftTotal.get(k.substring(0, k.length() - tail.length()));
                if (lt != null) lt.count = Math.max(0, lt.count - e.getValue().count);
                it.remove();
            } else if (k.startsWith(w + "\u0001")) it.remove();
        }
        leftTotal.remove(w);
        it = sceneMap.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Stat> e = it.next();
            String k = e.getKey();
            if (k.endsWith(tail)) {
                Stat st = sceneTotal.get(k.substring(0, k.length() - tail.length()));
                if (st != null) st.count = Math.max(0, st.count - e.getValue().count);
                it.remove();
            }
        }
        phrases.remove(w);
        if (listener != null) listener.forgot(w);
    }

    synchronized void save(File f) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        Writer w = new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8");
        try {
            for (Map.Entry<String, Stat> e : uni.entrySet()) w.write("U\t" + e.getKey() + "\t" + e.getValue().count + "\t" + e.getValue().last + "\n");
            for (Map.Entry<String, Stat> e : bi.entrySet()) w.write("B\t" + e.getKey().replace('\u0001', '\t') + "\t" + e.getValue().count + "\t" + e.getValue().last + "\n");
            for (Map.Entry<String, Stat> e : sceneMap.entrySet()) w.write("S\t" + e.getKey().replace('\u0001', '\t') + "\t" + e.getValue().count + "\t" + e.getValue().last + "\n");
            for (Map.Entry<String, String> e : phrases.entrySet()) w.write("P\t" + e.getKey() + "\t" + e.getValue() + "\n");
            for (String h : history) w.write("H\t" + h + "\n");
        } finally {
            w.close();
        }
        if (!tmp.renameTo(f)) throw new IOException("rename failed");
    }

    /** 载入快照：替换当前内容（不是增量合并），重复载入同一文件结果不变 */
    synchronized void load(File f) throws IOException {
        if (!f.exists()) return;
        uni.clear(); bi.clear(); sceneMap.clear(); leftTotal.clear(); sceneTotal.clear();
        phrases.clear(); history.clear(); total = new Stat();
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        try {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t", -1);
                try {
                    if (p[0].equals("U") && p.length == 4) {
                        Stat s = st(p[2], p[3]); uni.put(p[1], s); merge(total, s);
                    } else if (p[0].equals("B") && p.length == 5) {
                        Stat s = st(p[3], p[4]); bi.put(p[1] + "\u0001" + p[2], s); merge(get(leftTotal, p[1]), s);
                    } else if (p[0].equals("S") && p.length == 5) {
                        Stat s = st(p[3], p[4]); sceneMap.put(p[1] + "\u0001" + p[2], s); merge(get(sceneTotal, p[1]), s);
                    } else if (p[0].equals("P") && p.length == 3) {
                        phrases.put(p[1], p[2]);
                    } else if (p[0].equals("H") && p.length == 2) {
                        history.add(p[1]);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        } finally {
            r.close();
        }
    }

    private static Stat st(String c, String l) {
        Stat s = new Stat(); s.count = Double.parseDouble(c); s.last = Long.parseLong(l); return s;
    }

    /** 合并两个衰减计数：先衰减到较新的时刻再相加，较早的观察不会被当成新观察 */
    private void merge(Stat t, Stat s) {
        long at = Math.max(t.last, s.last);
        t.count = t.eff(at, halfLife) + s.eff(at, halfLife);
        t.last = at;
    }
}
