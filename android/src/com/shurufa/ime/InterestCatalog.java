package com.shurufa.ime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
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

/** Metadata can be browsed offline. Only authenticated, installed rows enter a selection. */
final class InterestCatalog {
    private static final Pattern ID=Pattern.compile("[a-z][a-z0-9]*(?:-[a-z0-9]+)*");
    private static final Pattern DIGEST=Pattern.compile("[0-9a-f]{64}");
    private static final String INDEX="id\tcategory\ttitle\tintro\ttags\tversion\tcount\tsize\tsha256\texamples";
    private static final String BUNDLES="id\ttitle\tmembers";
    static final int MAX_INDEX=256*1024, MAX_PACKS=512, MAX_BYTES=8*1024*1024, MAX_WORDS=100000;

    static boolean id(String s) { return s.length()<=64 && ID.matcher(s).matches(); }
    static boolean sha(String s) { return DIGEST.matcher(s).matches(); }
    static void require(boolean ok,String message) throws IOException { if (!ok) throw new IOException(message); }

    private static String[] columns(String row,int count) throws IOException {
        String[] values=row.split("\t",-1);
        require(values.length==count,"Dictionary row");
        for (String s:values) require(!s.isEmpty(),"Dictionary field");
        return values;
    }

    private static int number(String s,int max) throws IOException {
        try {
            int n=Integer.parseInt(s);
            if (n>0 && n<=max && s.equals(Integer.toString(n))) return n;
        } catch (NumberFormatException ignored) { }
        throw new IOException("Dictionary number");
    }

