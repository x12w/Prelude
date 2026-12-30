package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.shurufa.ime.InterestCatalog.*;
import static com.shurufa.ime.OfficialWords.Manifest;

/** One writer for directory checks, downloads and local changes. A signed
 * directory is shared by all files installed from the same release. No
 * network operation holds an IME lock. Cold start only opens enabled files. */
final class InterestStore {
    static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private static final String CHANNEL=Endpoints.LANGUAGE_CHANNEL;
    private static final String FEED=CHANNEL+"_";
    static final String CHOSEN="zh_interest_packs", FILES="zh_interest_files";
    static final String AUTO="check_interest_catalog";
    private static final String ATTENTION="attention";
    private static final long DAY=86400000L;

    interface Progress { boolean step(int done,int total); }
    static final class Changed extends IOException { }
    static final class Cancelled extends IOException { }
    static final class Incompatible extends IOException { }
    static final class Unlisted extends IOException { }

    private static SharedPreferences settings(Context c) { return c.getSharedPreferences("settings",Context.MODE_PRIVATE); }
    private static SharedPreferences state(Context c) { return c.getSharedPreferences("interest_updates",Context.MODE_PRIVATE); }
    static long checked(Context c) { return state(c).getLong(FEED+"checked",0); }
    static int attention(Context c) { return state(c).getInt(FEED+ATTENTION,0); }
    static Set<String> idsFor(Iterable<String> ids,String code) {
        Set<String> result=new LinkedHashSet<>();
        for (String id:ids) if (!id.isEmpty() && languageOf(id).equals(code)) result.add(id);
        return result;
    }
    static int attention(Context c,String code) {
        return idsFor(java.util.Arrays.asList(state(c).getString(FEED+"affected","").split(" ")),code).size();
    }
    static boolean any(Context c) {
        return !settings(c).getString(FILES,"").isEmpty() || !settings(c).getString(CHOSEN,"").isEmpty();
    }
    static boolean autoDue(Context c) {
        long last=Math.max(checked(c),state(c).getLong(FEED+"attempt",0));
        return InterestSource.available() && settings(c).getBoolean(AUTO,false) && !settings(c).getString(FILES,"").isEmpty()
                && System.currentTimeMillis()-last>=DAY && !UpdateChecks.metered(c);
    }

    private static File dir(Context c) { return new File(c.getFilesDir(),"interests"); }
    private static File path(Context c,String hash,String suffix) throws IOException {
        require(sha(hash),"Interest file name");
        return new File(dir(c),hash+suffix);
    }
    private static byte[] read(File file,int limit) throws IOException {
        require(file.isFile() && file.length()<=limit,"Interest file");
        try (FileInputStream in=new FileInputStream(file)) { return WordPack.readBytes(in); }
    }
    private static void write(File dest,byte[] bytes) throws IOException {
        File directory=dest.getParentFile();
        require(directory.isDirectory() || directory.mkdirs(),"Interest directory");
        File temp=File.createTempFile("interest-", ".part",directory);
        try {
            try (FileOutputStream out=new FileOutputStream(temp)) {
                out.write(bytes);
                out.getFD().sync();
            }
            require(temp.renameTo(dest),"Interest install");
        } finally { temp.delete(); }
    }

    static final class Feed {
        final int serial,size,minApp;
        final String receipt,index,locales;
        final int localesSize;
        final Set<String> revoked=new LinkedHashSet<>();
        final long expires;
        Directory directory;

