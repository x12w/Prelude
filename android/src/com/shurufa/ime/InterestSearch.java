package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Search the catalog once, even when several combinations share the same dictionary. */
final class InterestSearch {
    private final Map<String,String> categoryKeys=new LinkedHashMap<>();
    private final Map<InterestCatalog.Pack,WordPack.Term> examples=new LinkedHashMap<>();
    private final Map<InterestCatalog.Pack,Integer> scores=new LinkedHashMap<>();
    private String raw,key;
    private boolean nine;

    InterestSearch(Map<String,String> labels) {
        for (Map.Entry<String,String> e:labels.entrySet()) categoryKeys.put(e.getKey(),InterestCatalog.normalize(e.getValue()));
    }

    void query(String text) {
        text=text.trim();
        if (!text.equals(raw)) {
            raw=text;
            key=InterestCatalog.normalize(text);
            nine=key.matches("[2-9]{2,}");
            examples.clear();
            scores.clear();
        }
    }

    boolean active() { return !raw.isEmpty(); }

    boolean matches(WordPack.Term term) {
        return !active() || (!key.isEmpty() && rank(term)>0);
    }

    // Compare to the engine's nine-key encoding without creating a new string for every word.
    private boolean starts(String spelling) {
        if (!nine) return spelling.startsWith(key);
        if (key.length()>spelling.length()) return false;
        for (int i=0;i<key.length();i++) if (Engine.t9Digit(spelling.charAt(i))!=key.charAt(i)) return false;
        return true;
    }

    private int rank(WordPack.Term t) {
        if (t.word.equals(key)) return 5;
        if (starts(t.full)) return t.full.length()==key.length() ? 5 : 2;
        if (t.word.contains(key)) return 2;
        if (starts(t.initials)) return t.initials.length()==key.length() ? 3 : 1;
        return 0;
    }

    WordPack.Term example(InterestCatalog.Pack p) { return examples.get(p); }

    private int score(InterestCatalog.Pack p) {
        if (!active()) return 1;
        if (key.isEmpty()) return 0;
        Integer prior=scores.get(p);
        if (prior!=null) return prior;
        WordPack.Term example=null;
        int best=0;
        for (WordPack.Term t:p.words) {
            int value=rank(t);
            if (value>best) { example=t; best=value; }
            if (best==5) break;
        }
        String title=p.titleKey;
        String category=categoryKeys.get(p.category);
        int n;
        if (title.equals(key)) n=6;
        else if (title.contains(key) || best==5) n=5;
        else if (p.keywords.contains(key) || (category!=null && category.contains(key))) n=4;
        else n=best;
        scores.put(p,n);
        if (example!=null) examples.put(p,example);
        return n;
    }

    List<InterestCatalog.Pack> packs(Iterable<InterestCatalog.Pack> source,Set<String> only) {
        List<InterestCatalog.Pack> results=new ArrayList<>();
        for (InterestCatalog.Pack p:source) if ((only==null || only.contains(p.id)) && score(p)>0) results.add(p);
        if (active()) Collections.sort(results,new Comparator<InterestCatalog.Pack>() {
            public int compare(InterestCatalog.Pack a,InterestCatalog.Pack b) {
                return Integer.compare(score(b),score(a));
            }
        });
        return results;
    }

    List<InterestCatalog.Group> groups(Iterable<InterestCatalog.Group> source) {
        List<InterestCatalog.Group> results=new ArrayList<>();
        Map<InterestCatalog.Group,Integer> ranks=new LinkedHashMap<>();
        for (InterestCatalog.Group group:source) {
            if (!active()) { results.add(group); continue; }
            if (key.isEmpty()) continue;
            int rank=InterestCatalog.normalize(group.title).contains(key) ? 7 : 0;
            for (InterestCatalog.Pack p:group.members) rank=Math.max(rank,score(p));
            if (rank>0) { results.add(group); ranks.put(group,rank); }
        }
        if (active()) Collections.sort(results,new Comparator<InterestCatalog.Group>() {
            public int compare(InterestCatalog.Group a,InterestCatalog.Group b) {
                return Integer.compare(ranks.get(b),ranks.get(a));
            }
        });
        return results;
    }
}
