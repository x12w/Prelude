package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The keyboard opens selected files only. The picker alone loads examples, definitions and groups. */
final class InterestCatalog {
    interface Assets { InputStream open(String file) throws IOException; }
    private static final Pattern ID=Pattern.compile("[a-z][a-z0-9]*(?:-[a-z0-9]+)*");
    private static final String INDEX="id\tcategory\ttitle\tintro\ttags\tversion\tcount\tsha256";

    static final class Pack {
        final String id,category,title,intro,digest,keywords,topic,titleKey;
        final List<WordPack.Term> words;
        final BitSet coverage=new BitSet();
        final Map<String,String> definitions=new HashMap<>();

        Pack(String[] meta,WordPack.Rows data) throws IOException {
            id=meta[0]; category=meta[1]; title=meta[2]; intro=meta[3]; digest=data.digest;
            words=data.terms;
            titleKey=normalize(title);
            StringBuilder keys=new StringBuilder(titleKey).append(' ').append(normalize(category))
                    .append(' ').append(normalize(id)).append(' ').append(normalize(intro));
            String[] tags=meta[4].split(" ");
            for (String tag:tags) keys.append(' ').append(normalize(tag));
            int dot=title.indexOf(" · ");
            String subject=dot<0 ? title : title.substring(0,dot);
            topic=subject.length()>5 && tags[0].length()<subject.length() ? tags[0] : subject;
            keywords=keys.toString();
            if (!Integer.toString(data.version).equals(meta[5]) || !Integer.toString(words.size()).equals(meta[6])
                    || !digest.equals(meta[7])) throw new IOException("Dictionary index mismatch");
        }
    }

    static final class Group {
        final String id,title;
        final List<Pack> members=new ArrayList<>();
        final BitSet coverage=new BitSet();
        Group(String id,String title) { this.id=id; this.title=title; }
        void add(Pack p) { members.add(p); coverage.or(p.coverage); }
        int selected(Set<String> ids) {
            int n=0;
            for (Pack p:members) if (ids.contains(p.id)) n++;
            return n;
        }
        void select(Set<String> ids,boolean enabled) {
            for (Pack p:members) {
                if (enabled) ids.add(p.id);
                else ids.remove(p.id);
            }
        }
    }

    /** Keep no references to the picker's search or preview data in the IME. */
    static final class Selection {
        static final Selection NONE=new Selection(Collections.<WordPack.Term>emptyList(),"",0);
        final List<WordPack.Term> words;
        final String digest;
        final int packCount;
        private Selection(List<WordPack.Term> words,String digest,int packCount) {
            this.words=Collections.unmodifiableList(words);
            this.digest=digest;
            this.packCount=packCount;
        }
        WordPack merge(WordPack local,WordPack official) {
            return WordPack.merge(local,official,words,digest);
        }
    }

    final Map<String,Pack> packs=new LinkedHashMap<>();
    final Map<String,Group> categories=new LinkedHashMap<>();
    final Map<String,Group> bundles=new LinkedHashMap<>();
    private final Map<WordPack.Term,Pack> variants=new LinkedHashMap<>();

    private static BufferedReader reader(Assets files,String name,String header) throws IOException {
        BufferedReader in=new BufferedReader(new InputStreamReader(files.open("interests/"+name),
                StandardCharsets.UTF_8.newDecoder()));
        try {
            if (!header.equals(in.readLine())) throw new IOException("Dictionary header");
            return in;
        } catch (IOException e) { in.close(); throw e; }
    }

    private static String[] columns(String row,int count) throws IOException {
        String[] values=row.split("\t",-1);
        if (values.length!=count) throw new IOException("Dictionary row");
        for (String s:values) if (s.isEmpty()) throw new IOException("Dictionary field");
        return values;
    }

    private void readPacks(Assets files,Set<String> filter) throws IOException {
        Set<String> seen=new HashSet<>();
        try (BufferedReader in=reader(files,"catalog.tsv",INDEX)) {
            for (String line;(line=in.readLine())!=null;) {
                String[] meta=columns(line,8);
                String id=meta[0];
                if (!ID.matcher(id).matches() || !seen.add(id)) throw new IOException("Dictionary id");
                if (filter!=null && !filter.contains(id)) continue;
                // File names always originate from the validated packaged index, never preferences.
                try (InputStream data=files.open("interests/packs/"+id+".tsv")) {
                    packs.put(id,new Pack(meta,WordPack.parseRows(WordPack.readBytes(data))));
                }
            }
        }
        if (seen.isEmpty()) throw new IOException("Empty dictionary index");
    }

    static Selection loadSelected(Assets files,Set<String> ids) throws IOException {
        if (ids.isEmpty()) return Selection.NONE;
        InterestCatalog catalog=new InterestCatalog();
        catalog.readPacks(files,ids);
        return catalog.selection(ids);
    }

