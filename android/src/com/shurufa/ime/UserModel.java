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

/** 本地用户模型。Android 在基本词频、场景、造词、历史上另加同类输入的改选权重。 */
public final class UserModel {
    static final class Stat {
        double count; long last;
        double eff(long now, double hl) {
            if (count == 0 || now <= last) return count;
            return DecoderBackend.LEARNING.decay(count, now - last, hl);
        }
        void bump(long now, double hl) { count = eff(now, hl) + 1; last = now; }
    }

    // 每个已学词和输入类型只保留一个衰减分数。落盘按快照时间折算，不保存按键、改选顺序和次数。
    private static final int MAX_CHOICES = 192;
    private static final double CHOICE_HALF_LIFE = 2 * 86400.0, MAX_BOOST = 4.5, MIN_BOOST = .007;
    private final HashMap<String, Preference> recent = new HashMap<>();
    private long choiceStep;

    private static final class Preference {
        final String word;
        final int kind;
        final long time, step;
        final double score;

        Preference(String word, int kind, long time, long step, double score) {
            this.word = word; this.kind = kind; this.time = time; this.step = step; this.score = score;
        }

        String key() { return kind + word; }

        double value(long now, long currentStep) {
            double age = Math.max(0, now-time) / CHOICE_HALF_LIFE + (currentStep-step) / 32.0;
            return score * Math.pow(.5, age);
        }
    }

    /** 短时撤销只需恢复刚写入的分数和可能腾出的位置。 */
    static final class Choice {
        final Preference added, replaced;
        Choice(Preference added, Preference replaced) { this.added = added; this.replaced = replaced; }
    }

    private boolean validChoice(String word, int kind) {
        return kind >= 1 && kind <= 5 && !word.isEmpty() && word.length() <= 12 && uni.containsKey(word)
                && !ReviewHistory.sensitive(word);
    }

    synchronized Choice chose(String word, int kind, long now) {
        if (now <= 0 || !validChoice(word, kind)) return null;
        Preference previous = recent.get(kind + word);
        double extra = previous == null ? 0 : previous.value(now, choiceStep + 1);
        if (previous == null && recent.size() >= MAX_CHOICES) {
            double low = Double.POSITIVE_INFINITY;
            for (Preference item : recent.values()) {
                double value = item.value(now, choiceStep);
                if (value < low) { previous = item; low = value; }
            }
            recent.remove(previous.key());
        }
        Preference next = new Preference(word, kind, now, ++choiceStep, Math.min(MAX_BOOST, 1.75 + extra));
        recent.put(next.key(), next);
        return new Choice(next, previous);
    }

    synchronized boolean undoChoice(Choice item) {
        // A cursor edit can remove an earlier choice while a different word
        // is more recent. Only withdraw the exact score we still own.
        if (item == null || recent.get(item.added.key()) != item.added) return false;
        recent.remove(item.added.key());
        if (item.replaced != null && uni.containsKey(item.replaced.word) && !recent.containsKey(item.replaced.key()))
            recent.put(item.replaced.key(), item.replaced);
        if (item.added.step == choiceStep) choiceStep--;
        return true;
    }

    /** 每次查询只取一次快照。两天或 32 次改选后证据减半，只提升同种输入的整词。 */
    synchronized Map<String, Double> choiceBoost(int kind, long now) {
        if (recent.isEmpty()) return java.util.Collections.emptyMap();
        HashMap<String, Double> boosts = new HashMap<>();
        for (Preference item : recent.values()) if (item.kind == kind) {
            double value = item.value(now, choiceStep);
            if (value >= MIN_BOOST) boosts.put(item.word, value);
        }
        return boosts;
    }