        Feed(byte[] raw,boolean installed) throws IOException {
            Map<String,Object> doc=Manifest.payload(raw,InterestSource.KEYS);
            String channel=Manifest.str(doc,"channel");
            require("PreludeInterests1".equals(doc.get("format")) && (CHANNEL.equals(channel)
                    || installed && ("beta".equals(channel) || "stable".equals(channel))),"Interest channel");
            receipt=WordPack.sha256(raw);
            serial=Manifest.integer(doc,"serial");
            minApp=Manifest.integer(doc,"minApp");
            long issued=Manifest.num(doc,"issued");
            expires=Manifest.num(doc,"expires");
            size=Manifest.integer(doc,"size");
            index=Manifest.str(doc,"sha256");
            require(serial>0 && minApp>0 && issued>0 && expires>issued && expires-issued<=366L*86400
                    && (installed || issued<=System.currentTimeMillis()/1000+86400)
                    && size>0 && size<=MAX_INDEX && sha(index),"Interest manifest");
            if (doc.containsKey("localesSha256") || doc.containsKey("localesSize")) {
                locales=Manifest.str(doc,"localesSha256");
                localesSize=Manifest.integer(doc,"localesSize");
                require(sha(locales) && !locales.equals(index) && localesSize>0 && localesSize<=MAX_LOCALES,
                        "Locale catalog header");
            } else { locales=null; localesSize=0; }
            Object denied=doc.get("revoked");
            require(denied instanceof List && ((List<?>)denied).size()<=400,"Interest revocations");
            for (Object value:(List<?>)denied) {
                require(value instanceof String && sha((String)value),"Interest revocation");
                revoked.add((String)value);
            }
        }

        void attach(byte[] bytes,byte[] extra) throws IOException {
            require(bytes.length==size && index.equals(WordPack.sha256(bytes)),"Interest directory checksum");
            directory=new Directory(bytes);
            if (locales!=null) {
                require(extra!=null && extra.length==localesSize && locales.equals(WordPack.sha256(extra)),
                        "Locale directory checksum");
                directory.append(new Directory(extra,true));
            }
            for (Item item:directory.items.values()) require(!revoked.contains(item.sha),"Revoked offer");
        }
    }

    // An installed receipt can outlive an offer. The IME never treats it as a download grant.
    private static Feed receipt(Context c,String hash,boolean installed) throws IOException {
        Feed f=new Feed(read(path(c,hash,".sig"),Manifest.MAX),installed);
        require(hash.equals(f.receipt),"Receipt hash");
        f.attach(read(path(c,f.index,".catalog"),f.size),
                f.locales==null ? null : read(path(c,f.locales,".catalog"),f.localesSize));
        return f;
    }

    private static Directory bundled(Context c,Feed current) throws IOException {
        byte[] base,extra=null;
        try (InputStream in=c.getAssets().open("interests/catalog.tsv")) {
            base=WordPack.readBytes(in);
        }
        try (InputStream in=c.getAssets().open("interests/locales.tsv")) {
            extra=WordPack.readBytes(in);
        } catch (java.io.FileNotFoundException legacy) { /* Legacy or minimal build. */ }
        if (current!=null && current.index.equals(WordPack.sha256(base))
                && (extra==null || WordPack.sha256(extra).equals(current.locales))) return current.directory;
        Directory index=new Directory(base);
        if (extra!=null) index.append(new Directory(extra,true));
        return index;
    }

    // After an app upgrade a cached multilingual directory can predate the
    // bundled catalog. Only add previews from a demonstrably newer superset.
    // Never mutate the signed directory used for downloads or local receipts.
    private static Directory offers(Context c,Feed current) throws IOException {
        if (current==null) return bundled(c,null);
        Directory live=current.directory;
        try {
            Directory seed=bundled(c,current);
            if (seed.items.size()<=live.items.size()) return live;
            boolean newer=current.locales==null;
            for (Item available:live.items.values()) {
                Item sample=seed.items.get(available.id);
                if (sample==null || !sample.locale.equals(available.locale) || sample.version<available.version
                        || sample.version==available.version && !sample.sha.equals(available.sha)) return live;
                if (sample.version>available.version) newer=true;
            }
            if (!newer) return live;
            SharedPreferences history=state(c);
            Set<String> revoked=UpdateChecks.revoked(history);
            Directory samples=new Directory();
            for (Item item:seed.items.values()) {
                if (live.items.containsKey(item.id) || live.groups.containsKey(item.id) || revoked.contains(item.sha)
                        || history.getInt(FEED+"max_"+item.id,0)>0) continue;
                samples.items.put(item.id,item);
                samples.previews.add(item.id);
            }
            Directory view=new Directory();
            view.append(live);
            view.append(samples);
            for (String[] row:seed.groups.values()) {
                if (view.groups.containsKey(row[0]) || view.items.containsKey(row[0])) continue;
                // A new bundle may simply regroup existing signed packs.
                // Omit incomplete groups, never silently change their membership.
                List<String> members=java.util.Arrays.asList(row[2].split(" "));
                if (view.items.keySet().containsAll(members)) view.groups.put(row[0],row);
            }
            return view;
        } catch (IOException invalidSeed) {
            // The optional APK preview must not block a verified catalog.
            return live;
        }
    }

