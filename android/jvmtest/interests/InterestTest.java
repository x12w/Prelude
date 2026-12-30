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
        s.query("lue");
        check(s.matches(new WordPack.Term("略","lve",1)),"lue searches lve");
        s.query("nue");
        check(s.matches(new WordPack.Term("虐","nve",1)) && s.matches(new WordPack.Term("怒而","nu er",1)),"nue and nu + er");
        s.query("strasse");
        check(s.matches(new WordPack.Term("Straße","Straße",1),"de"),"expanded eszett search");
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
        checkChineseIndex(all);
    }

    private static void checkChineseIndex(InterestCatalog.Selection all) {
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
        int originalVersion=listed.catalog.packs.get(a).offer.version;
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
        check(next.catalog.attention.equals(ids(a)) && next.catalog.packs.get(a).local.item.version==originalVersion && bodies()==0,
                "disabled files included in update check, existing version untouched");
        invalid(()->change(app,off,ids(),ids(a)));
        check(bodies()==0,"changed version requires a fresh review");
        damage=".pdi";
        invalid(()->change(app,next,ids(),ids(a)));
        damage="";
        check(InterestStore.browse(app).catalog.packs.get(a).local.item.version==originalVersion,"failed update kept working version");
        InterestStore.Library newer=change(app,next,ids(),ids(a));
        check(newer.chosen.isEmpty() && newer.catalog.attention.isEmpty() && newer.catalog.packs.get(a).local.item.version==originalVersion+1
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

    private static void upgradePreview() throws Exception {
        revision="early"; override=damage=fail="";
        requests.clear();
        Context c=app("upgrade");
        final String known="en-party", added="en-valorant";
        InterestStore.Library prior=InterestStore.check(c);
        check(!prior.catalog.packs.containsKey(added),"older apk and multilingual feed");
        prior=change(c,prior,ids(known),ids(known));
        String digest=prior.catalog.installed.get(known).item.sha;
        c.getAssets().root=home.resolve("upgrade-assets").toFile();
        requests.clear();
        InterestStore.Library preview=InterestStore.browse(c);
        InterestCatalog en=preview.forLanguage("en");
        InterestCatalog.Pack sample=en.packs.get(added);
        check(requests.isEmpty() && sample.previewOnly() && sample.offer==null && sample.words.size()==3,
                "new apk shows examples over a cached multilingual feed without a download grant");
        check(en.attention.isEmpty() && en.packs.get(known).offer.sha.equals(digest)
                && preview.chosen.equals(ids(known)) && !preview.forLanguage("zh").packs.containsKey(added),
                "signed entry, selected language and update status take precedence");
        check(en.selection(ids(added))==InterestCatalog.Selection.NONE,"samples never enter prediction");
        InterestCatalog.Group group=en.bundles.get("bundle-en-party");
        Set<String> selection=ids();
        group.select(selection,true);
        check(group.selectable==2 && selection.equals(ids(known,"en-lol")),"select all skips unavailable members");
        group.select(selection,false);
        check(selection.isEmpty(),"clear mixed group");
        InterestCatalog.Group regrouped=preview.forLanguage("de").bundles.get("bundle-de-play");
        check(regrouped!=null && regrouped.selectable==3 && regrouped.members.size()==3,
                "a new bundle of three already signed packs remains usable");
        Context hidden=app("hidden-samples");
        hidden.getAssets().root=c.getAssets().root;
        InterestStore.check(hidden);
        hidden.getSharedPreferences("interest_updates",0).edit()
                .putInt("beta_max_"+added,1)
                .putString("revoked",en.directory.items.get("en-gbcraft").sha).commit();
        InterestCatalog filtered=InterestStore.browse(hidden).forLanguage("en");
        check(!filtered.packs.containsKey(added) && !filtered.packs.containsKey("en-gbcraft")
                && filtered.packs.get("en-uscraft").previewOnly() && !filtered.bundles.containsKey("bundle-en-party"),
                "a delisted or recalled pack must not return as a seed preview or via an incomplete group");
        requests.clear();
        try {
            change(c,preview,ids(added),ids(added));
            throw new AssertionError("preview authorized a download");
        } catch (InterestStore.Unlisted expected) { checks++; }
        check(bodies()==0 && InterestStore.browse(c).chosen.equals(ids(known)),"preview keeps old selection");
        revision="locales";
        try {
            change(c,preview,ids(added),ids(added));
            throw new AssertionError("a refreshed directory implicitly authorized a preview");
        } catch (InterestStore.Changed expected) { checks++; }
        InterestStore.Library current=InterestStore.check(c);
        check(!current.catalog.packs.get(added).previewOnly() && current.catalog.attention.equals(ids(known))
                && current.catalog.installed.get(known).item.sha.equals(digest) && bodies()==0,
                "a signed update makes previously preview-only rows available without replacing local words");
        InterestStore.Library next=change(c,current,ids(known,added),ids(added));
        check(bodies()==1 && next.catalog.installed.size()==2 && next.chosen.equals(ids(known,added)),
                "only the explicitly selected pack was fetched");
    }

    private static void languages(String[] args) throws Exception {
        revision="v1"; override=damage=fail="";
        requests.clear();
        Context c=app("languages");
        InterestStore.Library initial=InterestStore.browse(c);
        InterestStore.Library legacy=change(c,initial,ids("naruto-memes"),ids("naruto-memes"));
        check(bodies()==1 && legacy.chosen.size()==1,"old selection before upgrade");
        String digest=legacy.catalog.packs.get("naruto-memes").local.item.sha;
        revision="locales";
        InterestStore.Library fresh=InterestStore.check(c);
        check(bodies()==1 && fresh.catalog.packs.size()==1023 && fresh.catalog.bundles.size()==486,
                "catalog migration without pack downloads");
        check(fresh.chosen.equals(legacy.chosen) && fresh.catalog.installed.size()==1 &&
                fresh.catalog.installed.get("naruto-memes").item.sha.equals(digest),"legacy selection retained");
        String[] languages={"zh","en","ja","ko","es","fr","de","pt","ru"};
        int[] expected={454,94,60,58,71,70,68,74,74};
        for (int i=0;i<languages.length;i++) {
            String lang=languages[i];
            InterestCatalog local=fresh.forLanguage(lang);
            check(local.packs.size()==expected[i],"catalog "+lang);
            for (InterestCatalog.Group group:local.bundles.values()) for (InterestCatalog.Pack p:group.members)
                check(lang.equals(p.code) && local.packs.containsKey(p.id),"cross-language bundle");
        }
        invalid(() -> fresh.replacing("ja",ids("en-party")));
        Set<String> pick=fresh.replacing("en",ids("en-party"));
        InterestStore.Library en=change(c,fresh,pick,ids("en-party"));
        check(bodies()==2 && en.chosen.equals(ids("naruto-memes","en-party")),"only requested body");
        InterestCatalog.Selection paired=InterestStore.selected(c,en.chosen);
        check(paired.forLanguage("en").contains("LFG") && !paired.forLanguage("es").contains("LFG")
                && !paired.forLanguage("en").after("looking").isEmpty(),"separate native lexicons");
        check(paired.merge(WordPack.EMPTY,WordPack.EMPTY).byWord("LFG")==null,"no English in Chinese");
        Set<String> rest=new LinkedHashSet<>(en.catalog.packs.keySet());
        rest.removeAll(en.chosen);
        InterestStore.Library full=change(c,en,en.catalog.packs.keySet(),rest);
        check(bodies()==1023 && full.catalog.installed.size()==1023,"all files authenticated");
        InterestCatalog.Selection all=InterestStore.selected(c,full.chosen);
        check(all.packCount==1023 && all.words.size()==41427,"all downloaded files indexed");
        checkChineseIndex(all);
        String[] libraryTerms={"读者证","renew","図書館カード","대출연장","carné","prolonger","Katalog","carteirinha","каталог"};
        for (int i=0;i<languages.length;i++) {
            InterestCatalog.Pack p=full.catalog.packs.get(languages[i]+"-xlibrary");
            check(p.local.item.version==1 && p.definitions.containsKey(libraryTerms[i]),"library usage "+p.id);
        }
        for (String[] sample:new String[][]{
                {"en-party","BRB","3"},{"zh-naruto-lab","保护值","2"},{"web-fiction","养肥再看","2"},
                {"novel-qidian","高订","1"},{"game-trials","七界梦谭","1"},{"zh-snovel","全文免费","1"}}) {
            InterestCatalog.Pack p=full.catalog.packs.get(sample[0]);
            check(p.local.item.version==Integer.parseInt(sample[2]) && p.definitions.containsKey(sample[1]),"expanded gloss "+p.id);
        }
        String samples=System.getProperty("topicReplay");
        if (samples!=null) {
            Path dir=Paths.get(samples);
            Engine e=PredictionEval.load(new String[]{args[1],"-",args[2]});
            try {
                e.install(all.merge(WordPack.EMPTY,OfficialWords.words()));
                PredictionEval.evaluate(e,dir.resolve("topics.tsv"),dir.resolve("topics-selected.tsv").toString());
            } finally { if (e.neural!=null) e.neural.close(); }
        }
        for (String code:languages) {
            InterestCatalog cat=full.forLanguage(code);
            check(cat.attention.isEmpty() && cat.installed.size()==cat.packs.size(),"complete "+code);
            if (!code.equals("zh")) {
                InterestLexicon lex=all.forLanguage(code);
                for (InterestCatalog.Pack p:cat.packs.values()) {
                    for (WordPack.Term t:p.words) check(lex.contains(t.word),p.id+" "+t.word);
                    for (String[] link:p.local.links) check(!lex.after(link[0]).isEmpty(),"link "+p.id);
                }
            }
        }
        int forms=0,phrases=0;
        InterestSearch literals=new InterestSearch(Collections.emptyMap());
        for (InterestCatalog.Pack entry:full.catalog.packs.values()) {
            for (InterestCatalog.Shortcut t:entry.shortcuts) {
                if (t.phrase) phrases++; else forms++;
                literals.query(t.text);
                check(literals.matches(t),"find shortcut "+entry.id);
            }
        }
        String counts=new String(Files.readAllBytes(Paths.get(args[0]).resolve("reference/shortcuts")),
                java.nio.charset.StandardCharsets.US_ASCII);
        check((forms+" "+phrases).equals(counts),"all literal forms and phrases");
        for (String[] test:new String[][]{{"zh-sf","sf6","SF6"},{"fr-groupe","mise a jour","mise à jour"}}) {
            InterestCatalog.Pack p=full.catalog.packs.get(test[0]);
            literals.query(test[1]);
            check(literals.packs(Collections.singletonList(p),null).contains(p)
                    && test[2].equals(literals.shortcut(p)),"lookup across downloaded packs "+p.id);
        }
        fail="manifest.json";
        if (args.length==4) LocalePredictionTest.run(Paths.get(args[2]).getParent(),Paths.get(args[3]),full,all);
        InterestStore.Library off=change(c,full,full.replacing("en",ids()),ids());
        check(off.forLanguage("en").installed.size()==expected[1] && off.chosen.size()==all.packCount-expected[1],"scoped disable");
        InterestCatalog.Selection active=InterestStore.selected(c,off.chosen);
        check(active.forLanguage("en")==InterestLexicon.EMPTY && active.forLanguage("ko").size()>2000,
                "language isolation on change");
        InterestCatalog.Span span=new InterestCatalog.Span();
        check(span.use(all,"en",true)==all.forLanguage("en"),"pin first input");
        check(span.use(active,"en",true)==all.forLanguage("en"),"avoid switching halfway through a word");
        check(span.use(active,"ja",true)==active.forLanguage("ja"),"never pin the previous language");
        check(span.use(active,"en",true)==InterestLexicon.EMPTY,"no stale Japanese dictionary");
        check(span.use(all,"en",true)==InterestLexicon.EMPTY,"do not re-enable on a partial word");
        check(span.use(all,"en",false)==all.forLanguage("en"),"changes effective on next word");
        span.use(all,"en",true);
        InterestCatalog.Span.recall();
        check(span.use(active,"en",true)==InterestLexicon.EMPTY,"immediate recall of a pinned dictionary");
        InterestStore.Library removed=InterestStore.change(c,off,off.chosen,ids(),"en-party",null);
        check(removed.chosen.equals(off.chosen) && InterestStore.installedCount(c,"en")==expected[1]-1
                && InterestStore.installedCount(c,"zh")==expected[0],"scoped deletion");
        fail="";
        revision="regional";
        requests.clear();
        InterestStore.Library next=InterestStore.check(c);
        check(bodies()==0 && next.forLanguage("fr").attention.equals(ids("fr-groupe"))
                && next.forLanguage("en").attention.equals(ids("en-gbcraft"))
                && next.forLanguage("ja").attention.isEmpty(),"enabled and disabled update notices by language");
        check(!next.chosen.contains("zh-sf") && !next.catalog.installed.containsKey("zh-sf")
                && next.chosen.size()==removed.chosen.size()-1
                && next.chosen.contains("fr-groupe"),"withdraw one Chinese pack without fetching others");
        invalid(()->change(c,removed,removed.chosen,ids("fr-groupe")));
        InterestStore.Library updated=change(c,next,next.chosen,ids("fr-groupe","en-gbcraft"));
        check(bodies()==2 && updated.chosen.equals(next.chosen) && !updated.chosen.contains("en-gbcraft")
                && updated.forLanguage("fr").attention.isEmpty() && updated.forLanguage("en").attention.isEmpty(),
                "only selected updates fetched, disabled state retained");
        for (String key:ids("fr-groupe","en-gbcraft"))
            check(updated.catalog.installed.get(key).item.version==removed.catalog.installed.get(key).item.version+1,
                    "individual version "+key);
        revision="locales";
        invalid(()->InterestStore.check(c));
        System.out.println("PASS 1023 dictionaries, 486 bundles, 9 languages, old selection, offline controls and individual updates");
    }

    public static void main(String[] args) throws Exception {
        Path dir=Paths.get(args[0]);
        transport(dir);
        channel();
        persistence(app("app"),args);
        upgradePreview();
        languages(args);
        System.out.println("PASS "+checks+" interest dictionary assertions");
    }
}
