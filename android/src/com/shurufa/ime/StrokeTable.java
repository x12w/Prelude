package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/** Stroke order of about 21,000 characters, most frequent first. A query is one scan of that list. */
final class StrokeTable {
    static final int LIMIT=60;
    static final String KEYS="hspnz*", FACES="一丨丿丶乛＊";
    /** Shown on the left rail. The second half gives the strokes that one tap enters. */
    private static final String[] PARTS=("亻ps 氵nnh 扌hsh 口szh 讠nz 木hspn 艹hss 女zph 日szhh 月pzhh 忄nns 纟zzh 钅phhhz 土hsh 火nppn 王hhsh "
            +"宀nnz 竹phnphn 广nhp 尸zhp 禾phspn 米nphspn 石hpszh 目szhhh 田szhsh 足szhshsh 门nsz 阝zs 彳pps 犭pzp 疒nhpnh 衤nzspn 礻nzsn 饣pzz 鱼pzszhshh 虫szhshn").split(" ");
    private final String[] chars, orders, variants;

    static final class Item {
        final String text, rest;
        Item(String text,String rest) { this.text=text; this.rest=rest; }
    }

    static List<String> parts() {
        List<String> names=new ArrayList<>();
        for (String part:PARTS) names.add(part.substring(0,1));
        return names;
    }

    static String part(String name) {
        for (String part:PARTS) if (part.substring(0,1).equals(name)) return part.substring(1);
        return "";
    }

    static StrokeTable load(InputStream in) throws IOException {
        BufferedReader reader=new BufferedReader(new InputStreamReader(in,"UTF-8"),1<<16);
        ArrayList<String> chars=new ArrayList<>(21000), orders=new ArrayList<>(21000), variants=new ArrayList<>(21000);
        for (String line;(line=reader.readLine())!=null;) {
            int comma=line.indexOf(',');
            if (line.length()<3 || line.charAt(1)!='\t') throw new IOException("strokes");
            chars.add(line.substring(0,1));
            orders.add(line.substring(2,comma<0 ? line.length() : comma));
            variants.add(comma<0 ? null : line.substring(comma+1));
        }
        if (chars.isEmpty()) throw new IOException("strokes");
        return new StrokeTable(chars,orders,variants);
    }

    private StrokeTable(List<String> chars,List<String> orders,List<String> variants) {
        this.chars=chars.toArray(new String[0]);
        this.orders=orders.toArray(new String[0]);
        this.variants=variants.toArray(new String[0]);
    }

    static String faces(String keys) {
        StringBuilder out=new StringBuilder(keys.length());
        for (int i=0;i<keys.length();i++) {
            int k=KEYS.indexOf(keys.charAt(i));
            out.append(k<0 ? keys.charAt(i) : FACES.charAt(k));
        }
        return out.toString();
    }

    private static boolean starts(String order,String keys) {
        if (order==null || order.length()<keys.length()) return false;
        for (int i=0;i<keys.length();i++)
            if (keys.charAt(i)!='*' && keys.charAt(i)!=order.charAt(i)) return false;
        return true;
    }

    /** Complete characters first, then the most frequent ones that go on, with the strokes still missing. */
    List<Item> lookup(String keys,int limit) {
        List<Item> exact=new ArrayList<>(), more=new ArrayList<>();
        if (keys.isEmpty()) return exact;
        for (int i=0;i<chars.length;i++) {
            String order=starts(orders[i],keys) ? orders[i] : starts(variants[i],keys) ? variants[i] : null;
            if (order==null) continue;
            if (order.length()==keys.length()) {
                if (exact.size()<limit) exact.add(new Item(chars[i],""));
            } else if (more.size()<limit) more.add(new Item(chars[i],faces(order.substring(keys.length()))));
        }
        // A rare complete character must not hide what the user is most likely still writing.
        List<Item> out=new ArrayList<>(limit);
        int lead=Math.min(exact.size(),3);
        out.addAll(exact.subList(0,lead));
        out.addAll(more);
        out.addAll(Math.min(out.size(),lead+9),exact.subList(lead,exact.size()));
        return out.size()>limit ? new ArrayList<>(out.subList(0,limit)) : out;
    }
}