    double halfLife = LearningRules.HALF_LIFE_DAYS * 86400.0;
    private final HashMap<String, Stat> uni = new HashMap<>();
    private final HashMap<String, Stat> bi = new HashMap<>();      // prev \1 w
    private final HashMap<String, Stat> sceneMap = new HashMap<>(); // scene \1 w
    private Stat total = new Stat();
    private final HashMap<String, Stat> leftTotal = new HashMap<>();
    private final HashMap<String, Stat> sceneTotal = new HashMap<>();
    final HashMap<String, String> phrases = new HashMap<>();
    /** 忘词/清空时通知词典删除对应的自造词条（由 Engine 设置） */
    interface Listener { void forgot(String w); void cleared(); void restored(); }
    Listener listener;
    private volatile ReviewHistory history = new ReviewHistory();
    private int editEpoch;
    synchronized int editEpoch() { return editEpoch; }
    int maxHistory = RecordArchive.MAX_HISTORY;

    private static Stat get(HashMap<String, Stat> m, String k) {
        Stat s = m.get(k);
        if (s == null) { s = new Stat(); m.put(k, s); }
        return s;
    }

    synchronized void learnWord(String prev, String w, String scene, long now) {
        get(uni, w).bump(now, halfLife);
        total.bump(now, halfLife);
        link(prev,w,now,true);
        if (scene != null && !scene.isEmpty()) {
            get(sceneMap, scene + "\u0001" + w).bump(now, halfLife);
            get(sceneTotal, scene).bump(now, halfLife);
        }
    }

    /** 撤回一次 learnWord（上屏后马上删掉，多半是选错了） */
    synchronized void unlearnWord(String prev, String w, String scene, long now) {
        dec(uni, w, now); decStat(total, now);
        link(prev,w,now,false);
        if (scene != null && !scene.isEmpty()) { dec(sceneMap, scene + "\u0001" + w, now); dec(sceneTotal, scene, now); }
    }

    synchronized void link(String prev,String word,long now,boolean present) {
        if (prev==null) return;
        String key=prev+"\u0001"+word;
        if (present) {
            get(bi,key).bump(now,halfLife);
            get(leftTotal,prev).bump(now,halfLife);
        } else {
            dec(bi,key,now);
            dec(leftTotal,prev,now);
        }
    }

    private void dec(HashMap<String, Stat> m, String k, long now) {
        Stat s = m.get(k);
        if (s == null) return;
        decStat(s, now);
        if (s.count < 1e-3) m.remove(k);
    }

    private void decStat(Stat s, long now) { s.count = Math.max(0, s.eff(now, halfLife) - 1); s.last = now; }

    /** Only the row created by this exact accepted commit may be revised. A
     * partial word is unreviewed and gets no inherited reading or neighbour. */
    static final class RowEdit {
        ReviewHistory.Row original,current,following;
        int slot=-1;
        RowEdit(ReviewHistory.Row row) { original=current=row; }
    }

    synchronized void revise(RowEdit edit,String retained) {
        if (edit==null) return;
        ArrayList<ReviewHistory.Row> rows=history.rows;
        boolean complete=edit.original.text.equals(retained);
        boolean keep=complete || retained.length()>=2 && !ReviewHistory.sensitive(retained);
        if (edit.current!=null) {
            int index=rows.size()-1;
            while (index>=0 && rows.get(index).origin!=edit.current.origin) index--;
            if (index<0 || rows.get(index).approved()) return;
            // A previous edit may have severed the link to its predecessor.
            // Do not reconnect the row to an unrelated message on recovery.
            if (rows.get(index).origin==edit.original.origin) edit.original=rows.get(index);
            edit.slot=index;
            if (index+1<rows.size() && rows.get(index+1).follows) edit.following=rows.get(index+1);
            history.edit(rows.get(index),null);
            edit.current=null;
        }
        if (!keep || edit.slot<0 || edit.slot>rows.size() || rows.size()>=maxHistory) return;
        edit.current=complete ? edit.original : new ReviewHistory.Row(retained,"",0);
        rows.add(edit.slot,edit.current);
        if (complete && edit.following!=null && edit.slot+1<rows.size()
                && rows.get(edit.slot+1).origin==edit.following.origin && !edit.following.approved())
            rows.set(edit.slot+1,edit.following);
    }

