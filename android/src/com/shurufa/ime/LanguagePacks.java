package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Independent, opt-in channel. Chinese, English and their models do not depend on this store. */
final class LanguagePacks {
    static final String CHANNEL=Endpoints.LANGUAGE_CHANNEL;
    static final String BASE=Endpoints.BASE+"/prelude/languages/v1/"+CHANNEL+"/";
    private static final String FEED="beta".equals(CHANNEL) ? "" : CHANNEL+"_";
    static final ExecutorService IO = Executors.newSingleThreadExecutor();
    static final String REVISION = "language_revision";
    private static final String FORMAT = "PreludeLanguages1";
    private static volatile boolean attached;
    // The most recent signed decoder stays hot. One previous decoder can be
    // reclaimed by ART under memory pressure. Neither cache holds a session,
    // an editor, a Context, or the user's selection counts.
    private static Loaded loaded;
    private static java.lang.ref.SoftReference<Loaded> previous=new java.lang.ref.SoftReference<>(null);
    private static final Object cacheLock=new Object();
    private static volatile Index catalog;

    static final class Item {
        final String code, sha;
        final int version, minApp, size;
        Item(Map<String,Object> row,boolean english) throws IOException {
            code = OfficialWords.Manifest.str(row,"code");
            sha = OfficialWords.Manifest.str(row,"sha256");
            version = OfficialWords.Manifest.integer(row,"version");
            minApp = OfficialWords.Manifest.integer(row,"minApp");
            size = OfficialWords.Manifest.integer(row,"size");
            if ((english ? !"en".equals(code) || version<=EnglishArchive.BUILTIN || minApp<60 : !LanguageProfile.validCode(code))
                    || !sha.matches("[0-9a-f]{64}") || version < 1
                    || minApp < 1 || size < 1 || size > LanguageArchive.MAX_BYTES) throw new IOException("item");
        }
    }

    static final class Index {
        final Map<String,Item> packs = new LinkedHashMap<>();
        final Set<String> revoked = new HashSet<>();
        final int serial;
        final String envelope;
        final long expires;
        Index(byte[] bytes,long now) throws IOException { this(bytes,now,false); }

        @SuppressWarnings("unchecked")
        private Index(byte[] bytes,long now,boolean receipt) throws IOException {
            Map<String,Object> o = OfficialWords.Manifest.payload(bytes,LanguageSource.KEYS);
            envelope = new String(bytes,StandardCharsets.UTF_8);
            serial = OfficialWords.Manifest.integer(o,"serial");
            long issued = OfficialWords.Manifest.num(o,"issued");
            expires = OfficialWords.Manifest.num(o,"expires");
            // Only a receipt for the installed digest may cross release channels.
            // Cached offers and network responses must match this build.
            boolean channel=CHANNEL.equals(o.get("channel"))
                    || receipt && ("stable".equals(o.get("channel")) || "beta".equals(o.get("channel")));
            if (!FORMAT.equals(o.get("format")) || !channel || serial < 1
                    || issued < 0 || issued >= expires || expires-issued > 366*86400L
                    || now > 0 && (issued > now+86400 || expires <= now)) throw new IOException("catalog");
            if (!(o.get("revoked") instanceof List) || !(o.get("packs") instanceof List))
                throw new IOException("catalog fields");
            for (Object sha : (List<?>)o.get("revoked")) {
                if (!(sha instanceof String) || !((String)sha).matches("[0-9a-f]{64}"))
                    throw new IOException("revocation");
                revoked.add((String)sha);
            }
            for (Object v : (List<?>)o.get("packs")) {
                if (!(v instanceof Map)) throw new IOException("catalog item");
                Item i = new Item((Map<String,Object>)v,false);
                if (packs.put(i.code,i) != null || packs.size() > 48 || revoked.contains(i.sha))
                    throw new IOException("duplicate or revoked pack");
            }
            // Older apps reject reserved language codes in 'packs'. Keep the
            // optional English offer inside the same signed payload, alongside it.
            if (o.containsKey("english")) {
                Object v=o.get("english");
                if (!(v instanceof Map)) throw new IOException("English offer");
                Item i=new Item((Map<String,Object>)v,true);
                if (revoked.contains(i.sha)) throw new IOException("revoked English offer");
                packs.put(i.code,i);
            }
        }
    }

    private static final class Loaded {
        final String sha;
        final LanguageEngine engine;
        Loaded(String sha,LanguageEngine engine) { this.sha = sha; this.engine = engine; }
    }

