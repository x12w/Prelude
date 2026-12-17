package com.shurufa.ime;

import android.content.Context;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Source parity, selection semantics and live replacement using the real decoder. */
public final class InterestTest {
    private static int checks;
    private static void check(boolean ok,String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }
    interface Operation { void call() throws IOException; }
    private static void invalid(Operation operation) throws IOException {
        try { operation.call(); throw new AssertionError("accepted invalid selection or data"); }
        catch (IOException expected) { checks++; }
    }

    private static Set<String> ids(String... keys) { return new LinkedHashSet<>(Arrays.asList(keys)); }

    private static void catalog(InterestCatalog catalog,Path dir,InterestCatalog.Assets files) throws Exception {
        int rows=0,glosses=0;
        Set<String> union=new HashSet<>();
        for (InterestCatalog.Pack p:catalog.packs.values()) {
            check(catalog.categories.get(p.category).members.contains(p),p.id);
            check(p.words.size()==catalog.count(ids(p.id)),p.id);
            rows+=p.words.size();
            for (WordPack.Term t:p.words) union.add(t.word);
            glosses+=p.definitions.size();
        }
        check(glosses>0 && catalog.packs.get("naruto-memes").definitions.containsKey("摸头村"),"glossary");
        check(union.size()==catalog.count(catalog.packs.keySet()),"whole catalog count");
        for (InterestCatalog.Group g:catalog.bundles.values()) {
            Set<String> selection=ids();
            g.select(selection,true);
            check(selection.size()==g.members.size() && g.selected(selection)==selection.size(),g.id);
            InterestCatalog.Selection data=catalog.selection(selection);
            List<WordPack.Term> expected=WordPack.parseRows(Files.readAllBytes(dir.resolve("reference/"+g.id+".tsv"))).terms;
            check(data.words.size()==expected.size() && data.words.size()==g.coverage.cardinality(),g.id);
            check(catalog.count(selection)==expected.size(),g.id);
            for (int i=0;i<expected.size();i++) {
                WordPack.Term x=data.words.get(i),y=expected.get(i);
                check(x.word.equals(y.word) && x.reading.equals(y.reading) && x.weight==y.weight,g.id);
            }
            g.select(selection,false);
            check(selection.isEmpty(),g.id);
        }
        InterestCatalog.Group speech=catalog.bundles.get("naruto-speech"),world=catalog.bundles.get("naruto-world");
        Set<String> draft=ids();
        speech.select(draft,true);
        int shared=draft.size();
        check(world.selected(draft)==shared && shared<world.members.size(),"partial shared selection");
        world.select(draft,true);
        speech.select(draft,false);
        check(world.selected(draft)==world.members.size()-shared,"one toggle affects all groups");
        List<String> opened=new ArrayList<>();
        InterestCatalog.Assets traced=name -> { opened.add(name); return files.open(name); };
        check(InterestCatalog.loadSelected(traced,ids())==InterestCatalog.Selection.NONE && opened.isEmpty(),"empty shortcut");
        InterestCatalog.Selection single=InterestCatalog.loadSelected(traced,ids("naruto-memes","../not-a-path"));
        check(single.packCount==1 && single.digest.equals(catalog.selection(ids("naruto-memes")).digest),"ignore obsolete IDs");
        check(opened.equals(Arrays.asList("interests/catalog.tsv","interests/packs/naruto-memes.tsv")),"read only installed packs");
        InterestCatalog.Assets damaged=name -> {
            if (!name.endsWith("/naruto-memes.tsv")) return files.open(name);
            byte[] bytes=Files.readAllBytes(dir.resolve("assets").resolve(name));
            bytes[bytes.length-2]^=1;
            return new ByteArrayInputStream(bytes);
        };
        invalid(() -> InterestCatalog.loadSelected(damaged,ids("naruto-memes")));
        invalid(() -> InterestCatalog.browse(name -> name.endsWith("bundles.tsv") ?
                new ByteArrayInputStream("id\ttitle\tmembers\nbad\tbad\tfake missing\n".getBytes(UTF_8)) : files.open(name)));
        check(InterestCatalog.loadSelected(damaged,ids("ark-talk")).packCount==1,"corrupt unselected file not opened");
        System.out.printf("Catalog %d categories, %d packs, %d combinations, %d rows, %d unique words, %d notes%n",
                catalog.categories.size(),catalog.packs.size(),catalog.bundles.size(),rows,union.size(),glosses);
    }