    synchronized void learnSentence(String s) { learnSentence(s, ""); }

    synchronized void learnSentence(String s, String reading) { learnSentence(s, reading, null); }

    synchronized ReviewHistory.Row learnSentence(String s, String reading, ReviewHistory.Row previous) {
        if (s.length() < 2) return null;
        int size = history.rows.size();
        boolean adjacent = previous != null && size > 0 && history.rows.get(size-1) == previous
                && ReviewHistory.eligible(previous.text) && ReviewHistory.eligible(s);
        ReviewHistory.Row row = new ReviewHistory.Row(s, reading, 0, adjacent);
        history.add(row, maxHistory);
        return row;
    }

    synchronized int recordCount() { return history.rows.size(); }

    synchronized List<ReviewHistory.Row> records() {
        ArrayList<ReviewHistory.Row> out = new ArrayList<>(history.rows);
        java.util.Collections.reverse(out);
        return out;
    }

    synchronized void editRecord(ReviewHistory.Row row, String replacement) {
        editEpoch++;
        history.edit(row, replacement);
    }

    ReviewHistory.Snapshot reviewed() { return history.snapshot; }

    private ReviewHistory copyHistory() {
        ReviewHistory next = new ReviewHistory();
        next.rows.addAll(history.rows);
        next.snapshot = history.snapshot;
        return next;
    }

    synchronized boolean changeHistory(File file, ReviewHistory.Row row, String text) throws IOException {
        ReviewHistory next = copyHistory();
        if (row == null) next.clear();
        else {
            if (!next.rows.contains(row)) return false;
            next.edit(row, text);
        }
        save(file, next);
        history = next;
        editEpoch++;
        return true;
    }

    // Persist the complete change before publishing a new immutable model snapshot. Failed
    // writes and stale row identities leave the previous choices in memory and on disk.
    synchronized boolean updateReviewed(File file, java.util.Collection<ReviewHistory.Row> chosen,
                                        boolean approve, int days, long now) throws IOException {
        ReviewHistory next = copyHistory();
        if (chosen == null) {
            if (next.snapshot.selected.isEmpty() || (days != 0 && !ReviewHistory.due(next.snapshot.trainedAt, days, now)))
                return false;
            next.refresh(now);
        } else if (!next.decide(chosen, approve, now)) return false;
        save(file, next);
        history = next;
        if (chosen!=null) editEpoch++;
        return true;
    }

    synchronized boolean putPhrase(String text, String reading) {
        return phrases.put(text, reading) == null;
    }
    /** 撤回新造词：只删词条，不动计数、历史和授权 */
    synchronized void removePhrase(String w) {
        if (phrases.remove(w) != null && listener != null) listener.forgot(w);
    }
    synchronized Map<String, String> phraseSnapshot() { return new HashMap<>(phrases); }

    private double eff(Stat s, long now) { return s == null ? 0 : s.eff(now, halfLife); }

    // Keep the aggregate lookup and the three individual terms under the
    // same lock. Each engine owns its numerical scratch state.
    synchronized LearningPolicy.Evidence evidence(String prev, String w, String scene, long now,
                                                  LearningPolicy.Scoring scores) {
        double tu = scores.words.read(total.count, now - total.last, halfLife);
        double pu = tu > 0 ? eff(uni.get(w), now) / tu : 0;
        Stat left = prev == null ? null : leftTotal.get(prev);
        double tb = left == null ? 0 : scores.pairs.read(left.count, now - left.last, halfLife);
        double pb = tb > 0 ? eff(bi.get(prev + "\u0001" + w), now) / tb : 0;
        Stat group = sceneTotal.get(scene);
        double ts = group == null ? 0 : scores.scenes.read(group.count, now - group.last, halfLife);
        double ps = ts > 0 ? eff(sceneMap.get(scene + "\u0001" + w), now) / ts : 0;
        return scores.sample(pu, tu, pb, tb, ps, ts);
    }