    private static SharedPreferences state(Context c) {
        return c.getSharedPreferences("prelude_languages",Context.MODE_PRIVATE);
    }
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("settings",Context.MODE_PRIVATE);
    }
    private static File path(Context c, String sha) throws IOException {
        if (!sha.matches("[0-9a-f]{64}")) throw new IOException("hash");
        File dir = new File(c.getFilesDir(),"languages");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("directory");
        return new File(dir,sha+".plp");
    }
    private static String sha(Context c,String code) { return state(c).getString("active_"+code,""); }
    // Android XML preferences can indent a closing tag after a trailing line feed.
    // Keep the layout byte-for-byte intact, including its TSV delimiters.
    private static String storedLayout(SharedPreferences prefs,String code) throws IOException {
        String data=prefs.getString("layout_"+code,"");
        if (!data.startsWith("v1:")) return data.trim();
        if (data.length()>5500) throw new IOException("layout size");
        try {
            byte[] bytes=java.util.Base64.getDecoder().decode(data.substring(3));
            return new String(bytes,StandardCharsets.UTF_8);
        } catch (IllegalArgumentException bad) { throw new IOException("layout",bad); }
    }

    static int version(Context c,String code) {
        int v=state(c).getInt("installed_"+code,0);
        return "en".equals(code) ? Math.max(v,EnglishArchive.BUILTIN) : v;
    }

    static boolean downloadedEnglish(Context c) { return version(c,"en")>EnglishArchive.BUILTIN; }

    static String englishToken(Context c) {
        return downloadedEnglish(c) && !state(c).getBoolean("damaged_en",false) ? sha(c,"en") : "";
    }

    static void englishFailed(Context c,String digest) {
        // Serialized with updates. A failed load of a superseded revision
        // must never disable the new one.
        IO.execute(new Runnable() { public void run() {
            if (!digest.isEmpty() && digest.equals(englishToken(c))) {
                state(c).edit().putBoolean("damaged_en",true).apply();
                changed(c,"en");
            }
        } });
    }
    static Item available(String code) {
        Index ix=catalog;
        return ix==null || ix.expires<=System.currentTimeMillis()/1000 ? null : ix.packs.get(code);
    }

    // One signed revision covers the layout, dictionary and both models. Never offer
    // component-level updates that could mix vocabulary IDs with another model.
    enum Action { CHECK, INSTALL, UPDATE, APP, REPAIR, UNAVAILABLE }
    static long lastCheck(Context c) { return state(c).getLong(FEED+"checked",0); }

    static Action action(Context c,String code) {
        Item item=available(code);
        Index ix=catalog;
        boolean stored=version(c,code)>0;
        boolean english="en".equals(code);
        if (item==null && ix!=null && ix.expires>System.currentTimeMillis()/1000 && !english) return Action.UNAVAILABLE;
        if (item!=null && stored && item.version==version(c,code) && !item.sha.equals(sha(c,code)))
            return Action.UNAVAILABLE;
        if (item!=null && item.minApp>AppUpdate.installedVersion(c)) return Action.APP;
        if (!stored) return Action.INSTALL;
        if (!english && LanguageProfile.forCode(code).isEmpty()
                || state(c).getBoolean("damaged_"+code,false)) return Action.REPAIR;
        if (item!=null && item.version>version(c,code)) return Action.UPDATE;
        return Action.CHECK;
    }

    static boolean attention(Context c,String code) {
        if (version(c,code)==0) return false;
        Action next=action(c,code);
        return next==Action.UPDATE || next==Action.APP || next==Action.REPAIR;
    }

    // Called on IO for an explicit inventory check. No deletion or automatic repair.
    // In particular, recovery must preserve custom layouts and local selection counts.
    static void verifyInstalled(Context c) throws IOException {
        SharedPreferences s=state(c);
        SharedPreferences.Editor result=s.edit();
        for (String code:codes()) if (version(c,code)>0) {
            try {
                LanguageArchive pack=read(c,code);
                if (!pack.layout.equals(storedLayout(s,code))) throw new IOException("layout metadata");
                result.remove("damaged_"+code);
            } catch (IOException | RuntimeException bad) {
                invalidate(code);
                result.putBoolean("damaged_"+code,true);
            }
        }
        boolean wasDamaged=s.getBoolean("damaged_en",false);
        if (downloadedEnglish(c)) {
            try {
                EnglishArchive pack=readEnglish(c,sha(c,"en"));
                if (wasDamaged) pack.verify(); else pack.validateText();
                result.remove("damaged_en");
            } catch (IOException | RuntimeException | LinkageError bad) {
                result.putBoolean("damaged_en",true);
            }
        }
        UpdateChecks.save(result);
        if (wasDamaged!=s.getBoolean("damaged_en",false)) changed(c,"en");
    }

    /** Invoked on IO when a language picker opens. No network or automatic downloads. */
    static boolean restore(Context context) {
        if (catalog!=null) return false;
        SharedPreferences s=state(context);
        String stored=s.getString(FEED+"catalog","");
        if (stored.isEmpty()) return false;
        try {
            Index cached=new Index(stored.getBytes(StandardCharsets.UTF_8),System.currentTimeMillis()/1000);
            if (cached.serial!=s.getInt(FEED+"serial",0)) return false;
            Set<String> withdrawn=UpdateChecks.revoked(s);
            for (Item item:cached.packs.values()) {
                if (withdrawn.contains(item.sha) || !item.sha.equals(s.getString(FEED+"known_"+item.code,""))
                        || item.version!=s.getInt(FEED+"max_"+item.code,0)) return false;
            }
            catalog=cached;
            return true;
        } catch (IOException | RuntimeException bad) { return false; }
    }

    /** Synchronous bootstrap reads only installed layout metadata. Large files are verified off the UI thread. */
    static void attach(Context c) {
        if (attached) return;
        synchronized (LanguagePacks.class) {
            if (attached) return;
            SharedPreferences s = state(c);
            Set<String> revoked = UpdateChecks.revoked(s);
            for (String key : new java.util.TreeSet<>(s.getAll().keySet())) {
                if (!key.startsWith("active_")) continue;
                String code = key.substring(7);
                if (!LanguageProfile.validCode(code)) continue;
                try {
                    String digest = sha(c,code);
                    if (!revoked.contains(digest) && path(c,digest).isFile()
                            && version(c,code) > 0) {
                        LanguageProfile.register(code,LanguageProfile.parse(code,storedLayout(s,code)));
                    }
                } catch (IOException ignored) { /* Reinstall is offered for missing or invalid local files. */ }
            }
            attached = true;
        }
    }

    static void prepare(Context c) {
        attach(c);
        InputChoices.bootstrap(prefs(c));
    }

    static Set<String> codes() {
        java.util.LinkedHashSet<String> codes=new java.util.LinkedHashSet<>(java.util.Arrays.asList(LanguageProfile.FIRST));
        Index ix=catalog;
        if (ix!=null && ix.expires>System.currentTimeMillis()/1000) codes.addAll(ix.packs.keySet());
        for (LanguageProfile p:LanguageProfile.all()) codes.add(p.code);
        codes.remove("en"); // Native English already has a permanent row and layout.
        return codes;
    }

    static String preferred(Context c,String code) {
        if (InputChoices.managed(prefs(c))) return InputChoices.preferred(prefs(c),code);
        List<LanguageProfile> profiles = LanguageProfile.forCode(code);
        String mode = prefs(c).getString("preferred_"+code,"");
        for (LanguageProfile p : profiles) if (mode.equals(p.mode)) return mode;
        return profiles.isEmpty() ? "" : profiles.get(0).mode;
    }

    static String chineseMode(Context c) {
        if (InputChoices.managed(prefs(c))) return InputChoices.preferred(prefs(c),"zh");
        String saved=prefs(c).getString("last_chinese","qwerty");
        for (String id:KeyboardLayout.MODES) if (id.equals(saved) && !id.equals("english")) return id;
        return "qwerty";
    }

    static String mode(Context c) {
        attach(c);
        if (InputChoices.managed(prefs(c))) {
            String active=InputChoices.primary(prefs(c));
            if (active.equals("english")) {
                String last=prefs(c).getString("mode","");
                if (InputChoices.enabled(prefs(c),last)) return last;
            }
            return active;
        }
        String requested = prefs(c).getString("mode","qwerty");
        if (!requested.startsWith("ext.") || LanguageProfile.get(requested)!=null) return requested;
        String[] parts=requested.split("\\.",-1);
        String replacement=parts.length==3 && LanguageProfile.validCode(parts[1]) ? preferred(c,parts[1]) : "";
        return replacement.isEmpty() ? chineseMode(c) : replacement;
    }

    static void select(Context c,LanguageProfile p) {
        if (LanguageProfile.get(p.mode) == null) return;
        if (InputChoices.managed(prefs(c))) { InputChoices.activate(prefs(c),p.mode); return; }
        SharedPreferences.Editor e=prefs(c).edit();
        String prior=mode(c);
        if (!prior.startsWith("ext.") && !prior.equals("english")) e.putString("last_chinese",prior);
        e.putBoolean("start_english",false).putString("preferred_"+p.code,p.mode).putString("mode",p.mode).apply();
    }

    private static void changed(Context c,String code) {
        SharedPreferences p = prefs(c);
        String current = p.getString("mode","qwerty");
        SharedPreferences.Editor e=p.edit();
        if (!InputChoices.managed(p) && current.startsWith("ext."+code+".") && LanguageProfile.get(current)==null) {
            String alternative = preferred(c,code);
            e.putString("mode",alternative.isEmpty() ? chineseMode(c) : alternative);
        }
        e.putInt(REVISION,p.getInt(REVISION,0)+1).apply();
    }

    // Serialize catalog acceptance, installs, and removals on IO. Network calls never hold the inference lock.
    static Index check(Context c) throws IOException {
        Index next = new Index(LanguageSource.read(c,"manifest.json",OfficialWords.Manifest.MAX,null),System.currentTimeMillis()/1000);
        SharedPreferences s = state(c);
        int prior=s.getInt(FEED+"serial",0);
        if (next.serial < prior || (next.serial==prior && !next.envelope.equals(s.getString(FEED+"catalog",""))))
            throw new IOException("catalog rollback");
        Set<String> rev = UpdateChecks.revoked(s);
        rev.addAll(next.revoked);
        SharedPreferences.Editor changes = s.edit().putInt(FEED+"serial",next.serial).putString(FEED+"catalog",next.envelope);
        for (Item i : next.packs.values()) {
            int highest=s.getInt(FEED+"max_"+i.code,0);
            if (rev.contains(i.sha) || i.version < highest
                    || i.version==highest && !i.sha.equals(s.getString(FEED+"known_"+i.code,"")))
                throw new IOException("pack rollback");
            changes.putInt(FEED+"max_"+i.code,i.version).putString(FEED+"known_"+i.code,i.sha);
        }
        UpdateChecks.save(changes.putString("revoked",String.join(",",rev)).putLong(FEED+"checked",System.currentTimeMillis()));
        catalog = next;
        for (String key : s.getAll().keySet()) {
            if (key.startsWith("active_") && rev.contains(s.getString(key,""))) remove(c,key.substring(7));
        }
        return next;
    }

    static void install(Context c,String code) throws IOException { install(c,code,null); }

    static void install(Context c, String code,OfficialWords.Progress callback) throws IOException {
        Index index = check(c);
        Item item = index.packs.get(code);
        if (item==null || item.minApp>AppUpdate.installedVersion(c) || item.version<version(c,code)
                || item.version==version(c,code) && !item.sha.equals(sha(c,code)))
            throw new IOException("unsupported");
        byte[] bytes = LanguageSource.read(c,item.sha+".plp",item.size,callback);
        if (bytes.length != item.size) throw new IOException("short pack");
        LanguageArchive pack=null;
        if ("en".equals(code)) {
            new EnglishArchive(assets(c),item.version,item.sha,bytes).verify();
        } else {
            pack=new LanguageArchive(code,item.version,item.sha,bytes);
            new LanguageEngine(pack);
        }
        if (index != catalog || System.currentTimeMillis()/1000 >= index.expires) throw new IOException("stale");
        File file = path(c,item.sha);
        File temp = File.createTempFile("language-", ".part",file.getParentFile());
        String old = sha(c,code);
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes); out.getFD().sync();
            }
            if (!temp.renameTo(file)) throw new IOException("install");
            SharedPreferences.Editor edit=state(c).edit().putString("active_"+code,item.sha)
                    .putString("signed_"+code,index.envelope)
                    .remove("damaged_"+code).putInt("installed_"+code,item.version);
            if (pack!=null) edit.putString("layout_"+code,"v1:"+java.util.Base64.getEncoder()
                    .encodeToString(pack.layout.getBytes(StandardCharsets.UTF_8)));
            UpdateChecks.save(edit);
        } finally { if (temp.exists()) temp.delete(); }
        invalidate(code);
        if (pack!=null) LanguageProfile.register(code,pack.profiles);
        changed(c,code);
        if (!old.isEmpty() && !old.equals(item.sha)) path(c,old).delete();
    }

    static void remove(Context c,String code) throws IOException {
        if (!"en".equals(code) && !LanguageProfile.validCode(code)) throw new IOException("code");
        String digest = sha(c,code);
        UpdateChecks.save(state(c).edit().remove("active_"+code).remove("signed_"+code)
                .remove("damaged_"+code).remove("installed_"+code).remove("layout_"+code));
        invalidate(code);
        if (!"en".equals(code)) {
            InputChoices.forget(prefs(c),code);
            PredictionPrefs.clearPack(prefs(c),code);
            ExpressionHistory.clear(prefs(c),code);
            LanguageProfile.register(code,Collections.<LanguageProfile>emptyList());
        }
        changed(c,code);
        if (!digest.isEmpty()) path(c,digest).delete();
    }

    static void invalidate(String code) {
        synchronized (cacheLock) {
            if (loaded!=null && loaded.engine.code.equals(code)) loaded=null;
            Loaded last=previous.get();
            if (last!=null && last.engine.code.equals(code)) previous.clear();
        }
    }

    static void trim() {
        synchronized (cacheLock) {
            previous.clear();
            loaded=null;
        }
    }

    private static boolean matches(Loaded item,String code,String digest) {
        return item!=null && item.sha.equals(digest) && item.engine.code.equals(code);
    }

    private static LanguageEngine remember(Loaded item) {
        Runtime vm=Runtime.getRuntime();
        boolean room=vm.maxMemory()>=(160L<<20) && vm.maxMemory()-vm.totalMemory()+vm.freeMemory()>=(48L<<20);
        previous=new java.lang.ref.SoftReference<>(room ? loaded : null);
        loaded=item;
        return item.engine;
    }

    static LanguageArchive read(Context c,String code) throws IOException {
        String digest=sha(c,code);
        int v=version(c,code);
        return new LanguageArchive(code,v,digest,readBytes(c,code,v,digest));
    }

    static EnglishArchive.Assets assets(final Context c) {
        return new EnglishArchive.Assets() {
            public java.io.InputStream open(String name) throws IOException { return c.getAssets().open(name); }
        };
    }

    static EnglishArchive readEnglish(Context c,String digest) throws IOException {
        int v=version(c,"en");
        return new EnglishArchive(assets(c),v,digest,readBytes(c,"en",v,digest));
    }

    private static byte[] readBytes(Context c,String code,int v,String digest) throws IOException {
        if (digest.isEmpty() || UpdateChecks.revoked(state(c)).contains(digest)) throw new IOException("removed");
        // Offline installations remain usable after the download window expires.
        String signed=state(c).getString("signed_"+code,"");
        Item item=new Index(signed.getBytes(StandardCharsets.UTF_8),0,true).packs.get(code);
        if (item==null || !digest.equals(item.sha) || item.version!=v
                || item.minApp>AppUpdate.installedVersion(c)) throw new IOException("installed metadata");
        File file=path(c,digest);
        if (file.length()!=item.size) throw new IOException("installed size");
        byte[] bytes=new byte[item.size];
        try (java.io.DataInputStream in=new java.io.DataInputStream(new FileInputStream(file))) {
            in.readFully(bytes);
            if (in.read()!=-1) throw new IOException("installed trailing data");
        }
        return bytes;
    }

    static LanguageEngine engine(Context c,String code) throws IOException {
        String digest=sha(c,code);
        if (digest.isEmpty() || state(c).getBoolean("damaged_"+code,false)) throw new IOException("unavailable");
        synchronized (cacheLock) {
            if (matches(loaded,code,digest)) return loaded.engine;
            Loaded last=previous.get();
            if (matches(last,code,digest)) return remember(last);
            previous.clear();
        }
        // Hashing, decompression and indexing must not block installation,
        // revocation, UI work or an already cached decoder in another thread.
        LanguageEngine engine=new LanguageEngine(read(c,code));
        synchronized (cacheLock) {
            if (!digest.equals(sha(c,code)) || state(c).getBoolean("damaged_"+code,false))
                throw new IOException("replaced");
            if (matches(loaded,code,digest)) return loaded.engine;
            return remember(new Loaded(digest,engine));
        }
    }
}
