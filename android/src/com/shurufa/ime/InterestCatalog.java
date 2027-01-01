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
    private static final String LOCALES=INDEX+"\tlocale\tzhTitle";
    private static final Pattern SCOPE=Pattern.compile("(?:zh(?:-Hans)?|en|ja|ko|es|fr|de|pt|ru)(?:-[A-Z]{2}|-419)?");
    private static final Pattern LATIN=Pattern.compile("[\\p{IsLatin}]+(?:['’\\-][\\p{IsLatin}]+)*");
    private static final Pattern JAPANESE=Pattern.compile("[ぁ-ゖァ-ヶー一-龯々A-Z0-9・]+");
    private static final Pattern READING=Pattern.compile("[ぁ-ゖー]+");
    private static final Pattern HANGUL=Pattern.compile("[가-힣]+");
    private static final Pattern RUSSIAN=Pattern.compile("[А-Яа-яёЁ]+(?:-[А-Яа-яёЁ]+)*");
    private static final String BUNDLES="id\ttitle\tmembers";
    static final int MAX_INDEX=256*1024, MAX_LOCALES=512*1024, MAX_PACKS=1024, MAX_BYTES=8*1024*1024, MAX_WORDS=100000;

    // Legacy keys are Chinese. New ID namespaces are checked against the signed locale.
    static String languageOf(String id) {
        if (id.length()>3 && id.charAt(2)=='-') {
            String prefix=id.substring(0,2);
            if (SCOPE.matcher(prefix).matches()) return prefix;
        }
        return "zh";
    }

    private static boolean foreign(String code,String word,String reading) {
        if (word.isEmpty() || word.length()>32 || reading.isEmpty() || reading.length()>32) return false;
        if ("ja".equals(code)) return JAPANESE.matcher(word).matches() && READING.matcher(reading).matches();
        if (!word.toLowerCase(Locale.ROOT).equals(reading)) return false;
        if ("ko".equals(code)) return HANGUL.matcher(word).matches();
        if ("ru".equals(code)) return RUSSIAN.matcher(word).matches();
        return LATIN.matcher(word).matches();
    }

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
        final String id,category,title,intro,tags,sha,code,locale,zhTitle;
        final int version,count,size;
        final boolean extended;
        final List<WordPack.Term> examples=new ArrayList<>();

        Item(String[] meta) throws IOException {
            extended=meta.length==12;
            id=meta[0]; category=meta[1]; title=meta[2]; intro=meta[3]; tags=meta[4]; sha=meta[8];
            require(id(id) && sha(sha),"Dictionary id or hash");
            code=languageOf(id);
            locale=meta.length==12 ? meta[10] : "zh-Hans-CN";
            zhTitle=meta.length==12 ? meta[11] : title;
            require(SCOPE.matcher(locale).matches() && locale.startsWith(code)
                    && (meta.length==12 ? id.startsWith(code+"-") : code.equals("zh")),"Dictionary language");
            version=number(meta[5],Integer.MAX_VALUE);
            count=number(meta[6],WordPack.MAX_TERMS);
            size=number(meta[7],WordPack.MAX_BYTES);
            for (String pair:meta[9].split("\\|",-1)) {
                int colon=pair.indexOf(':');
                require(colon>=1 && colon<=32 && examples.size()<3,"Dictionary example");
                String word=pair.substring(0,colon), reading=pair.substring(colon+1);
                require("zh".equals(code) ? WordPack.validReading(word,reading) : foreign(code,word,reading),"Dictionary example reading");
                examples.add(new WordPack.Term(word,reading,1));
            }
            require(examples.size()==Math.min(count,3),"Dictionary examples");
        }
    }

    static final class Directory {
        final Map<String,Item> items=new LinkedHashMap<>();
        final Map<String,String[]> groups=new LinkedHashMap<>();
        // Display only. A signed Feed and its receipts never contain these IDs.
        final Set<String> previews=new HashSet<>();

        Directory(byte[] bytes) throws IOException { this(bytes,false); }

        Directory(byte[] bytes,boolean extra) throws IOException {
            require(bytes.length<=(extra ? MAX_LOCALES : MAX_INDEX),"Catalog size");
            String[] lines=decode(bytes,0).split("\n",-1);
            require(lines.length>=4 && (extra ? LOCALES : INDEX).equals(lines[0]),"Catalog header");
            int row=1, total=0, words=0;
            for (;row<lines.length-1 && !BUNDLES.equals(lines[row]);row++) {
                require(lines[row].length()<=2048 && row<=(extra ? 768 : 512),"Catalog limit");
                Item item=new Item(columns(lines[row],extra ? 12 : 10));
                total+=item.size;
                words+=item.count;
                require(items.put(item.id,item)==null && total<=(extra ? 6*1024*1024 : MAX_BYTES)
                        && words<=(extra ? 70000 : MAX_WORDS),"Dictionary limit or duplicate");
            }
            require(!items.isEmpty() && BUNDLES.equals(lines[row]),"Bundle header");
            for (row++;row<lines.length-1;row++) {
                require(lines[row].length()<=8192 && groups.size()<MAX_PACKS,"Bundle limit");
                String[] meta=columns(lines[row],3);
                require(id(meta[0]) && !items.containsKey(meta[0]) && groups.put(meta[0],meta)==null,"Duplicate bundle");
                Set<String> seen=new HashSet<>();
                String language=null;
                for (String key:meta[2].split(" ",-1)) {
                    Item item=items.get(key);
                    require(item!=null && seen.add(key) && (language==null || language.equals(item.code)),"Bundle member");
                    language=item.code;
                }
                require(seen.size()>=2,"Incomplete bundle");
            }
        }

        void append(Directory more) throws IOException {
            Set<String> ids=new HashSet<>(items.keySet());
            ids.addAll(groups.keySet());
            require(Collections.disjoint(ids,more.items.keySet()) && Collections.disjoint(ids,more.groups.keySet())
                    && items.size()+more.items.size()<=MAX_PACKS,"Conflicting interest IDs");
            int count=0,bytes=0;
            for (Directory d:new Directory[]{this,more}) for (Item i:d.items.values()) {
                count+=i.count; bytes+=i.size;
            }
            require(bytes<=MAX_BYTES && count<=MAX_WORDS,"Combined interest limit");
            items.putAll(more.items);
            groups.putAll(more.groups);
            previews.addAll(more.previews);
        }

        Directory() { }

        Directory forLanguage(String code) {
            Directory subset=new Directory();
            for (Item i:items.values()) if (i.code.equals(code)) {
                subset.items.put(i.id,i);
                if (previews.contains(i.id)) subset.previews.add(i.id);
            }
            for (String[] group:groups.values()) {
                String first=group[2].substring(0,group[2].indexOf(' '));
                if (subset.items.containsKey(first)) subset.groups.put(group[0],group);
            }
            return subset;
        }
    }

    // Expressions with spaces, punctuation or non-phonetic forms can be saved
    // explicitly as literal shortcuts. Never create a fake reading or word ID.
    static final class Shortcut {
        final String text,note,key;
        final boolean phrase;
        Shortcut(String[] row) throws IOException {
            phrase=row[0].equals("phrase");
            text=row[1];
            key=normalize(text,false);
            note=row[2].equals("-") ? "" : row[2];
            require((phrase ? text.contains(" ") : row[0].equals("form")) && text.length()<=80
                    && text.trim().equals(text) && note.length()<=512 && printable(text)
                    && printable(note),"Shortcut text");
        }
        private static boolean printable(String text) {
            for (int i=0;i<text.length();i++) {
                char c=text.charAt(i);
                if (Character.isISOControl(c) || Character.getType(c)==Character.FORMAT
                        || c!=' ' && Character.isSpaceChar(c)) return false;
            }
            return true;
        }
    }

    /** Size and hash cover the entire downloaded file, including any shortcuts. */
    static final class Content {
        final Item item;
        final List<WordPack.Term> words;
        final Map<String,String> definitions=new HashMap<>();
        final List<String[]> links=new ArrayList<>();
        final List<Shortcut> shortcuts=new ArrayList<>();
        private static final byte[] MARKER="PreludeShortcuts1\t".getBytes(StandardCharsets.US_ASCII);

        private byte[] body(byte[] data) throws IOException {
            if (!item.extended) return data;
            scan: for (int pos=1;pos+MARKER.length<data.length;pos++) {
                if (data[pos-1]!='\n' || data[pos]!=MARKER[0]) continue;
                for (int j=1;j<MARKER.length;j++) if (data[pos+j]!=MARKER[j]) continue scan;
                String[] lines=decode(data,pos+MARKER.length).split("\n",-1);
                require(number(lines[0],256)==lines.length-2,"Shortcut count");
                Set<String> seen=new HashSet<>();
                for (int i=1;i<lines.length-1;i++) {
                    Shortcut literal=new Shortcut(columns(lines[i],3));
                    require(seen.add(literal.text),"Duplicate shortcut");
                    shortcuts.add(literal);
                }
                return Arrays.copyOf(data,pos);
            }
            return data;
        }

        private List<WordPack.Term> foreignWords(byte[] bytes) throws IOException {
            String[] lines=decode(bytes,0).split("\n",-1);
            String[] header=columns(lines[0],6);
            int pairs=lines.length-item.count-2;
            require(header[0].equals("PreludeInterest2") && item.id.equals(header[1])
                    && item.locale.equals(header[2]) && Integer.toString(item.version).equals(header[3])
                    && Integer.toString(item.count).equals(header[4]) && pairs>=0 && pairs<=1024
                    && Integer.toString(pairs).equals(header[5]),"Foreign dictionary header");
            List<WordPack.Term> result=new ArrayList<>(item.count);
            Set<String> terms=new HashSet<>();
            boolean japanese="ja".equals(item.code);
            for (int i=1;i<=item.count;i++) {
                String[] row=columns(lines[i],4);
                String word=row[0],reading=row[1];
                require(foreign(item.code,word,reading) && terms.add(word.toLowerCase(Locale.ROOT)
                        +(japanese ? "\t"+reading : "")) && row[3].length()<=512,"Foreign dictionary word");
                result.add(new WordPack.Term(word,reading,number(row[2],3)));
                if (!"-".equals(row[3])) definitions.put(word,row[3]);
            }
            Set<String> seen=new HashSet<>();
            for (int i=item.count+1;i<lines.length-1;i++) {
                String[] row=columns(lines[i],3);
                for (int j=0;j<2;j++)
                    require(row[j].length()<=32 && (japanese ? JAPANESE.matcher(row[j]).matches()
                            : terms.contains(row[j].toLowerCase(Locale.ROOT))),"Foreign pair word");
                require(seen.add(row[0]+"\t"+row[1]) && number(row[2],3)>0,"Foreign pair");
                links.add(row);
            }
            return result;
        }

        private void examples() throws IOException {
            for (int i=0;i<item.examples.size();i++) {
                WordPack.Term a=item.examples.get(i), b=words.get(i);
                require(a.word.equals(b.word) && a.reading.equals(b.reading),"Dictionary examples mismatch");
            }
        }

        Content(Item item,byte[] bytes) throws IOException {
            this.item=item;
            require(bytes.length==item.size && item.sha.equals(WordPack.sha256(bytes)),"Dictionary checksum");
            bytes=body(bytes);
            if (!"zh".equals(item.code)) {
                words=foreignWords(bytes);
                examples();
                return;
            }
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
            examples();
            for (WordPack.Term term:words) term.topic=item.id;
            if (cut==bytes.length) return;
            Set<String> terms=new HashSet<>();
            for (WordPack.Term term:words) terms.add(term.word);
            String[] lines=decode(bytes,cut).split("\n",-1);
            for (int i=0;i<lines.length-1;i++) {
                String[] note=columns(lines[i],2);
                require(terms.remove(note[0]) && note[1].length()<=512,"Glossary entry");
                definitions.put(note[0],note[1]);
            }
            for (WordPack.Term term:words) term.gloss=definitions.get(term.word);
        }
    }

    static final class Pack {
        final String id,category,title,intro,keywords,topic,titleKey,code,locale,zhTitle;
        final List<WordPack.Term> words;
        final List<Shortcut> shortcuts;
        final BitSet coverage=new BitSet();
        final Map<String,String> definitions;
        final Item offer;
        final Content local;
        final int count,size;
        final boolean damaged;

        Pack(Item item,Content local,boolean damaged,boolean preview) {
            this.offer=preview ? null : item;
            this.local=local;
            this.damaged=damaged;
            if (offer==null && local!=null) item=local.item;
            code=item.code; locale=item.locale; zhTitle=item.zhTitle;
            id=item.id; category=item.category; title=item.title; intro=item.intro;
            size=item.size;
            count=local==null ? item.count : local.item.count;
            words=local==null ? item.examples : local.words;
            shortcuts=local==null ? Collections.<Shortcut>emptyList() : local.shortcuts;
            definitions=local==null ? Collections.<String,String>emptyMap() : local.definitions;
            titleKey=normalize(title,"zh".equals(code));
            StringBuilder keys=new StringBuilder(titleKey).append(' ').append(normalize(category))
                    .append(' ').append(normalize(id)).append(' ').append(normalize(intro))
                    .append(' ').append(normalize(zhTitle)).append(' ').append(normalize(locale));
            String[] tags=item.tags.split(" ",-1);
            for (String tag:tags) keys.append(' ').append(normalize(tag,"zh".equals(code)));
            int dot=title.indexOf(" · ");
            String subject=dot<0 ? title : title.substring(0,dot);
            topic=subject.length()>5 && tags[0].length()<subject.length() ? tags[0] : subject;
            keywords=keys.toString();
        }

        boolean downloaded() { return local!=null || damaged; }
        boolean previewOnly() { return offer==null && local==null; }
        boolean update() { return offer!=null && (damaged || local!=null && offer.version>local.item.version); }
    }

    static final class Group {
        final String id,title;
        final List<Pack> members=new ArrayList<>();
        final BitSet coverage=new BitSet();
        Group(String id,String title) { this.id=id; this.title=title; }
        int missing,selectable;
        void add(Pack p) {
            members.add(p);
            if (p.previewOnly()) return;
            selectable++;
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
                if (enabled && !p.previewOnly()) ids.add(p.id);
                else ids.remove(p.id);
            }
        }
    }

    // A word being composed keeps its lookup table. A signed withdrawal is
    // exceptional and invalidates every pinned table, even across two ordinary edits.
    static final class Span {
        private static volatile long recalls;
        private long epoch;
        private InterestLexicon pinned;
        private String language;
        static synchronized void recall() { recalls++; }
        void clear() { pinned=null; language=null; }
        InterestLexicon use(Selection snapshot,String code,boolean composing) {
            long observed=recalls;
            if (!composing) {
                clear();
                return snapshot.forLanguage(code);
            }
            if (pinned==null || epoch!=observed || !code.equals(language)) {
                epoch=observed;
                language=code;
                pinned=snapshot.forLanguage(code);
            }
            return pinned;
        }
    }

    /** Keep no references to the picker's search or preview data in the IME. */
    static final class Selection {
        static final Selection NONE=new Selection(Collections.<WordPack.Term>emptyList(),"",0,
                Collections.<String,InterestLexicon>emptyMap(),Collections.<WordPack.Topic>emptyList());
        private final Map<String,InterestLexicon> foreign;
        InterestLexicon forLanguage(String code) {
            InterestLexicon found=foreign.get(code);
            return found==null ? InterestLexicon.EMPTY : found;
        }
        final List<WordPack.Term> words;
        final String digest;
        final int packCount;
        private final List<WordPack.Topic> topics;
        private Selection(List<WordPack.Term> words,String digest,int packCount,Map<String,InterestLexicon> foreign,
                          List<WordPack.Topic> topics) {
            this.topics=Collections.unmodifiableList(topics);
            this.foreign=foreign;
            this.words=Collections.unmodifiableList(words);
            this.digest=digest;
            this.packCount=packCount;
        }
        WordPack merge(WordPack local,WordPack official) {
            return WordPack.merge(local,official,words,digest,topics);
        }
    }

    final Directory directory;
    final Map<String,Pack> packs=new LinkedHashMap<>();
    final Map<String,Group> categories=new LinkedHashMap<>();
    final Map<String,Group> bundles=new LinkedHashMap<>();
    private final Map<WordPack.Term,Pack> variants=new LinkedHashMap<>();

    final Map<String,Content> installed;
    final Set<String> attention=new java.util.LinkedHashSet<>();

    // Reuse the search rows and precomputed bitsets; switching views never
    // scans all downloaded words on the Android main thread.
    InterestCatalog(InterestCatalog source,String code) {
        directory=source.directory.forLanguage(code);
        installed=new LinkedHashMap<>();
        for (Pack p:source.packs.values()) if (p.code.equals(code)) {
            packs.put(p.id,p);
            if (p.local!=null) installed.put(p.id,p.local);
            if (p.update()) attention.add(p.id);
            Group group=categories.get(p.category);
            if (group==null) categories.put(p.category,group=new Group(p.category,p.category));
            group.add(p);
        }
        for (Group g:source.bundles.values()) if (directory.groups.containsKey(g.id)) bundles.put(g.id,g);
        if ("zh".equals(code)) variants.putAll(source.variants);
    }

    InterestCatalog(Directory index,Map<String,Content> installed,Set<String> broken) {
        this.directory=index;
        this.installed=installed;
        for (Item item:index.items.values()) {
            Pack pack=new Pack(item,installed.get(item.id),broken.contains(item.id),index.previews.contains(item.id));
            packs.put(item.id,pack);
            if (pack.update()) attention.add(item.id);
        }
        // A withdrawn listing is different from a signed recall. Keep locally
        // installed, unlisted entries accessible for offline use and deletion.
        for (Content body:installed.values()) if (!packs.containsKey(body.item.id))
            packs.put(body.item.id,new Pack(null,body,false,false));

        // Number identical spellings once, so toggling a group never scans 26,000 terms on the UI thread.
        Map<String,Integer> indices=new HashMap<>();
        List<String> readings=new ArrayList<>();
        Set<String> ambiguous=new HashSet<>();
        for (Pack p:packs.values()) {
            if (p.local!=null) for (WordPack.Term t:p.words) {
                String ident="zh".equals(p.code) ? t.word : p.code+"\t"+t.word.toLowerCase(Locale.ROOT)
                        +("ja".equals(p.code) ? "\t"+t.reading : "");
                Integer bit=indices.get(ident);
                if (bit==null) {
                    bit=indices.size();
                    indices.put(ident,bit);
                    readings.add(t.reading);
                } else if ("zh".equals(p.code) && !readings.get(bit).equals(t.reading)) ambiguous.add(t.word);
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
            if (p.local!=null && "zh".equals(p.code)) for (WordPack.Term t:p.words) if (ambiguous.contains(t.word)) variants.put(t,p);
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
        Map<String,InterestLexicon.Builder> extra=new LinkedHashMap<>();
        List<WordPack.Topic> topics=new ArrayList<>();
        StringBuilder digests=new StringBuilder();
        int count=0;
        for (Content p:installed.values()) if (ids.contains(p.item.id)) {
            count++;
            digests.append(p.item.sha);
            if ("zh".equals(p.item.code)) {
                topics.add(new WordPack.Topic(p.item.id,p.item.sha,p.words));
                for (WordPack.Term t:p.words) best.put(t.word,prefer(best.get(t.word),t));
            } else {
                InterestLexicon.Builder b=extra.get(p.item.code);
                if (b==null) extra.put(p.item.code,b=new InterestLexicon.Builder(p.item.code));
                for (WordPack.Term t:p.words) b.add(t.word,t.reading,t.weight);
                for (String[] link:p.links) b.link(link[0],link[1],Integer.parseInt(link[2]));
            }
        }
        if (count==0) return Selection.NONE;
        Map<String,InterestLexicon> byCode=new HashMap<>();
        for (InterestLexicon.Builder b:extra.values()) {
            InterestLexicon lex=b.build();
            byCode.put(lex.language,lex);
        }
        return new Selection(new ArrayList<>(best.values()),
                WordPack.sha256(digests.toString().getBytes(StandardCharsets.UTF_8)),count,byCode,topics);
    }

    static String normalize(String text) { return normalize(text,true); }
    static String normalize(String text,boolean pinyin) {
        // Strip tone marks after decomposing syllables, keeping ü (including ǚ) distinct from u.
        String lower=Normalizer.normalize(text,Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        StringBuilder out=new StringBuilder();
        for (int i=0;i<lower.length();i++) {
            char c=lower.charAt(i);
            if (Character.isLetterOrDigit(c)) out.append(c);
            else if (pinyin && c=='\u0308' && i>0 && lower.charAt(i-1)=='u') out.setCharAt(out.length()-1,'v');
        }
        return out.toString();
    }

}