    private static void search(InterestCatalog c) {
        InterestSearch s=new InterestSearch(Collections.singletonMap("玩家口语","Gamer slang"));
        for (String query:new String[]{"摸头村","ＭＯ ＴＯＵ ＣＵＮ","mo'tou'cun","mō tóu cūn","  mtc  ","66868286"}) {
            s.query(query);
            List<InterestCatalog.Pack> results=s.packs(c.packs.values(),null);
            InterestCatalog.Pack p=c.packs.get("naruto-memes");
            check(results.contains(p) && s.example(p).word.equals("摸头村"),"search "+query);
            check(s.groups(c.bundles.values()).contains(c.bundles.get("naruto-world")),query);
            check(s.packs(c.packs.values(),ids("naruto-memes")).size()==1,"filtered selection");
            check(s.packs(c.packs.values(),ids()).isEmpty(),"empty selection stays empty");
        }
        s.query("Gamer SLANG");
        check(s.packs(c.packs.values(),null).containsAll(c.categories.get("玩家口语").members),"translated category");
        s.query("Dnf");
        check(s.packs(c.packs.values(),null).contains(c.packs.get("dnf-talk")),"Latin alias");
        s.query("---");
        check(s.packs(c.packs.values(),null).isEmpty(),"punctuation cannot allow bulk selection");
        s.query("  ");
        check(!s.active() && s.packs(c.packs.values(),null).size()==c.packs.size(),"cleared search");
        check(InterestCatalog.normalize("LÜ").equals("lv") && InterestCatalog.normalize("lǚ").equals("lv"),"pinyin ü");
    }

    private static byte[] local(String line) {
        return ("PreludeWords1\t1\t1\t"+WordPack.sha256(line.getBytes(UTF_8))+"\n"+line).getBytes(UTF_8);
    }

    private static void merge(InterestCatalog c) throws Exception {
        InterestCatalog.Selection chosen=c.selection(ids("riichi","detective"));
        check(chosen.digest.equals(c.selection(ids("detective","riichi")).digest),"stable order");
        WordPack local=WordPack.parse(local("平和\tping hu\t2\n"));
        WordPack official=WordPack.parse(local("平和\tping hu\t98\n")).markOfficial();
        WordPack.Term t=chosen.merge(WordPack.EMPTY,official).byWord("平和");
        check(t.reading.equals("ping he") && !t.official,"higher source weight then interest before official");
        check(c.conflicts(ids("riichi")).isEmpty(),"no warning with one reading");
        check(c.conflicts(ids("riichi","detective")).get(t)==c.packs.get("detective"),"conflict preview agrees with engine");
        check(chosen.merge(local,official).byWord("平和")==local.byWord("平和"),"personal reading has priority");
        WordPack.setSuppressed(ids("平和\tping he","平和\tping hu"));
        check(chosen.merge(WordPack.EMPTY,official).byWord("平和")==null,"withdrawn readings");
        check(chosen.merge(local,official).byWord("平和")==local.byWord("平和"),"user supplied reading preserved");
        WordPack.setSuppressed(ids());
        InterestCatalog.Selection all=c.selection(c.packs.keySet());
        WordPack indexed=all.merge(WordPack.EMPTY,WordPack.EMPTY);
        check(indexed.terms.size()>WordPack.MAX_TERMS,"aggregate independent of individual file limit");
        for (WordPack.Term word:all.words) {
            check(indexed.byWord(word.word)==word,word.word);
            String head=word.full.substring(0,2);
            check(indexed.starting(head).contains(word) && indexed.starting(Engine.toT9(head)).contains(word),word.word);
            check(indexed.matches(word.full).contains(word),"full code "+word.word);
            check(indexed.matches(Engine.toT9(word.full)).contains(word),"T9 code "+word.word);
        }
        System.out.println("All "+all.words.size()+" indexed by full spelling and nine-key code");
    }