    /** Diagnostic view of the three distributions, outside the decoding loop. */
    double[][] probs(String prev, String w, String scene, long now) {
        LearningPolicy.Evidence p = evidence(prev, w, scene, now, DecoderBackend.LEARNING.new Scoring());
        return new double[][]{{p.word, p.wordTotal}, {p.pair, p.pairTotal}, {p.scene, p.sceneTotal}};
    }

    // Reuse decayed transitions without registering a new phrase. Distinct
    // word counts alone do not show that a path is familiar at the start.
    synchronized boolean learnedOpening(int[] path, List<String> words, long now) {
        if (path.length < 2) return false;
        String prev = LearningPolicy.START;
        for (int id : path) {
            String word = words.get(id);
            if (!uni.containsKey(word) || eff(bi.get(prev + "\u0001" + word), now) < .5) return false;
            prev = word;
        }
        return true;
    }

    /** Only reweight words that are already proposed at the beginning of a
     * sentence. A name picked in a conversation cannot create a new starter. */
    synchronized double openingPreference(String word, long now) {
        double uses = eff(bi.get(LearningPolicy.START + "\u0001" + word), now);
        // A single accepted word is weak evidence, especially after an
        // editor change. Require repetition before a starter moves.
        return Math.min(1.55, .65 * Math.log1p(1.5 * Math.max(0, uses-1.25)));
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
        editEpoch++;
        recent.clear(); choiceStep = 0;
        uni.clear(); bi.clear(); sceneMap.clear(); leftTotal.clear(); sceneTotal.clear();
        phrases.clear(); history.clear(); total = new Stat();
        if (listener != null) listener.cleared();
    }

    synchronized int wordCount() { return uni.size(); }

    // ================= 记录管理（设置页"记录"） =================

    /** 输入历史，最新的在前 */
    public synchronized List<String> historyNewestFirst() {
        ArrayList<String> out = new ArrayList<>(history.rows.size());
        for (int i = history.rows.size() - 1; i >= 0; --i) out.add(history.rows.get(i).text);
        return out;
    }

    public synchronized void removeHistory(int idx) { editHistory(idx, null); }

    public synchronized void editHistory(int idx, String text) {
        editEpoch++;
        int i = history.rows.size() - 1 - idx;
        if (i >= 0 && i < history.rows.size()) history.edit(history.rows.get(i), text);
    }

    public synchronized void clearHistory() { editEpoch++; history.clear(); }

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

    public synchronized boolean knows(String w) { return uni.containsKey(w); }

    synchronized java.util.HashSet<String> knownAmong(int[] ids, java.util.List<String> words) {
        java.util.HashSet<String> known = new java.util.HashSet<>();
        for (int id : ids) if (uni.containsKey(words.get(id))) known.add(words.get(id));
        return known;
    }
    public synchronized boolean isPhrase(String w) { return phrases.containsKey(w); }

