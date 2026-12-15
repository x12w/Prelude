package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** 五笔 86 码表（rime-wubi，LGPL-3.0）：按编码排序，同码按权重降序；支持前缀补全。 */
public final class WubiTable {
    private String[] codes, texts;
    private long[] weights;

    public static final class Item {
        public final String text, rest; public final boolean exact;
        Item(String t, String r, boolean e) { text = t; rest = r; exact = e; }
    }

    public void load(InputStream in) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"), 1 << 16);
        final ArrayList<String[]> rows = new ArrayList<>(140000);
        String line;
        while ((line = r.readLine()) != null) {
            String[] p = line.split("\t");
            if (p.length >= 3) rows.add(p);
        }
        Integer[] idx = new Integer[rows.size()];
        final long[] w = new long[rows.size()];
        for (int i = 0; i < idx.length; i++) { idx[i] = i; w[i] = Long.parseLong(rows.get(i)[2]); }
        Arrays.sort(idx, new Comparator<Integer>() {
            public int compare(Integer a, Integer b) {
                int c = rows.get(a)[1].compareTo(rows.get(b)[1]);
                return c != 0 ? c : Long.compare(w[b], w[a]);
            }
        });
        int n = idx.length;
        codes = new String[n]; texts = new String[n]; weights = new long[n];
        for (int i = 0; i < n; i++) {
            String[] p = rows.get(idx[i]);
            codes[i] = p[1].intern(); texts[i] = p[0]; weights[i] = w[idx[i]];
        }
    }

    public boolean ready() { return codes != null; }

    private int lowerBound(String key) {
        int lo = 0, hi = codes.length;
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (codes[m].compareTo(key) < 0) lo = m + 1; else hi = m;
        }
        return lo;
    }

    /**
     * 五笔编码与拼音没有对应的键序。只在已有编码后用同一张 86 码表
     * 估计下一个字母，按平方根平滑权重。空码、四码均不调整。
     */
    float[] nextLetterPrior(String prefix) {
        if (!ready() || prefix.isEmpty() || prefix.length()>=4) return null;
        int at=prefix.length();
        float[] p=new float[26];
        double total=0;
        for (int i=lowerBound(prefix);i<codes.length && codes[i].startsWith(prefix);i++) {
            if (codes[i].length()<=at) continue;
            int letter=codes[i].charAt(at)-'a';
            if (letter<0 || letter>=26) continue;
            double value=Math.sqrt(Math.max(1,weights[i]));
            p[letter]+=value;
            total+=value;
        }
        if (total<=0) return null;
        for (int i=0;i<26;i++) p[i]=(float)(.88*p[i]/total+.12/26);
        return p;
    }

    /** 精确匹配数 */
    public int exactCount(String code) {
        int i = lowerBound(code), n = 0;
        while (i < codes.length && codes[i].equals(code)) { i++; n++; }
        return n;
    }

    /** 候选：先精确匹配（按权重），再按权重取前缀补全（附剩余编码提示） */
    public List<Item> lookup(String code, int limit) {
        ArrayList<Item> out = new ArrayList<>();
        if (code.isEmpty() || !ready()) return out;
        int i = lowerBound(code);
        while (i < codes.length && codes[i].equals(code) && out.size() < limit) { out.add(new Item(texts[i], "", true)); i++; }
        // 补全：取权重最高的若干条（扫描上限防止一码时过慢）
        final ArrayList<Integer> comp = new ArrayList<>();
        int scanned = 0;
        for (int j = i; j < codes.length && codes[j].startsWith(code) && scanned < 20000; j++, scanned++) comp.add(j);
        java.util.Collections.sort(comp, new Comparator<Integer>() {
            public int compare(Integer a, Integer b) { return Long.compare(weights[b], weights[a]); }
        });
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (Item it : out) seen.add(it.text);
        for (int j : comp) {
            if (out.size() >= limit) break;
            if (!seen.add(texts[j])) continue;
            out.add(new Item(texts[j], codes[j].substring(code.length()), false));
        }
        return out;
    }

    // A boundary (space, punctuation or a layout switch) may arrive before
    // the table has opened. Resolve the buffered strokes in the same order as
    // live keys, committing the leading choice at the fourth or invalid code.
    String resolveBuffered(String raw) {
        StringBuilder text=new StringBuilder();
        for (int start=0;start<raw.length();) {
            int end=start;
            while (end<raw.length() && end<start+4 && hasPrefix(raw.substring(start,end+1))) end++;
            if (end==start) { text.append(raw.charAt(start++)); continue; }
            String part=raw.substring(start,end);
            List<Item> result=lookup(part,1);
            text.append(result.isEmpty() ? part : result.get(0).text);
            start=end;
        }
        return text.toString();
    }

    public boolean hasPrefix(String code) {
        int i = lowerBound(code);
        return i < codes.length && codes[i].startsWith(code);
    }
}