    private static String decode(byte[] bytes,int start) throws IOException {
        String text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes,start,bytes.length-start)).toString();
        require((text.isEmpty() || text.endsWith("\n")) && text.indexOf('\r')<0 && text.indexOf('\0')<0,"Dictionary lines");
        return text;
    }

    static final class Item {
        final String id,category,title,intro,tags,sha;
        final int version,count,size;
        final List<WordPack.Term> examples=new ArrayList<>();

        Item(String[] meta) throws IOException {
            id=meta[0]; category=meta[1]; title=meta[2]; intro=meta[3]; tags=meta[4]; sha=meta[8];
            require(id(id) && sha(sha),"Dictionary id or hash");
            version=number(meta[5],Integer.MAX_VALUE);
            count=number(meta[6],WordPack.MAX_TERMS);
            size=number(meta[7],WordPack.MAX_BYTES);
            for (String pair:meta[9].split("\\|",-1)) {
                int colon=pair.indexOf(':');
                require(colon>=2 && colon<=8 && examples.size()<3,"Dictionary example");
                String word=pair.substring(0,colon), reading=pair.substring(colon+1);
                require(WordPack.validReading(word,reading),"Dictionary example reading");
                examples.add(new WordPack.Term(word,reading,1));
            }
            require(examples.size()==Math.min(count,3),"Dictionary examples");
        }
    }

    static final class Directory {
        final Map<String,Item> items=new LinkedHashMap<>();
        final Map<String,String[]> groups=new LinkedHashMap<>();

        Directory(byte[] bytes) throws IOException {
            require(bytes.length<=MAX_INDEX,"Catalog size");
            String[] lines=decode(bytes,0).split("\n",-1);
            require(lines.length>=4 && INDEX.equals(lines[0]),"Catalog header");
            int row=1, total=0, words=0;
            for (;row<lines.length-1 && !BUNDLES.equals(lines[row]);row++) {
                require(lines[row].length()<=2048 && row<=MAX_PACKS,"Catalog limit");
                Item item=new Item(columns(lines[row],10));
                total+=item.size;
                words+=item.count;
                require(items.put(item.id,item)==null && total<=MAX_BYTES && words<=MAX_WORDS,"Dictionary limit or duplicate");
            }
            require(!items.isEmpty() && BUNDLES.equals(lines[row]),"Bundle header");
            for (row++;row<lines.length-1;row++) {
                String[] meta=columns(lines[row],3);
                require(id(meta[0]) && !items.containsKey(meta[0]) && groups.put(meta[0],meta)==null,"Duplicate bundle");
                Set<String> seen=new HashSet<>();
                for (String key:meta[2].split(" ",-1))
                    require(items.containsKey(key) && seen.add(key),"Bundle member");
                require(seen.size()>=2,"Incomplete bundle");
            }
        }
    }

    /** Size and hash cover the ID, the complete PreludeWords1 file and its notes. */
    static final class Content {
        final Item item;
        final List<WordPack.Term> words;
        final Map<String,String> definitions=new HashMap<>();

        Content(Item item,byte[] bytes) throws IOException {
            this.item=item;
            require(bytes.length==item.size && item.sha.equals(WordPack.sha256(bytes)),"Dictionary checksum");
            int end=0;
            while (end<bytes.length && bytes[end]!='\n') end++;
            require(end<=96 && end<bytes.length,"Dictionary header");
            String[] header=columns(new String(bytes,0,end,StandardCharsets.US_ASCII),3);
            require("PreludeInterest1".equals(header[0]) && item.id.equals(header[1]),"Dictionary identity");
            int cut=end+1+number(header[2],WordPack.MAX_BYTES);
            require(cut<=bytes.length,"Truncated dictionary");
            WordPack.Rows data=WordPack.parseRows(Arrays.copyOfRange(bytes,end+1,cut));
            words=data.terms;
            require(data.version==item.version && words.size()==item.count,"Dictionary index mismatch");
            for (int i=0;i<item.examples.size();i++) {
                WordPack.Term a=item.examples.get(i), b=words.get(i);
                require(a.word.equals(b.word) && a.reading.equals(b.reading),"Dictionary examples mismatch");
            }
            if (cut==bytes.length) return;
            Set<String> terms=new HashSet<>();
            for (WordPack.Term term:words) terms.add(term.word);
            String[] lines=decode(bytes,cut).split("\n",-1);
            for (int i=0;i<lines.length-1;i++) {
                String[] note=columns(lines[i],2);
                require(terms.remove(note[0]) && note[1].length()<=512,"Glossary entry");
                definitions.put(note[0],note[1]);
            }
        }
    }

    static final class Pack {
        final String id,category,title,intro,keywords,topic,titleKey;
        final List<WordPack.Term> words;
        final BitSet coverage=new BitSet();
        final Map<String,String> definitions;
        final Item offer;
        final Content local;
        final int count,size;
        final boolean damaged;

        Pack(Item offer,Content local,boolean damaged) {
            this.offer=offer;
            this.local=local;
            this.damaged=damaged;
            Item item=offer!=null ? offer : local.item;
            id=item.id; category=item.category; title=item.title; intro=item.intro;
            size=offer!=null ? offer.size : local.item.size;
            count=local==null ? item.count : local.item.count;
            words=local==null ? item.examples : local.words;
            definitions=local==null ? Collections.<String,String>emptyMap() : local.definitions;
            titleKey=normalize(title);
            StringBuilder keys=new StringBuilder(titleKey).append(' ').append(normalize(category))
                    .append(' ').append(normalize(id)).append(' ').append(normalize(intro));
            String[] tags=item.tags.split(" ",-1);
            for (String tag:tags) keys.append(' ').append(normalize(tag));
            int dot=title.indexOf(" · ");
            String subject=dot<0 ? title : title.substring(0,dot);
            topic=subject.length()>5 && tags[0].length()<subject.length() ? tags[0] : subject;
            keywords=keys.toString();
        }

        boolean downloaded() { return local!=null || damaged; }
        boolean update() { return offer!=null && (damaged || local!=null && offer.version>local.item.version); }
    }

    static final class Group {
        final String id,title;
        final List<Pack> members=new ArrayList<>();
        final BitSet coverage=new BitSet();
        Group(String id,String title) { this.id=id; this.title=title; }
        int missing;
        void add(Pack p) {
            members.add(p);
            if (p.local==null) missing+=p.count;
            else coverage.or(p.coverage);
        }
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

    final Map<String,Content> installed;
    final Set<String> attention=new java.util.LinkedHashSet<>();

    InterestCatalog(Directory index,Map<String,Content> installed,Set<String> broken) {
        this.installed=installed;
        for (Item item:index.items.values()) {
            Pack pack=new Pack(item,installed.get(item.id),broken.contains(item.id));
            packs.put(item.id,pack);
            if (pack.update()) attention.add(item.id);
        }
        // A withdrawn listing is different from a signed recall. Keep locally
        // installed, unlisted entries accessible for offline use and deletion.
        for (Content body:installed.values()) if (!packs.containsKey(body.item.id))
            packs.put(body.item.id,new Pack(null,body,false));

        // Number identical spellings once, so toggling a group never scans 26,000 terms on the UI thread.
        Map<String,Integer> indices=new HashMap<>();
        List<String> readings=new ArrayList<>();
        Set<String> ambiguous=new HashSet<>();
        for (Pack p:packs.values()) {
            if (p.local!=null) for (WordPack.Term t:p.words) {
                Integer bit=indices.get(t.word);
                if (bit==null) {
                    bit=indices.size();
                    indices.put(t.word,bit);
                    readings.add(t.reading);
                } else if (!readings.get(bit).equals(t.reading)) ambiguous.add(t.word);
                p.coverage.set(bit);
            }
            Group category=categories.get(p.category);
            if (category==null) {
                category=new Group(p.category,p.category);
                categories.put(p.category,category);
            }
            category.add(p);
        }
        // Only retain words that actually have more than one reading in this edition.
        if (!ambiguous.isEmpty()) for (Pack p:packs.values()) {
            if (p.local!=null) for (WordPack.Term t:p.words) if (ambiguous.contains(t.word)) variants.put(t,p);
        }
        for (String[] meta:index.groups.values()) {
            Group group=new Group(meta[0],meta[1]);
            for (String id:meta[2].split(" ")) group.add(packs.get(id));
            bundles.put(group.id,group);
        }
    }

    int missing(Set<String> ids) {
        int n=0;
        for (String id:ids) if (!installed.containsKey(id)) n++;
        return n;
    }

    int bytes(Set<String> ids,boolean updates) {
        int total=0;
        for (String id:ids) {
            Pack p=packs.get(id);
            if (p!=null && (updates ? p.update() : p.local==null)) total+=p.size;
        }
        return total;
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

    Selection selection(Set<String> ids) { return selection(installed,ids); }

    static Selection selection(Map<String,Content> installed,Set<String> ids) {
        if (ids.isEmpty()) return Selection.NONE;
        // Same ordering and conflict rule as training/words/domains/domain.py, independent of tap order.
        Map<String,WordPack.Term> best=new LinkedHashMap<>();
        StringBuilder digests=new StringBuilder();
        int count=0;
        for (Content p:installed.values()) if (ids.contains(p.item.id)) {
            count++;
            digests.append(p.item.sha);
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