    private static String first(Engine e,boolean nine) {
        e.setContext("");
        e.t9=nine;
        String code=nine ? "66868286" : "motoucun";
        List<Engine.Candidate> choices=e.query(code);
        return choices.isEmpty() || choices.get(0).consumed!=code.length() ? "" : choices.get(0).text;
    }

    private static void persistence(InterestCatalog catalog,Context app,String[] args) throws Exception {
        Path own=app.getFilesDir().toPath().resolve("words.bin");
        try (DataOutputStream out=new DataOutputStream(Files.newOutputStream(own))) {
            out.writeInt(0x50575731);
            out.writeUTF("");
            out.write(local("平和\tping hu\t2\n"));
        }
        byte[] original=Files.readAllBytes(own);
        Engine e=PredictionEval.load(new String[]{args[1],"-",args[2]});
        ShurufaIME.engine=e;
        PredictionUpdates.attach(app,e);
        check(PredictionUpdates.chosenInterests(app).isEmpty(),"empty by default");
        check(OfficialWords.words().spellings!=null && PredictionUpdates.merged().byWord("平和").weight==2,"original packs");
        String before=first(e,false),nineBefore=first(e,true);
        Set<String> selection=ids("naruto-memes","detective");
        PredictionUpdates.saveInterests(app,catalog,ids(),selection);
        check(PredictionUpdates.chosenInterests(app).equals(selection),"saved IDs");
        check(ShurufaIME.published.get()==1 && PredictionUpdates.merged().byWord("平和").weight==2,"personal pack remains");
        check(PredictionUpdates.merged().spellings==OfficialWords.words().spellings,"spelling rules retained");
        check(first(e,false).equals("摸头村") && first(e,true).equals("摸头村"),"both modes now rank word first");
        e.privacy=true;
        check(PredictionUpdates.merged().byWord("摸头村")!=null && !first(e,false).equals("摸头村"),"private editor");
        e.privacy=false;
        WordPack old=PredictionUpdates.merged();
        invalid(() -> PredictionUpdates.saveInterests(app,catalog,ids(),ids("ark-talk")));
        invalid(() -> PredictionUpdates.saveInterests(app,catalog,selection,ids("not-in-index")));
        app.failNextCommit=true;
        invalid(() -> PredictionUpdates.saveInterests(app,catalog,selection,ids()));
        check(PredictionUpdates.merged()==old && PredictionUpdates.chosenInterests(app).equals(selection)
                && ShurufaIME.published.get()==1,"failed writes and stale screens leave both state and engine intact");
        check(InterestCatalog.loadSelected(PredictionUpdates.interestAssets(app),selection).digest.equals(
                PredictionUpdates.interests(app).digest),"cold start selection");
        PredictionUpdates.saveInterests(app,catalog,selection,catalog.packs.keySet());
        check(first(e,false).equals("摸头村") && first(e,true).equals("摸头村"),"all packs enabled");
        check(PredictionUpdates.merged().byWord("平和").weight==2,"personal word with all packs");
        PredictionUpdates.saveInterests(app,catalog,catalog.packs.keySet(),ids());
        check(first(e,false).equals(before) && first(e,true).equals(nineBefore),"reversible");
        check(PredictionUpdates.merged().byWord("摸头村")==null && Arrays.equals(original,Files.readAllBytes(own)),
                "clearing only disables interest packs");
        System.out.println("Pinyin "+before+" → 摸头村 → "+first(e,false)+", T9 "+nineBefore+" → 摸头村 → "+first(e,true));
        if (e.neural!=null) e.neural.close();
    }

    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args[0]);
        Context app=new Context(dir.resolve("app").toFile());
        app.getAssets().root=dir.resolve("assets").toFile();
        InterestCatalog.Assets files=PredictionUpdates.interestAssets(app);
        InterestCatalog catalog=InterestCatalog.browse(files);
        catalog(catalog,dir,files);
        search(catalog);
        merge(catalog);
        persistence(catalog,app,args);
        System.out.println("PASS "+checks+" interest dictionary assertions");
    }
}