    private static final class Ref {
        final String id,digest,receipt;
        final int version;
        Ref(String id,int version,String digest,String receipt) {
            this.id=id; this.version=version; this.digest=digest; this.receipt=receipt;
        }
        String line() { return id+" "+version+" "+digest+" "+receipt; }
    }

    private static Map<String,Ref> refs(String encoded) {
        Map<String,Ref> refs=new LinkedHashMap<>();
        if (encoded.isEmpty()) return refs;
        for (String line:encoded.split("\n")) {
            String[] fields=line.split(" ",-1);
            if (fields.length!=4 || !id(fields[0]) || !sha(fields[2]) || !sha(fields[3])) continue;
            try {
                int version=Integer.parseInt(fields[1]);
                if (version>0) refs.put(fields[0],new Ref(fields[0],version,fields[2],fields[3]));
            } catch (NumberFormatException ignored) { }
        }
        return refs;
    }

    private static String encode(Map<String,Ref> refs) {
        StringBuilder text=new StringBuilder();
        for (Ref ref:refs.values()) text.append(ref.line()).append('\n');
        return text.toString();
    }

    static int installedCount(Context c) { return refs(settings(c).getString(FILES,"")).size(); }
    static int installedCount(SharedPreferences preferences,String code) {
        return idsFor(refs(preferences.getString(FILES,"")).keySet(),code).size();
    }
    static int installedCount(Context c,String code) {
        return installedCount(settings(c),code);
    }
    static int pending(Context c,String code) {
        Set<String> wanted=idsFor(PredictionUpdates.chosenInterests(c),code);
        wanted.removeAll(refs(settings(c).getString(FILES,"")).keySet());
        return wanted.size();
    }
    static int pending(Context c) {
        Set<String> wanted=PredictionUpdates.chosenInterests(c);
        wanted.removeAll(refs(settings(c).getString(FILES,"")).keySet());
        return wanted.size();
    }

    private static Map<String,Content> load(Context c,Map<String,Ref> refs,Set<String> only,
            Map<String,Feed> receipts,Set<String> broken) {
        Set<String> revoked=UpdateChecks.revoked(state(c));
        Map<String,Content> bodies=new LinkedHashMap<>();
        int bytes=0,words=0;
        for (Ref ref:refs.values()) {
            if (only!=null && !only.contains(ref.id)) continue;
            try {
                require(!revoked.contains(ref.digest),"Revoked interest file");
                Feed saved=receipts.get(ref.receipt);
                if (saved==null) {
                    saved=receipt(c,ref.receipt,true);
                    receipts.put(ref.receipt,saved);
                }
                Item item=saved.directory.items.get(ref.id);
                require(item!=null && item.sha.equals(ref.digest) && ref.version==item.version,"Interest receipt");
                require(bytes+item.size<=MAX_BYTES && words+item.count<=MAX_WORDS && bodies.size()<MAX_PACKS,
                        "Installed vocabulary limit");
                Content content=new Content(item,read(path(c,item.sha,".pdi"),item.size));
                bodies.put(item.id,content);
                bytes+=item.size;
                words+=item.count;
            } catch (IOException | RuntimeException bad) {
                // Damage is isolated to this binding, never to another domain or personal words.
                broken.add(ref.id);
            }
        }
        return bodies;
    }

    static Selection selected(Context c,Set<String> ids) {
        if (ids.isEmpty()) return Selection.NONE;
        Map<String,Ref> records=refs(settings(c).getString(FILES,""));
        return InterestCatalog.selection(load(c,records,ids,new HashMap<String,Feed>(),new HashSet<String>()),ids);
    }

