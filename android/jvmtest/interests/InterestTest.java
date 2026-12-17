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

    private static void catalog(InterestCatalog catalog,Path dir) throws Exception {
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

    private static Path home;
    private static String revision="v1", override="", damage="", fail="";
    private static final List<String> requests=new ArrayList<>();

    private static final class Local extends java.net.HttpURLConnection {
        final String name;
        Local(java.net.URL url) {
            super(url);
            String base=Endpoints.BASE+"/prelude/interests/v1/beta/";
            check(url.toString().startsWith(base),"fixed https host and channel");
            name=url.toString().substring(base.length());
            check(name.matches("manifest\\.json|[a-f0-9]{64}\\.(catalog|pdi)"),"no paths, queries or device IDs");
            requests.add(name);
        }
        @Override public void connect() {}
        @Override public void disconnect() {}
        @Override public boolean usingProxy(){return false;}
        @Override public String getHeaderField(String field) { return null; }
        @Override public int getResponseCode() {
            check(!getInstanceFollowRedirects(),"no redirects");
            return name.endsWith(fail) && !fail.isEmpty() ? 503 : 200;
        }
        @Override public InputStream getInputStream() throws IOException {
            Path file=name.equals("manifest.json") && !override.isEmpty() ? home.resolve(override+".json")
                    : home.resolve(revision).resolve(name);
            byte[] bytes=Files.readAllBytes(file);
            if (!damage.isEmpty() && name.endsWith(damage)) bytes[bytes.length/2]^=1;
            return new ByteArrayInputStream(bytes);
        }
    }

    private static Context app(String dir) {
        Context c=new Context(home.resolve(dir).toFile());
        c.getAssets().root=home.resolve("assets").toFile();
        return c;
    }

    private static void transport(Path dir) throws IOException {
        home=dir;
        AppUpdate.version=62;
        InterestSource.KEYS[0]=Files.readAllLines(dir.resolve("public")).toArray(new String[0]);
        java.net.URL.setURLStreamHandlerFactory(s->"https".equals(s) ? new java.net.URLStreamHandler(){
            protected java.net.URLConnection openConnection(java.net.URL u){return new Local(u);}
        } : null);
    }

    private static int bodies() {
        int n=0;
        for (String name:requests) if (name.endsWith(".pdi")) n++;
        return n;
    }

    private static InterestStore.Library change(Context app,InterestStore.Library shown,Set<String> desired,Set<String> fetch)
            throws IOException {
        return InterestStore.change(app,shown,desired,fetch,null,null);
    }

    private static void channel() throws Exception {
        Context app=app("channel");
        final String a="naruto-memes",b="detective";
        InterestStore.Library fresh=InterestStore.browse(app);
        check(fresh.catalog.installed.isEmpty() && requests.isEmpty() && InterestStore.checked(app)==0,"opt-in only");
        check(fresh.catalog.selection(ids(a))==InterestCatalog.Selection.NONE,"metadata never becomes predictions");
        check(fresh.catalog.packs.get(a).words.size()==3 && fresh.catalog.packs.get(a).definitions.isEmpty(),"examples only");
        search(fresh.catalog);
        invalid(()->change(app,fresh,ids("../bad"),ids("../bad")));
        check(requests.isEmpty(),"invalid path rejected without networking");
        for (String variant:new String[]{"expired","future","stable","foreign","incompatible"}) {
            override=variant;
            invalid(()->InterestStore.check(app));
        }
        override="";
        for (String value:new String[]{"manifest.json",".catalog"}) {
            damage=value;
            invalid(()->InterestStore.check(app));
        }
        damage="";
        requests.clear();
        app.getSharedPreferences("settings",0).edit().putString("zh_interest_packs",a+" "+b).commit();
        InterestStore.Library legacy=InterestStore.browse(app);
        check(InterestStore.pending(app)==2 && legacy.chosen.equals(ids(a,b)) && InterestStore.installedCount(app)==0,
                "0.2.6 upgrade keeps selections pending");
        check(InterestStore.selected(app,legacy.chosen)==InterestCatalog.Selection.NONE && requests.isEmpty(),"upgrade stays offline");
        app.failNextCommit=true;
        invalid(()->InterestStore.check(app));
        check(InterestStore.checked(app)==0 && InterestStore.browse(app).chosen.equals(ids(a,b)),
                "failed directory commit did not mark the check successful");
        requests.clear();
        InterestStore.Library listed=InterestStore.check(app);
        check(requests.size()==2 && bodies()==0 && InterestStore.checked(app)>0,"version check contains no bodies");
        override="fork";
        invalid(()->InterestStore.check(app));
        override="";
        revision="equivocation";
        invalid(()->InterestStore.check(app));
        revision="v1";
        String first=listed.catalog.packs.get(a).offer.sha+".pdi",second=listed.catalog.packs.get(b).offer.sha+".pdi";
        requests.clear();
        fail=second;
        invalid(()->change(app,listed,ids(a,b),ids(a,b)));
        check(bodies()==2 && InterestStore.installedCount(app)==0 && !new File(app.getFilesDir(),"interests/"+first).exists(),
                "partial batch never activated or retained");
        fail="";
        invalid(()->InterestStore.change(app,listed,ids(a,b),ids(a,b),null,(n,total)->n<1));
        check(InterestStore.installedCount(app)==0,"cancelled batch");
        invalid(()->InterestStore.change(app,listed,ids(a),ids(a),null,(n,total)->n<total));
        check(InterestStore.installedCount(app)==0 && !new File(app.getFilesDir(),"interests/"+first).exists(),
                "cancelled before activation after the last byte");
        requests.clear();
        InterestStore.Library one=change(app,listed,ids(a),ids(a));
        check(requests.equals(Arrays.asList("manifest.json",first)) && InterestStore.installedCount(app)==1,
                "same catalog reused, only user-selected body transferred");
        check(!InterestStore.autoDue(app),"automatic checks opt in");
        app.getSharedPreferences("settings",0).edit().putBoolean(InterestStore.AUTO,true).apply();
        check(!InterestStore.autoDue(app),"daily throttle");
        app.getSharedPreferences("interest_updates",0).edit().putLong("beta_checked",1).putLong("beta_attempt",1).apply();
        app.connectivity.metered=true;
        check(!InterestStore.autoDue(app),"no metered automatic checks");
        app.connectivity.metered=false;
        check(InterestStore.autoDue(app),"unmetered opted-in checks");
        requests.clear();
        InterestStore.Library off=change(app,one,ids(),ids());
        check(requests.isEmpty() && off.catalog.installed.containsKey(a) && off.chosen.isEmpty(),"disable offline");
        revision="v2";
        InterestStore.Library next=InterestStore.check(app);
        check(next.catalog.attention.equals(ids(a)) && next.catalog.packs.get(a).local.item.version==1 && bodies()==0,
                "disabled files included in update check, existing version untouched");
        invalid(()->change(app,off,ids(),ids(a)));
        check(bodies()==0,"changed version requires a fresh review");
        damage=".pdi";
        invalid(()->change(app,next,ids(),ids(a)));
        damage="";
        check(InterestStore.browse(app).catalog.packs.get(a).local.item.version==1,"failed update kept working version");
        InterestStore.Library newer=change(app,next,ids(),ids(a));
        check(newer.chosen.isEmpty() && newer.catalog.attention.isEmpty() && newer.catalog.packs.get(a).local.item.version==2
                && !new File(app.getFilesDir(),"interests/"+first).exists(),"update retains disabled state, cleans obsolete version");
        requests.clear();
        InterestStore.Library enabled=change(app,newer,ids(a),ids());
        check(requests.isEmpty() && InterestStore.selected(app,ids(a)).words.get(0).weight==95
                && enabled.catalog.packs.get(a).definitions.get("摸头村").equals("测试新版释义"),"enable new content offline");
        revision="v1";
        invalid(()->InterestStore.check(app));
        override="rollback";
        invalid(()->InterestStore.check(app));
        override="";
        revision="v2";
        InterestStore.Library two=change(app,enabled,ids(a,b),ids(b));
        File corrupt=new File(app.getFilesDir(),"interests/"+second);
        Files.write(corrupt.toPath(),new byte[]{1,2,3});
        check(InterestStore.selected(app,ids(a,b)).packCount==1 && InterestStore.selected(app,ids(a)).packCount==1,
                "one corrupt file cannot disable other selections");
        InterestStore.Library broken=InterestStore.check(app);
        check(broken.catalog.packs.get(b).damaged && broken.catalog.attention.equals(ids(b)),"repair indicated");
        requests.clear();
        InterestStore.Library unrelated=change(app,broken,ids(b),ids());
        check(requests.isEmpty() && unrelated.catalog.packs.get(b).damaged && unrelated.catalog.packs.get(a).downloaded(),
                "damaged file did not prevent an unrelated offline switch");
        change(app,unrelated,ids(a,b),ids());
        InterestStore.Library repaired=change(app,broken,ids(a,b),ids(b));
        check(!repaired.catalog.packs.get(b).damaged && repaired.catalog.attention.isEmpty(),"repair confirmed");
        requests.clear();
        InterestStore.Library deleted=InterestStore.change(app,repaired,ids(b),ids(),a,null);
        check(requests.isEmpty() && !deleted.catalog.packs.get(a).downloaded() && deleted.chosen.equals(ids(b))
                && corrupt.isFile(),"delete only the chosen file offline");
        invalid(()->change(app,two,ids(a,b),ids()));
        revision="v3";
        override="revoke";
        InterestStore.Library recalled=InterestStore.check(app);
        check(recalled.chosen.isEmpty() && !corrupt.exists() && InterestStore.installedCount(app)==0,"signed revocation");
        override="";
        revision="v1";
        requests.clear();
        System.out.println("Opt-in, rollback, cancellation, migration, offline management, updates and revocation verified");
    }


    private static void persistence(Context app,String[] args) throws Exception {
        InterestStore.Library fresh=InterestStore.browse(app);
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
        InterestStore.Library some=change(app,fresh,selection,selection);
        check(PredictionUpdates.chosenInterests(app).equals(selection),"saved IDs");
        check(ShurufaIME.published.get()==1 && PredictionUpdates.merged().byWord("平和").weight==2,"personal pack remains");
        check(PredictionUpdates.merged().spellings==OfficialWords.words().spellings,"spelling rules retained");
        check(first(e,false).equals("摸头村") && first(e,true).equals("摸头村"),"both modes now rank word first");
        e.privacy=true;
        check(PredictionUpdates.merged().byWord("摸头村")!=null && !first(e,false).equals("摸头村"),"private editor");
        e.privacy=false;
        WordPack old=PredictionUpdates.merged();
        invalid(() -> change(app,fresh,ids("ark-talk"),ids("ark-talk")));
        invalid(() -> change(app,some,ids("not-in-index"),ids()));
        app.failNextCommit=true;
        invalid(() -> change(app,some,ids(),ids()));
        check(PredictionUpdates.merged()==old && PredictionUpdates.chosenInterests(app).equals(selection)
                && ShurufaIME.published.get()==1,"failed writes and stale screens leave both state and engine intact");
        check(InterestStore.selected(app,selection).digest.equals(
                PredictionUpdates.interests(app).digest),"cold start selection");
        Set<String> all=some.catalog.packs.keySet();
        Set<String> remaining=new LinkedHashSet<>(all);
        remaining.removeAll(selection);
        InterestStore.Library full=change(app,some,all,remaining);
        InterestCatalog catalog=full.catalog;
        catalog(catalog,home);
        search(catalog);
        merge(catalog);
        check(first(e,false).equals("摸头村") && first(e,true).equals("摸头村"),"all packs enabled");
        check(PredictionUpdates.merged().byWord("平和").weight==2,"personal word with all packs");
        change(app,full,ids(),ids());
        check(first(e,false).equals(before) && first(e,true).equals(nineBefore),"reversible");
        check(PredictionUpdates.merged().byWord("摸头村")==null && Arrays.equals(original,Files.readAllBytes(own)),
                "clearing only disables interest packs");
        System.out.println("Pinyin "+before+" → 摸头村 → "+first(e,false)+", T9 "+nineBefore+" → 摸头村 → "+first(e,true));
        if (e.neural!=null) e.neural.close();
    }

    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args[0]);
        transport(dir);
        channel();
        persistence(app("app"),args);
        System.out.println("PASS "+checks+" interest dictionary assertions");
    }
}
