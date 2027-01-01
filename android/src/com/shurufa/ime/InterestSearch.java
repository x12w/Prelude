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
    private final Map<InterestCatalog.Pack,String> literals=new LinkedHashMap<>();
    private final Map<InterestCatalog.Pack,Integer> scores=new LinkedHashMap<>();
    private final Map<String,String> regions=new LinkedHashMap<>();
    private String raw,key,folded,alternate;
    private static String nativeKey(String word) {
        return InterestCatalog.normalize(word,false);
    }

    void label(String scope,String name) { regions.put(scope,nativeKey(name)); }
    private boolean nine;

    InterestSearch(Map<String,String> labels) {
        for (Map.Entry<String,String> e:labels.entrySet()) categoryKeys.put(e.getKey(),nativeKey(e.getValue()));
    }

    void query(String text) {
        text=text.trim();
        if (!text.equals(raw)) {
            raw=text;
            key=InterestCatalog.normalize(text);
            folded=nativeKey(text);
            nine=key.matches("[2-9]{2,}");
            // Query both spellings. Do not collapse a genuine nu + er or lu + e boundary.
            alternate=key.replace("nue","nve").replace("lue","lve");
            examples.clear();
            literals.clear();
            scores.clear();
        }
    }

    boolean active() { return !raw.isEmpty(); }

    boolean matches(WordPack.Term term) { return matches(term,"zh"); }
    boolean matches(WordPack.Term term,String code) {
        return !active() || (!key.isEmpty() && rank(term,code)>0);
    }

    // Compare to the engine's nine-key encoding without creating a new string for every word.
    private boolean starts(String spelling) {
        if (!nine) return spelling.startsWith(key);
        if (key.length()>spelling.length()) return false;
        for (int i=0;i<key.length();i++) if (KeyGeometry.t9Digit(spelling.charAt(i))!=key.charAt(i)) return false;
        return true;
    }

    private int rank(WordPack.Term t,String code) {
        if (!"zh".equals(code)) {
            String word=nativeKey(t.word);
            if (word.equals(folded)) return 5;
            if (word.contains(folded)) return 3;
            if (code.equals("ja") || code.equals("ko")) {
                if (nativeKey(t.reading).contains(folded)) return 3;
                if (nativeKey(ScriptInput.fold(code,t.reading)).startsWith(folded)) return 2;
                if (code.equals("ko") && ScriptInput.initials(t.word).startsWith(raw)) return 2;
            } else if (word.indexOf('ß')>=0 || word.indexOf('œ')>=0 || word.indexOf('æ')>=0) {
                if (ScriptInput.fold(code,word).contains(folded)) return 2;
            }
            return 0;
        }
        if (t.word.equals(key)) return 5;
        if (starts(t.full) || !key.equals(alternate) && t.full.startsWith(alternate)) return t.full.length()==key.length() ? 5 : 2;
        if (t.word.contains(key)) return 2;
        if (starts(t.initials)) return t.initials.length()==key.length() ? 3 : 1;
        return 0;
    }

    String shortcut(InterestCatalog.Pack p) { return literals.get(p); }

    boolean matches(InterestCatalog.Shortcut t) {
        return !active() || !folded.isEmpty() && t.key.contains(folded);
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
            int value=rank(t,p.code);
            if (value>best) { example=t; best=value; }
            if (best==5) break;
        }
        if (best<5 && !folded.isEmpty()) for (InterestCatalog.Shortcut t:p.shortcuts) {
            int value=t.key.equals(folded) ? 5 : t.key.contains(folded) ? 3 : 0;
            if (value>best) {
                literals.put(p,t.text);
                example=null;
                best=value;
            }
            if (best==5) break;
        }
        String title=p.titleKey;
        String query="zh".equals(p.code) ? key : folded;
        String category=categoryKeys.get(p.category),region=regions.get(p.locale);
        int n;
        if (title.equals(query)) n=6;
        else if (title.contains(query) || best==5) n=5;
        else if (p.keywords.contains(query) || (category!=null && category.contains(folded))
                || region!=null && region.contains(folded)) n=4;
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