    /** A snapshot binds the UI draft to exactly the installed revisions it showed. */
    static final class Library {
        final String files;
        final Set<String> chosen;
        final InterestCatalog catalog;
        Library(Context c,Feed current) throws IOException {
            this(c,current,settings(c).getString(FILES,""),PredictionUpdates.chosenInterests(c));
        }

        Library(Context c,Feed current,String files,Set<String> chosen) throws IOException {
            this.files=files;
            this.chosen=chosen;
            Map<String,Feed> receipts=new HashMap<>();
            if (current!=null) receipts.put(current.receipt,current);
            Set<String> damaged=new HashSet<>();
            Map<String,Content> bodies=load(c,refs(files),null,receipts,damaged);
            catalog=new InterestCatalog(offers(c,current),bodies,damaged);
        }

        InterestCatalog forLanguage(String code) {
            return new InterestCatalog(catalog,code);
        }

        Set<String> replacing(String code,Set<String> desired) throws IOException {
            require(idsFor(desired,code).size()==desired.size(),"Selection language mismatch");
            Set<String> merged=new LinkedHashSet<>(chosen);
            merged.removeAll(idsFor(chosen,code));
            merged.addAll(desired);
            return merged;
        }

        void ensureCurrent(Context c) throws IOException {
            if (!files.equals(settings(c).getString(FILES,"")) || !chosen.equals(PredictionUpdates.chosenInterests(c)))
                throw new Changed();
        }
    }

    private static Feed cached(Context c) {
        SharedPreferences s=state(c);
        try {
            String hash=s.getString(FEED+"receipt","");
            if (!hash.isEmpty()) {
                Feed cached=receipt(c,hash,false);
                if (cached.serial==s.getInt(FEED+"serial",0)) return cached;
            }
        } catch (IOException | RuntimeException ignored) { } // The APK seed remains available offline.
        return null;
    }

    static Library browse(Context c) throws IOException {
        Library lib=new Library(c,cached(c));
        attention(c,lib);
        return lib;
    }

    private static void attention(Context c,Library lib) {
        int count=lib.catalog.attention.size();
        String affected=String.join(" ",lib.catalog.attention);
        if (count!=attention(c) || !state(c).getString(FEED+"affected","").equals(affected))
            state(c).edit().putInt(FEED+ATTENTION,count).putString(FEED+"affected",affected).apply();
    }

    static Library check(Context c) throws IOException {
        Feed feed=fetch(c);
        Library lib=new Library(c,feed);
        // Recheck even disabled files. A damaged enabled dictionary must no
        // longer be in the live decoder; unrelated dictionaries stay active.
        PredictionUpdates.publishInterests(c,lib.catalog.selection(lib.chosen),false);
        attention(c,lib);
        cleanup(c);
        return lib;
    }

    private static byte[] verifiedIndex(Context c,String sha,int size) throws IOException {
        File local=path(c,sha,".catalog");
        if (local.isFile()) try {
            byte[] cached=read(local,size);
            if (cached.length==size && sha.equals(WordPack.sha256(cached))) return cached;
        } catch (IOException ignored) { }
        byte[] bytes=InterestSource.read(c,sha+".catalog",size);
        require(bytes.length==size && sha.equals(WordPack.sha256(bytes)),"Catalog checksum");
        write(local,bytes);
        return bytes;
    }