    static InterestCatalog browse(Assets files) throws IOException {
        InterestCatalog catalog=new InterestCatalog();
        catalog.readPacks(files,null);
        // Number identical spellings once, so toggling a group never scans 26,000 terms on the UI thread.
        Map<String,Integer> indices=new HashMap<>();
        List<String> readings=new ArrayList<>();
        Set<String> ambiguous=new HashSet<>();
        for (Pack p:catalog.packs.values()) {
            for (WordPack.Term t:p.words) {
                Integer bit=indices.get(t.word);
                if (bit==null) {
                    bit=indices.size();
                    indices.put(t.word,bit);
                    readings.add(t.reading);
                } else if (!readings.get(bit).equals(t.reading)) ambiguous.add(t.word);
                p.coverage.set(bit);
            }
            Group category=catalog.categories.get(p.category);
            if (category==null) {
                category=new Group(p.category,p.category);
                catalog.categories.put(p.category,category);
            }
            category.add(p);
        }
        // Only retain words that actually have more than one reading in this edition.
        if (!ambiguous.isEmpty()) for (Pack p:catalog.packs.values()) {
            for (WordPack.Term t:p.words) if (ambiguous.contains(t.word)) catalog.variants.put(t,p);
        }
        try (BufferedReader in=reader(files,"bundles.tsv","id\ttitle\tmembers")) {
            for (String line;(line=in.readLine())!=null;) {
                String[] meta=columns(line,3);
                Group group=new Group(meta[0],meta[1]);
                if (!ID.matcher(group.id).matches() || catalog.packs.containsKey(group.id)
                        || catalog.bundles.put(group.id,group)!=null) throw new IOException("Duplicate bundle");
                for (String id:meta[2].split(" ",-1)) {
                    Pack p=catalog.packs.get(id);
                    if (p==null || group.members.contains(p)) throw new IOException("Bundle member");
                    group.add(p);
                }
                if (group.members.size()<2) throw new IOException("Incomplete bundle");
            }
        }
        try (BufferedReader in=reader(files,"glossary.tsv","id\tword\tnote")) {
            for (String line;(line=in.readLine())!=null;) {
                String[] entry=columns(line,3);
                Pack p=catalog.packs.get(entry[0]);
                Integer bit=indices.get(entry[1]);
                if (p==null || bit==null || !p.coverage.get(bit) || p.definitions.put(entry[1],entry[2])!=null)
                    throw new IOException("Glossary entry");
            }
        }
        return catalog;
    }

    int count(Set<String> ids) {
        BitSet union=new BitSet();
        for (String id:ids) {
            Pack p=packs.get(id);
            if (p!=null) union.or(p.coverage);
        }
        return union.cardinality();
    }

    private static WordPack.Term prefer(WordPack.Term old,WordPack.Term next) {
        return old==null || old.weight<next.weight ? next : old;
    }

    /** Explain conflicts only when the user has selected both readings. */
    Map<WordPack.Term,Pack> conflicts(Set<String> ids) {
        Map<String,WordPack.Term> best=new LinkedHashMap<>();
        Set<String> different=new HashSet<>();
        for (Map.Entry<WordPack.Term,Pack> e:variants.entrySet()) if (ids.contains(e.getValue().id)) {
            WordPack.Term t=e.getKey(),old=best.get(t.word);
            if (old!=null && !old.reading.equals(t.reading)) different.add(t.word);
            best.put(t.word,prefer(old,t));
        }
        Map<WordPack.Term,Pack> result=new LinkedHashMap<>();
        for (WordPack.Term t:best.values()) if (different.contains(t.word)) result.put(t,variants.get(t));
        return result;
    }

    Selection selection(Set<String> ids) {
        if (ids.isEmpty()) return Selection.NONE;
        // Same ordering and conflict rule as training/words/domains/domain.py, independent of tap order.
        Map<String,WordPack.Term> best=new LinkedHashMap<>();
        StringBuilder digests=new StringBuilder();
        int count=0;
        for (Pack p:packs.values()) if (ids.contains(p.id)) {
            count++;
            digests.append(p.digest);
            for (WordPack.Term t:p.words) best.put(t.word,prefer(best.get(t.word),t));
        }
        return best.isEmpty() ? Selection.NONE : new Selection(new ArrayList<>(best.values()),
                WordPack.sha256(digests.toString().getBytes(StandardCharsets.UTF_8)),count);
    }

    static String normalize(String text) {
        // Strip tone marks after decomposing syllables, keeping ü (including ǚ) distinct from u.
        String lower=Normalizer.normalize(text,Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        StringBuilder out=new StringBuilder();
        for (int i=0;i<lower.length();i++) {
            char c=lower.charAt(i);
            if (Character.isLetterOrDigit(c)) out.append(c);
            else if (c=='\u0308' && i>0 && lower.charAt(i-1)=='u') out.setCharAt(out.length()-1,'v');
        }
        return out.toString();
    }

}
