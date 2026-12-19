package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Immutable, opt-in vocabulary. Language network row IDs and base frequencies never change. */
final class InterestLexicon {
    static final InterestLexicon EMPTY=new InterestLexicon(new Builder(""));
    final String language;
    private final Entry[] entries,initials;
    private final Map<String,List<Entry>> followers;
    private final Map<String,Entry> byWord;

    static final class Entry {
        final String word,reading,key,onset;
        final int tier;
        Entry(String code,String word,String reading,int tier) {
            this.word=word; this.reading=reading; this.tier=tier;
            key=ScriptInput.fold(code,reading);
            onset="ko".equals(code) ? ScriptInput.initials(word) : "";
        }
        String key(boolean initial) { return initial ? onset : key; }
    }

    static final class Builder {
        private final String language;
        private final Map<String,Entry> inventory=new LinkedHashMap<>();
        private final Map<String,Map<String,Integer>> links=new LinkedHashMap<>();
        Builder(String language) { this.language=language; }

        void add(String word,String reading,int tier) {
            // The folded form is only a lookup key. Keep accents, and preserve
            // different Japanese readings of the same spelling.
            String id="en".equals(language) ? word : lower(word)+("ja".equals(language) ? "\t"+reading : "");
            Entry old=inventory.get(id);
            if (old==null || tier>old.tier) inventory.put(id,new Entry(language,word,reading,tier));
        }

        void link(String left,String right,int weight) {
            String head=lower(left);
            Map<String,Integer> next=links.get(head);
            if (next==null) links.put(head,next=new LinkedHashMap<String,Integer>());
            Integer old=next.get(right);
            if (old==null || weight>old) next.put(right,weight);
        }

        InterestLexicon build() { return inventory.isEmpty() ? EMPTY : new InterestLexicon(this); }
    }

    private static String lower(String s) { return s.toLowerCase(Locale.ROOT); }

    private InterestLexicon(Builder b) {
        language=b.language;
        entries=b.inventory.values().toArray(new Entry[0]);
        byWord=new HashMap<>();
        for (Entry e:entries) {
            String word=lower(e.word);
            Entry old=byWord.get(word);
            if (old==null || e.tier>old.tier) byWord.put(word,e);
        }
        Arrays.sort(entries,new Comparator<Entry>() {
            public int compare(Entry a,Entry b) { return a.key.compareTo(b.key); }
        });
        initials="ko".equals(language) ? entries.clone() : null;
        if (initials!=null) Arrays.sort(initials,new Comparator<Entry>() {
            public int compare(Entry a,Entry b) { return a.onset.compareTo(b.onset); }
        });
        followers=new HashMap<>();
        for (Map.Entry<String,Map<String,Integer>> pair:b.links.entrySet()) {
            List<Entry> items=new ArrayList<>();
            for (Map.Entry<String,Integer> row:pair.getValue().entrySet()) {
                String name=row.getKey();
                Entry match=byWord.get(lower(name));
                // Some Japanese constituents are defined only in the base pack.
                // They can be suggested after the exact left word, never by guessing a reading.
                items.add(new Entry(language,match==null || "en".equals(language) ? name : match.word,
                        match==null ? "" : match.reading,row.getValue()));
            }
            Collections.sort(items,new Comparator<Entry>() {
                public int compare(Entry a,Entry b) { return Integer.compare(b.tier,a.tier); }
            });
            followers.put(pair.getKey(),Collections.unmodifiableList(items));
        }
    }

    int size() { return entries.length; }
    boolean contains(String word) { return byWord.containsKey(lower(word)); }

    List<Entry> after(String left) {
        if (left==null || left.isEmpty() || followers.isEmpty()) return Collections.emptyList();
        List<Entry> result=followers.get(lower(left));
        return result==null ? Collections.emptyList() : result;
    }

    static final class Hit {
        final Entry entry;
        final boolean exact,related;
        final int score;
        Hit(Entry e,boolean exact,boolean related,int score) {
            entry=e; this.exact=exact; this.related=related; this.score=score;
        }
    }

    /** Binary-search the active language only. Keep a small, stable shortlist
     * even if every regional pack in a language is enabled. */
    List<Hit> lookup(String prefix,String left,boolean complete) {
        if (entries.length==0 || prefix.isEmpty()) return Collections.emptyList();
        boolean consonants=initials!=null && prefix.length()>=2 && ScriptInput.initialsOnly(prefix);
        List<Hit> hits=new ArrayList<>(4);
        List<Entry> next=after(left);
        find(entries,false,prefix,complete,next,hits);
        if (consonants) find(initials,true,prefix,complete,next,hits);
        return hits;
    }

    private static void find(Entry[] source,boolean onset,String prefix,boolean complete,
                             List<Entry> next,List<Hit> hits) {
        int lo=0,hi=source.length;
        while (lo<hi) {
            int mid=(lo+hi)>>>1;
            if (source[mid].key(onset).compareTo(prefix)<0) lo=mid+1;
            else hi=mid;
        }
        for (int i=lo;i<source.length;i++) {
            Entry e=source[i];
            String key=e.key(onset);
            if (!key.startsWith(prefix)) break;
            boolean full=key.length()==prefix.length();
            if (!full && (!complete || prefix.length()<2)) break;
            boolean related=false;
            for (Entry value:next) if (e.word.equals(value.word)) { related=true; break; }
            int score=(full ? 100 : 0)+(related ? 42 : 0)+6*e.tier-(key.length()-prefix.length())-(onset ? 3 : 0);
            if (hits.size()==4 && hits.get(3).score>=score) continue;
            int at=0;
            while (at<hits.size() && hits.get(at).score>=score) at++;
            hits.add(at,new Hit(e,full && !onset,related,score));
            if (hits.size()>4) hits.remove(4);
        }
    }
}