    /** 忘掉一个词：删除它的计数、相关的二元/场景记录和自造词 */
    public synchronized void forgetWord(String w) {
        editEpoch++;
        history.forget(w);
        for (int kind = 1; kind <= 5; kind++) recent.remove(kind + w);
        Stat s = uni.remove(w);
        if (s != null) subtract(total, s);
        String tail = "\u0001" + w;
        java.util.Iterator<Map.Entry<String, Stat>> it = bi.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Stat> e = it.next();
            String k = e.getKey();
            if (k.endsWith(tail)) {
                Stat lt = leftTotal.get(k.substring(0, k.length() - tail.length()));
                if (lt != null) subtract(lt, e.getValue());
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
                if (st != null) subtract(st, e.getValue());
                it.remove();
            }
        }
        phrases.remove(w);
        if (listener != null) listener.forgot(w);
    }

    private void subtract(Stat total, Stat part) {
        long at = Math.max(total.last, part.last);
        total.count = Math.max(0, total.eff(at, halfLife) - part.eff(at, halfLife));
        total.last = at;
    }

    // H stays readable by old versions. X is only for records containing TSV control characters.
    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String unescape(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); ++i) {
            char ch = text.charAt(i);
            if (ch == '\\' && i + 1 < text.length()) {
                ch = text.charAt(++i);
                ch = ch == 't' ? '\t' : ch == 'n' ? '\n' : ch == 'r' ? '\r' : ch;
            }
            out.append(ch);
        }
        return out.toString();
    }

    synchronized void exportRecords(RecordArchive out,int sections) {
        if ((sections&RecordArchive.HISTORY)!=0) out.history.addAll(history.rows);
        if ((sections&RecordArchive.CHINESE)!=0) for (Map.Entry<String,Stat> e:uni.entrySet()) {
            Stat s=e.getValue();
            out.chinese.put(e.getKey(),new RecordArchive.Word(s.count,s.last,phrases.get(e.getKey())));
        }
    }

    // Caller holds both user-model locks through staging, disk commit and publication.
    synchronized ReviewHistory stageImport(File file,RecordArchive additions) throws IOException {
        ReviewHistory next=history;
        if (!additions.history.isEmpty()) {
            next=copyHistory();
            if (next.rows.size()+additions.history.size()>maxHistory) throw new IOException();
            // A previously trimmed history can start with an orphaned adjacency bit.
            if (!next.rows.isEmpty() && next.rows.get(0).follows) {
                ReviewHistory.Row r=next.rows.get(0);
                next.rows.set(0,new ReviewHistory.Row(r.text,r.reading,r.approvedAt,false));
                next.refresh(history.snapshot.trainedAt);
            }
            next.rows.addAll(0,additions.history);
        }
        save(file,next,additions.chinese);
        return next;
    }

    synchronized void publishImport(ReviewHistory next,RecordArchive additions) {
        editEpoch++;
        history=next;
        boolean restore=false;
        for (Map.Entry<String,RecordArchive.Word> entry:additions.chinese.entrySet()) {
            RecordArchive.Word item=entry.getValue();
            Stat stat=new Stat();
            stat.count=item.count; stat.last=item.last;
            uni.put(entry.getKey(),stat);
            merge(total,stat);
            if (!item.reading.isEmpty()) {
                phrases.put(entry.getKey(),item.reading);
                restore=true;
            }
        }
        if (restore && listener!=null) listener.restored();
    }

    synchronized void save(File f) throws IOException { save(f, history); }

    private void save(File f, ReviewHistory history) throws IOException {
        save(f,history,java.util.Collections.<String,RecordArchive.Word>emptyMap());
    }

    private void save(File f, ReviewHistory history,Map<String,RecordArchive.Word> additions) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        boolean written = false;
        try {
            try (FileOutputStream stream = new FileOutputStream(tmp);
                 Writer w = new OutputStreamWriter(stream, "UTF-8")) {
                for (Map.Entry<String, Stat> e : uni.entrySet()) w.write("U\t" + e.getKey() + "\t" + e.getValue().count + "\t" + e.getValue().last + "\n");
                for (Map.Entry<String, Stat> e : bi.entrySet()) w.write("B\t" + e.getKey().replace('\u0001', '\t') + "\t" + e.getValue().count + "\t" + e.getValue().last + "\n");
                for (Map.Entry<String, Stat> e : sceneMap.entrySet()) w.write("S\t" + e.getKey().replace('\u0001', '\t') + "\t" + e.getValue().count + "\t" + e.getValue().last + "\n");
                for (Map.Entry<String, String> e : phrases.entrySet()) w.write("P\t" + e.getKey() + "\t" + e.getValue() + "\n");
                for (Map.Entry<String,RecordArchive.Word> e:additions.entrySet()) {
                    RecordArchive.Word item=e.getValue();
                    w.write("U\t"+e.getKey()+"\t"+item.count+"\t"+item.last+"\n");
                    if (!item.reading.isEmpty()) w.write("P\t"+e.getKey()+"\t"+item.reading+"\n");
                }
                long savedAt = System.currentTimeMillis() / 1000;
                for (Preference item : recent.values()) {
                    double value = item.value(savedAt, choiceStep);
                    if (value >= MIN_BOOST && uni.containsKey(item.word))
                        w.write("C\t" + item.kind + "\t" + item.word + "\t" + value + "\t" + savedAt + "\n");
                }
                for (ReviewHistory.Row r : history.rows) {
                    String h = r.text;
                    boolean escaped = h.indexOf('\t') >= 0 || h.indexOf('\n') >= 0 || h.indexOf('\r') >= 0;
                    w.write(escaped ? "X\t" + escape(h) + "\n" : "H\t" + h + "\n");
                    if (r.approved() || !r.reading.isEmpty() || r.follows)
                        w.write("R\t" + r.approvedAt + "\t" + r.reading + (r.follows ? "\t1\n" : "\n"));
                }
                if (!history.snapshot.selected.isEmpty()) w.write("T\t" + history.snapshot.trainedAt + "\n");
                w.flush();
                stream.getFD().sync();
            }
            if (!tmp.renameTo(f)) throw new IOException("rename failed");
            written = true;
        } finally {
            if (!written) tmp.delete();
        }
    }

    /** 载入快照：替换当前内容（不是增量合并），重复载入同一文件结果不变 */
    synchronized void load(File f) throws IOException {
        if (!f.exists()) return;
        editEpoch++;
        recent.clear(); choiceStep = 0;
        uni.clear(); bi.clear(); sceneMap.clear(); leftTotal.clear(); sceneTotal.clear();
        phrases.clear(); history.clear(); total = new Stat();
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        long trainedAt = 0;
        boolean followsHistory = false;
        try {
            String line;
            while ((line = r.readLine()) != null) {
                boolean metadata = followsHistory;
                followsHistory = false;
                String[] p = line.split("\t", -1);
                try {
                    if (p[0].equals("U") && p.length == 4) {
                        Stat s = st(p[2], p[3]); uni.put(p[1], s); merge(total, s);
                    } else if (p[0].equals("B") && p.length == 5) {
                        Stat s = st(p[3], p[4]); bi.put(p[1] + "\u0001" + p[2], s); merge(get(leftTotal, p[1]), s);
                    } else if (p[0].equals("S") && p.length == 5) {
                        Stat s = st(p[3], p[4]); sceneMap.put(p[1] + "\u0001" + p[2], s); merge(get(sceneTotal, p[1]), s);
                    } else if (p[0].equals("C") && p.length == 5 && recent.size() < MAX_CHOICES) {
                        int kind = Integer.parseInt(p[1]);
                        long at = Long.parseLong(p[4]);
                        double value = Double.parseDouble(p[3]);
                        if (validChoice(p[2], kind) && value >= MIN_BOOST && value <= MAX_BOOST
                                && at > 0 && at <= System.currentTimeMillis()/1000 + 86400) {
                            Preference item = new Preference(p[2], kind, at, 0, value);
                            recent.put(item.key(), item);
                        }
                    } else if (p[0].equals("P") && p.length == 3) {
                        phrases.put(p[1], p[2]);
                    } else if ((p[0].equals("H") || p[0].equals("X")) && p.length == 2) {
                        String text = p[0].equals("H") ? p[1] : unescape(p[1]);
                        history.rows.add(new ReviewHistory.Row(text, "", 0));
                        followsHistory = true;
                    } else if (metadata && p[0].equals("R") && (p.length == 3 || p.length == 4)) {
                        int last = history.rows.size() - 1;
                        String text = history.rows.get(last).text;
                        history.rows.set(last, new ReviewHistory.Row(text, p[2], Long.parseLong(p[1]),
                                last > 0 && p.length == 4 && p[3].equals("1")));
                    } else if (p[0].equals("T") && p.length == 2) {
                        trainedAt = Long.parseLong(p[1]);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        } finally {
            r.close();
        }
        if (history.rows.size() > maxHistory) history.rows.subList(0, history.rows.size() - maxHistory).clear();
        history.refresh(trainedAt > 0 ? trainedAt : System.currentTimeMillis());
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