    private static Feed fetch(Context c) throws IOException {
        SharedPreferences s=state(c);
        s.edit().putLong(FEED+"attempt",System.currentTimeMillis()).apply();
        byte[] raw=InterestSource.read(c,"manifest.json",Manifest.MAX);
        Feed f=new Feed(raw,false);
        int highest=s.getInt(FEED+"serial",0);
        require(f.serial>highest || f.serial==highest && f.receipt.equals(s.getString(FEED+"receipt","")),
                "Catalog rollback");
        require(f.expires>System.currentTimeMillis()/1000,"Expired directory");
        Set<String> withdrawn=UpdateChecks.revoked(s);
        try {
            if (withdrawn.addAll(f.revoked))
                UpdateChecks.save(s.edit().putString("revoked",String.join(",",withdrawn)));
        } finally {
            revoke(c,withdrawn);
        }
        if (f.minApp>AppUpdate.installedVersion(c)) throw new Incompatible();
        f.attach(verifiedIndex(c,f.index,f.size),
                f.locales==null ? null : verifiedIndex(c,f.locales,f.localesSize));
        require(f.locales!=null || !s.getBoolean(FEED+"extended",false),"Missing locale catalog");
        SharedPreferences.Editor edit=s.edit();
        if (f.locales!=null) edit.putBoolean(FEED+"extended",true);
        for (Item offer:f.directory.items.values()) {
            String region=s.getString(FEED+"locale_"+offer.id,offer.locale);
            require(region.equals(offer.locale),"Changed dictionary scope");
            edit.putString(FEED+"locale_"+offer.id,offer.locale);
            int prior=s.getInt(FEED+"max_"+offer.id,0);
            require(!withdrawn.contains(offer.sha) && (offer.version>prior || offer.version==prior
                    && offer.sha.equals(s.getString(FEED+"known_"+offer.id,""))),"Dictionary rollback");
            edit.putInt(FEED+"max_"+offer.id,offer.version).putString(FEED+"known_"+offer.id,offer.sha);
        }
        require(f.expires>System.currentTimeMillis()/1000,"Expired directory");
        write(path(c,f.receipt,".sig"),raw);
        // A failed commit changes SharedPreferences in memory too. Keep the previous
        // successfully checked directory while retaining the verified version floors.
        String previous=s.getString(FEED+"receipt","");
        long checked=checked(c);
        if (!edit.putString(FEED+"receipt",f.receipt).putInt(FEED+"serial",f.serial)
                .putLong(FEED+"checked",System.currentTimeMillis()).commit()) {
            s.edit().putString(FEED+"receipt",previous).putInt(FEED+"serial",highest)
                    .putLong(FEED+"checked",checked).apply();
            cleanup(c);
            throw new IOException("Interest directory settings");
        }
        return f;
    }

    private static void revoke(Context c,Set<String> withdrawn) throws IOException {
        if (withdrawn.isEmpty()) return;
        String files=settings(c).getString(FILES,"");
        Map<String,Ref> refs=refs(files);
        Set<String> selected=PredictionUpdates.chosenInterests(c);
        boolean removed=false;
        for (Ref ref:new java.util.ArrayList<>(refs.values())) if (withdrawn.contains(ref.digest)) {
            refs.remove(ref.id);
            selected.remove(ref.id);
            removed=true;
        }
        if (removed) {
            Selection safe=InterestCatalog.selection(load(c,refs,selected,new HashMap<String,Feed>(),
                    new HashSet<String>()),selected);
            try {
                persist(c,encode(refs),selected);
            } finally {
                PredictionUpdates.publishInterests(c,safe,true);
            }
            cleanup(c);
        }
    }

    private static void persist(Context c,String encoded,Set<String> chosen) throws IOException {
        SharedPreferences p=settings(c);
        String old=p.getString(CHOSEN,""), files=p.getString(FILES,"");
        if (!p.edit().putString(CHOSEN,String.join(" ",chosen)).putString(FILES,encoded).commit()) {
            // Android changes its memory map before a failed commit returns.
            p.edit().putString(CHOSEN,old).putString(FILES,files).apply();
            throw new IOException("Interest settings");
        }
    }

    private static void step(Progress progress,int n,int total) throws Cancelled {
        if (progress!=null && !progress.step(n,total)) throw new Cancelled();
    }

    /** Enable/disable/delete without network. Only the explicitly confirmed
     * fetch set can enter the network path. A batch commits all bindings once. */
    static Library change(Context c,Library shown,Set<String> wanted,Set<String> fetch,
            String delete,Progress progress) throws IOException {
        shown.ensureCurrent(c);
        require(shown.catalog.packs.keySet().containsAll(wanted)
                && shown.catalog.packs.keySet().containsAll(fetch),"Unknown dictionary");
        Map<String,Ref> bindings=refs(shown.files);
        if (delete!=null) {
            require(!wanted.contains(delete) && fetch.isEmpty() && bindings.remove(delete)!=null,"Unknown download");
        }
        for (String id:wanted) require(shown.chosen.contains(id) || bindings.containsKey(id) || fetch.contains(id),
                "Missing download");
        Feed feed=null;
        try {
            if (!fetch.isEmpty()) {
                step(progress,0,fetch.size());
                feed=fetch(c);
                shown.ensureCurrent(c);
                // If the server has changed the version or size since preview,
                // show it and ask for the user's new selection before downloading.
                for (String id:fetch) {
                    Item item=feed.directory.items.get(id), offered=shown.catalog.packs.get(id).offer;
                    // Distinguish a new seed entry from a previously signed
                    // listing that has disappeared since the picker was opened.
                    if (item==null && state(c).getInt(FEED+"max_"+id,0)==0) throw new Unlisted();
                    if (item==null || offered==null || !item.sha.equals(offered.sha)) throw new Changed();
                    Ref old=bindings.get(id);
                    require(old==null || item.version>old.version || item.version==old.version && old.digest.equals(item.sha),
                            "Installed version rollback");
                }
                int n=0;
                for (String id:fetch) {
                    step(progress,n,fetch.size());
                    Item item=feed.directory.items.get(id);
                    byte[] bytes=InterestSource.read(c,item.sha+".pdi",item.size);
                    new Content(item,bytes);
                    write(path(c,item.sha,".pdi"),bytes);
                    bindings.put(id,new Ref(id,item.version,item.sha,feed.receipt));
                    n++;
                }
            }
            shown.ensureCurrent(c);
            // Use catalog order even when a group was tapped in reverse order.
            Map<String,Ref> ordered=new LinkedHashMap<>();
            Set<String> chosen=new LinkedHashSet<>();
            Feed current=feed!=null ? feed : cached(c);
            Set<String> order=new LinkedHashSet<>();
            if (current!=null) order.addAll(current.directory.items.keySet());
            order.addAll(shown.catalog.packs.keySet());
            order.addAll(bindings.keySet());
            for (String id:order) {
                if (bindings.containsKey(id)) ordered.put(id,bindings.get(id));
                if (wanted.contains(id)) chosen.add(id);
            }
            // Build the return value before committing. Rechecking files or reopening the
            // catalog after a successful commit could incorrectly report a failed update.
            Library result=new Library(c,current,encode(ordered),chosen);
            Map<String,Content> data=result.catalog.installed;
            require(data.keySet().containsAll(fetch),"Downloaded file verification");
            for (String id:chosen) require(shown.chosen.contains(id) || data.containsKey(id),"Damaged dictionary");
            Selection next=InterestCatalog.selection(data,chosen);
            if (feed!=null) {
                require(feed.expires>System.currentTimeMillis()/1000,"Expired directory");
                step(progress,fetch.size(),fetch.size());
            }
            persist(c,result.files,chosen);
            PredictionUpdates.publishInterests(c,next,false);
            attention(c,result);
            return result;
        } finally {
            cleanup(c);
        }
    }

    private static void cleanup(Context c) {
        File[] files=dir(c).listFiles();
        if (files==null) return;
        Set<String> keep=new HashSet<>();
        Set<String> receipts=new HashSet<>();
        for (Ref ref:refs(settings(c).getString(FILES,"")).values()) {
            keep.add(ref.digest+".pdi");
            receipts.add(ref.receipt);
        }
        for (String ch:new String[]{"stable","beta"}) {
            String hash=state(c).getString(ch+"_receipt","");
            if (!hash.isEmpty()) receipts.add(hash);
        }
        for (String hash:receipts) {
            keep.add(hash+".sig");
            try {
                Feed f=new Feed(read(path(c,hash,".sig"),Manifest.MAX),true);
                keep.add(f.index+".catalog");
                if (f.locales!=null) keep.add(f.locales+".catalog");
            } catch (IOException ignored) { }
        }
        for (File file:files) {
            String name=file.getName();
            if (!keep.contains(name) && (name.endsWith(".part") || name.endsWith(".pdi")
                    || name.endsWith(".catalog") || name.endsWith(".sig"))) file.delete();
        }
    }
}
