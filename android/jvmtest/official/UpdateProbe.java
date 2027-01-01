package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.lang.reflect.Field;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Real signature, parser, cache, files, model runtime and lifecycle. No request leaves this JVM. */
public final class UpdateProbe {
    static final String WORDS="/prelude/words/v2/stable/", V1="/prelude/words/v1/stable/",
            MODEL="/prelude/model/v1/stable/";
    static final String MANIFEST="manifest.json";
    static final Map<String,byte[]> server = new HashMap<>();
    static final List<String> requests = new ArrayList<>();
    static final long EXPIRES = System.currentTimeMillis()/1000 + 86400;
    static final String KEY = "temporary";
    static int checks, notModified;
    static KeyPair key;
    static byte[] model, vocab;
    static String modelSha, vocabSha, blocked="", busy="";
    static CountDownLatch started, resume;
    static Path root;
    static Context c;
    static SharedPreferences p, w, m;

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    static final class LocalHttp extends HttpURLConnection {
        final String name;
        LocalHttp(URL u) { super(u); name=u.getPath(); }
        public void connect() {}
        public void disconnect() {}
        public boolean usingProxy(){return false;}
        public String getHeaderField(String field) {
            if (field.equalsIgnoreCase("ETag") && server.containsKey(name)) return WordPack.sha256(server.get(name));
            return null;
        }
        public int getResponseCode() throws IOException {
            requests.add(name);
            if (name.equals(blocked)) {
                started.countDown();
                try { if (!resume.await(10,TimeUnit.SECONDS)) throw new IOException("test download timeout"); }
                catch (InterruptedException e) { throw new IOException(e); }
            }
            if (name.equals(busy)) return 503;
            if (!server.containsKey(name)) return 404;
            if (getHeaderField("ETag").equals(getRequestProperty("If-None-Match"))) { notModified++; return 304; }
            return 200;
        }
        public InputStream getInputStream(){return new ByteArrayInputStream(server.get(name));}
    }

    static void fresh(String name) throws Exception {
        server.clear(); requests.clear(); blocked=busy="";
        c=new Context(root.resolve(name).toFile());
        p=c.getSharedPreferences("settings",0); w=OfficialWords.state(c); m=ModelUpdates.state(c);
        p.edit().putBoolean(OfficialWords.ON,true).putBoolean(ModelUpdates.ON,true).apply();
        ShurufaIME.engine=null;
        cold();
    }

    static void cold() throws Exception {
        Field loaded=OfficialWords.class.getDeclaredField("loaded");
        loaded.setAccessible(true); loaded.setBoolean(null,false);
        OfficialWords.attach(c);
    }

    static byte[] signed(String body) throws Exception {
        byte[] payload=body.getBytes(UTF_8);
        Signature sig=Signature.getInstance("SHA256withECDSA");
        sig.initSign(key.getPrivate()); sig.update(payload);
        return ("{\"keyId\":\""+KEY+"\",\"payload\":\""+Base64.getEncoder().encodeToString(payload)
                +"\",\"signature\":\""+Base64.getEncoder().encodeToString(sig.sign())+"\"}").getBytes(UTF_8);
    }

    static String list(String item) { return item.isEmpty() ? "[]" : "[\""+item+"\"]"; }

    static String words(int serial,int version,String revoked,boolean suppress) throws Exception {
        return words(serial,version,revoked,suppress,null);
    }

    static String words(int serial,int version,String revoked,boolean suppress,String rules) throws Exception {
        byte[] body=("PreludeWords2\t"+version+"\t1\n班味\tban wei\t60\t1\n").getBytes(UTF_8);
        String sha=WordPack.sha256(body);
        server.put(WORDS+"full/"+sha+".tsv",body);
        String extra=rules==null?"":",\"spellings\":\""+rules.replace("\t","\\t").replace("\n","\\n")+"\"";
        if (rules!=null && version>1) extra+=",\"deltas\":[{\"base\":"+(version-1)+",\"version\":"+version+
                ",\"size\":0,\"sha256\":\""+WordPack.sha256(new byte[0])+"\"}]";
        server.put(WORDS+MANIFEST,signed("{\"channel\":\"stable\",\"format\":\"PreludeWords2\",\"serial\":"+serial
                +",\"version\":"+version+",\"issued\":1,\"expires\":"+EXPIRES+",\"minApp\":42,\"revoked\":"+list(revoked)
                +extra
                +",\"suppress\":"+list(suppress?"班味\\tban wei":"")+",\"notes\":\"测试\",\"full\":{\"sha256\":\""+sha
                +"\",\"version\":"+version+",\"count\":1,\"size\":"+body.length+"},\"resultSha256\":\""+sha+"\"}"));
        return sha;
    }

    static void rulesFlow() throws Exception {
        fresh("spellings");
        Engine e=ShurufaIME.engine=new Engine();
        String lex="什么\tshen me\t50000\n神魔\tshen mo\t50\n你好\tni hao\t1000\n";
        String head="PreludeSpellings1\t1\n", original=head+"什么\tshen me\tshen mo\tword\t-16\n";
        String changed=head+"你好\tni hao\tni hau\tword\t0\n", empty="PreludeSpellings1\t0\n";
        e.load(new ByteArrayInputStream(lex.getBytes(UTF_8)),new ByteArrayInputStream(new byte[0]));
        e.loadSpellings(new ByteArrayInputStream(original.getBytes(UTF_8)));
        String a=words(1,1,"",false);
        OfficialWords.check(c,true);
        Engine.Candidate before=e.query("shenmo").get(0);
        check(before.text.equals("什么") && OfficialWords.words().spellings==null,"old manifest uses built-in rules");
        String b=words(2,2,"",false,changed);
        p.edit().putBoolean(OfficialWords.AUTO,false).apply();
        int start=requests.size();
        OfficialWords.check(c,true);
        check(OfficialWords.hasPending(c) && OfficialWords.status(c).contains("1 条拼音适配"),"show pending rule count");
        check(requests.size()==start+1 && e.current(before),"rules-only zero delta, wait for consent");
        cold();
        check(OfficialWords.applyPending(c).contains("已应用") && !e.current(before),"apply after restart invalidates old candidates");
        check(e.query("shenmo").get(0).text.equals("神魔") && e.query("nihau").get(0).text.equals("你好"),"replace all, no restart");
        check(PredictionUpdates.merged().spellings.count==1 && PredictionUpdates.merged().byWord("班味")!=null,"merged rules and terms");
        cold();
        check(OfficialWords.words().spellings.digest.equals(WordPack.sha256(changed.getBytes(UTF_8))),"verified offline rules");
        p.edit().putBoolean(OfficialWords.AUTO,true).apply();
        int cache=notModified;
        OfficialWords.check(c,true);
        check(notModified>cache && !OfficialWords.hasPending(c),"304 keeps rules");
        words(3,2,"",false,empty);
        check(OfficialWords.check(c,true).contains("失败") && OfficialWords.words().spellings.count==1,"reject same version with altered rules");
        w.edit().remove("next_at").apply();
        words(4,3,"",false,changed.replace("word","invalid"));
        check(OfficialWords.check(c,true).contains("失败") && OfficialWords.installedV2(c)==2,"invalid signed table keeps last version");
        w.edit().remove("next_at").apply();
        String d=words(5,3,"",false,empty);
        OfficialWords.check(c,true); cold();
        check(OfficialWords.words().spellings.count==0 && e.query("shenmo").get(0).text.equals("神魔"),"empty snapshot overrides built-in");
        OfficialWords.rollback(c); cold();
        check(OfficialWords.installedV2(c)==2 && OfficialWords.words().spellings.count==1
                && !w.contains("rules_"+d) && !w.contains("rules_"+a),"rollback restores paired rules, delete stale envelopes");
        String next=words(6,4,"",false,original);
        OfficialWords.check(c,true);
        w.edit().putString("rules_"+next,w.getString("rules_"+b,"")).apply();
        cold();
        check(OfficialWords.words().digest.equals(b) && OfficialWords.words().spellings.count==1,"mismatched signed envelope falls back");
        words(7,5,b,false,original);
        OfficialWords.check(c,true);
        check(!w.contains("rules_"+b) && w.getString("prev","").isEmpty()
                && OfficialWords.installedV2(c)==5,"revocation removes installed rules too");
        OfficialWords.disable(c,true); cold();
        check(OfficialWords.words().spellings.count==1,"retain when going offline");
        OfficialWords.disable(c,false); cold();
        check(OfficialWords.words().spellings==null && e.query("shenmo").get(0).text.equals("什么"),"remove falls back to built-in");

        fresh("rulesUpgrade");
        String sha=words(1,1,"",false);
        OfficialWords.check(c,true);
        w.edit().remove("rules_"+sha).remove("highest2_stable_rules").apply(); // 旧版只存词表
        p.edit().putBoolean(OfficialWords.AUTO,false).apply();
        words(2,1,"",false,changed);
        OfficialWords.check(c,true);
        check(OfficialWords.hasPending(c),"upgrade from pre-rules client respects manual apply");
        OfficialWords.applyPending(c); cold();
        check(OfficialWords.words().spellings.count==1 && !sha.equals(w.getString("prev","")),"no self rollback on migration");
    }

    static void model(int serial,int version,int baseline,String revoked) throws Exception {
        server.put(MODEL+"files/"+modelSha,model);
        server.put(MODEL+"files/"+vocabSha,vocab);
        server.put(MODEL+MANIFEST,signed("{\"channel\":\"stable\",\"format\":\"PreludeModel1\",\"kind\":\"rerank\","
                +"\"arch\":\"tinylm-onnx-1\",\"serial\":"+serial+",\"version\":"+version+",\"expires\":"+EXPIRES
                +",\"minApp\":42,\"maxApp\":43,\"metrics\":{\"top1\":0.37},\"revoked\":"+list(revoked)
                +",\"wordsBaseline\":{\"version\":"+baseline+"},\"files\":[{\"name\":\"model.onnx\",\"size\":"+model.length
                +",\"sha256\":\""+modelSha+"\"},{\"name\":\"vocab.txt\",\"size\":"+vocab.length+",\"sha256\":\""+vocabSha+"\"}]}"));
    }

    static void race() throws Exception {
        fresh("race");
        String sha=words(1,1,"",false);
        blocked=WORDS+"full/"+sha+".tsv";
        started=new CountDownLatch(1); resume=new CountDownLatch(1);
        ShurufaIME.engine=new Engine();
        ExecutorService pool=Executors.newFixedThreadPool(2,r->{Thread t=new Thread(r); t.setDaemon(true);return t;});
        try {
            Future<String> fetch=pool.submit(()->OfficialWords.check(c,true));
            check(started.await(3,TimeUnit.SECONDS),"download reached");
            Future<?> attach=pool.submit(()->PredictionUpdates.attach(c,ShurufaIME.engine));
            attach.get(2,TimeUnit.SECONDS);
            check(OfficialWords.installedV2(c)==0,"cold attach completed with previous version while fetch blocked");
            resume.countDown();
            check(fetch.get(3,TimeUnit.SECONDS).contains("已应用"),"download finished after cold attach");
            check(ShurufaIME.published.get()>0,"attached engine received update");
        } finally { resume.countDown(); pool.shutdownNow(); }
    }

    static void wordsFlow() throws Exception {
        fresh("words");
        String first=words(1,1,"",false);
        busy=WORDS+"full/"+first+".tsv";
        check(OfficialWords.check(c,true).contains("失败") && !w.contains("etag2"),"failed download drops ETag");
        int before=requests.size();
        OfficialWords.check(c,false);
        check(requests.size()==before,"retry delay respected");
        w.edit().putLong("next_at",System.currentTimeMillis()-1).apply(); busy="";
        String message=OfficialWords.check(c,false);
        check(OfficialWords.installedV2(c)==1,"retry allowed despite weekly interval: "+message);
        check(w.getString("notes","").equals("测试"),"installed notes are current");
        check(PredictionUpdates.merged().byWord("班味")!=null,"word in merged index");
        words(2,1,"",true); OfficialWords.check(c,true);
        check(PredictionUpdates.merged().byWord("班味")==null,"suppression changes invalidate merged cache");
        words(3,1,"",false); OfficialWords.check(c,true);
        check(PredictionUpdates.merged().byWord("班味")!=null,"unsuppress without changing pack");
        OfficialWords.disable(c,true); cold();
        check(!OfficialWords.enabled(c) && OfficialWords.installedV2(c)==1,"offline retention survives restart");
        Files.delete(c.getFilesDir().toPath().resolve("official/"+first+".tsv")); cold();
        check(OfficialWords.installedV2(c)==0 && w.getInt("count",-1)==0 && !w.contains("etag2"),"missing snapshot clears baseline");
        OfficialWords.enable(c); OfficialWords.check(c,true);
        check(OfficialWords.installedV2(c)==1,"recover same content");
        String second=words(4,2,"",false);
        OfficialWords.check(c,true);
        check(OfficialWords.installedV2(c)==2,"install second snapshot");
        Files.write(c.getFilesDir().toPath().resolve("official/"+second+".tsv"),new byte[]{1}); cold();
        check(OfficialWords.installedV2(c)==1 && w.getInt("version",0)==1 && w.getInt("count",0)==1,"damaged current falls back to first");
        OfficialWords.disable(c,false);
        check(OfficialWords.installedV2(c)==0 && WordPack.suppressed.isEmpty(),"deleting word copy");
        OfficialWords.enable(c); OfficialWords.check(c,true);
        check(OfficialWords.installedV2(c)==2,"can re-download after removal");
    }

    static void revoke() throws Exception {
        fresh("revoke");
        String a=words(1,1,"",false);
        p.edit().putBoolean(OfficialWords.AUTO,false).apply();
        OfficialWords.check(c,true);
        check(OfficialWords.hasPending(c),"download for approval");
        String b=words(2,2,a,false); busy=WORDS+"full/"+b+".tsv";
        OfficialWords.check(c,true);
        check(!OfficialWords.hasPending(c),"revoked pending removed before 503");
        OfficialWords.applyPending(c);
        check(OfficialWords.installedV2(c)==0,"revoked snapshot cannot be installed");
        busy=""; w.edit().remove("next_at").apply();
        OfficialWords.check(c,true);
        p.edit().putBoolean(OfficialWords.CHANNEL,true).apply();
        check(!OfficialWords.hasPending(c) && !OfficialWords.applyPending(c).contains("已应用"),"refuse wrong channel");
        p.edit().putBoolean(OfficialWords.CHANNEL,false).apply();
        Path path=c.getFilesDir().toPath().resolve("official/"+b+".tsv");
        byte[] bytes=Files.readAllBytes(path); bytes[bytes.length-2]='0'; Files.write(path,bytes);
        try { OfficialWords.applyPending(c); throw new AssertionError("bad pending digest accepted"); } catch (IOException expected) {}
        check(OfficialWords.installedV2(c)==0 && !OfficialWords.hasPending(c),"reject same-length damaged snapshot");
        OfficialWords.check(c,true);
        p.edit().putBoolean(OfficialWords.AUTO,true).apply();
        int old=notModified; OfficialWords.check(c,true);
        check(notModified==old+1 && OfficialWords.installedV2(c)==2,"304 auto after re-validation");
        words(3,3,b,false); OfficialWords.check(c,true);
        check(OfficialWords.installedV2(c)==3 && w.getString("prev","").isEmpty(),"revoked current cannot become previous");
        OfficialWords.rollback(c);
        check(OfficialWords.installedV2(c)==0,"rollback refuses revoked previous");
    }

    static void legacyAndDelta() throws Exception {
        fresh("legacy");
        String body="班味\tban wei\t60\n";
        byte[] bytes=("PreludeWords1\t1\t1\t"+WordPack.sha256(body.getBytes(UTF_8))+"\n"+body).getBytes(UTF_8);
        String digest=WordPack.sha256(bytes);
        server.put(V1+digest+".tsv",bytes);
        String payload="{\"channel\":\"stable\",\"format\":\"PreludeWords1\",\"serial\":1,\"version\":1,"
                +"\"issued\":1,\"expires\":"+EXPIRES+",\"minApp\":42,\"count\":1,\"size\":"+bytes.length
                +",\"sha256\":\""+digest+"\",\"revoked\":[]}";
        server.put(V1+MANIFEST,signed(payload));
        p.edit().putBoolean(OfficialWords.AUTO,false).apply();
        OfficialWords.check(c,true);
        check(OfficialWords.hasPending(c),"legacy fallback when no v2 manifest");
        w.edit().putString("pending_manifest",new String(signed(payload.replace(Long.toString(EXPIRES),"1")),UTF_8)).apply();
        try { OfficialWords.applyPending(c); throw new AssertionError("expired legacy manifest accepted"); }
        catch (IOException expected) {}
        check(!OfficialWords.hasPending(c),"expired approval invalidated");
        p.edit().putBoolean(OfficialWords.AUTO,true).apply();
        OfficialWords.check(c,true);
        check(OfficialWords.words().version==1 && OfficialWords.installedV2(c)==0,"v1 cannot satisfy a v2 dependency");
        words(1,1,"",false); OfficialWords.check(c,true);
        check(OfficialWords.installedV2(c)==1,"migrate v1 to v2");
        for (int target : new int[]{2,3}) {
            String sha=words(target,target,"",false);
            String raw=new String(Base64.getDecoder().decode((String)OfficialWords.Json.parse(
                    new String(server.get(WORDS+MANIFEST),UTF_8)).get("payload")),UTF_8);
            byte[] delta=(target==2?"+班味\tban wei\t60\t1\n":"-不存在\tbu cun zai\n").getBytes(UTF_8);
            String hash=WordPack.sha256(delta);
            String path=WORDS+"delta/"+hash+".tsv";
            server.put(path,delta);
            server.put(WORDS+MANIFEST,signed(raw.substring(0,raw.length()-1)+",\"deltas\":[{\"base\":"+(target-1)
                    +",\"version\":"+target+",\"size\":"+delta.length+",\"sha256\":\""+hash+"\"}]}"));
            requests.clear();
            OfficialWords.check(c,true);
            check(OfficialWords.installedV2(c)==target && requests.contains(path),"delta attempted for "+target);
            check(requests.contains(WORDS+"full/"+sha+".tsv") == (target==3),"full fallback only on invalid delta");
        }
    }
    static void bundleManifest(Path assets,int serial,int version,String revoked,String rules) throws Exception {
        byte[] bytes=Files.readAllBytes(assets.resolve("official.tsv"));
        byte[] body=WordPack.canonical2(version, WordPack.rows2(bytes,null));
        String sha=WordPack.sha256(body);
        String table=rules.replace("\t","\\t").replace("\n","\\n");
        server.put(WORDS+MANIFEST,signed("{\"channel\":\"stable\",\"format\":\"PreludeWords2\",\"serial\":"+serial
                +",\"version\":"+version+",\"issued\":1,\"expires\":"+EXPIRES+",\"minApp\":42,\"revoked\":"+list(revoked)
                +",\"spellings\":\""+table+"\",\"full\":{\"sha256\":\""+sha+"\",\"version\":"+version
                +",\"count\":206,\"size\":"+body.length+"},\"resultSha256\":\""+sha+"\",\"deltas\":[{\"base\":3,"
                +"\"version\":"+version+",\"size\":0,\"sha256\":\""+WordPack.sha256(new byte[0])+"\"}]}"));
    }

    static void bundled(Path assets) throws Exception {
        fresh("bundle");
        String rules=new String(Files.readAllBytes(assets.resolve("spellings.tsv")),UTF_8);
        String other="PreludeSpellings1\t0\n";
        String base=WordPack.sha256(Files.readAllBytes(assets.resolve("official.tsv")));
        p.edit().putBoolean(OfficialWords.ON,false).apply();
        c.getAssets().root=assets.toFile(); cold();
        check(OfficialWords.installedV2(c)==3 && OfficialWords.words().terms.size()==206
                && OfficialWords.words().spellings.count==50 && OfficialWords.status(c).contains("内置版本 3")
                && !OfficialWords.canRollback(c) && !OfficialWords.enabled(c),"offline bundled v3 on fresh install");
        check(OfficialWords.check(c,true).contains("未开启") && requests.isEmpty(),"no network without opt-in");
        OfficialWords.enable(c);
        String host=Endpoints.BASE;
        try {
            // 覆盖联网预览版后，保留设置但暂停两种更新，离线数据依然可用。
            Endpoints.BASE="";
            check(!OfficialWords.enabled(c) && !ModelUpdates.enabled(c),"offline build pauses subscriptions");
            check(OfficialWords.check(c,true).contains("未开启") && ModelUpdates.check(c,true).contains("未开启")
                    && requests.isEmpty() && OfficialWords.installedV2(c)==3,"offline build keeps baseline, no request");
        } finally { Endpoints.BASE=host; }
        check(OfficialWords.enabled(c) && ModelUpdates.enabled(c),"configured build retains opt-in");
        OfficialWords.check(c,true);
        check(requests.equals(Collections.singletonList(WORDS+MANIFEST)),"404 never downgrades bundle to legacy");
        requests.clear(); bundleManifest(assets,1,3,"",rules);
        check(OfficialWords.check(c,true).contains("内置版本") && !OfficialWords.hasPending(c)
                && requests.size()==1,"same version reuses assets without full download");
        int cached=notModified;
        check(OfficialWords.check(c,true).contains("内置版本") && notModified==cached+1,"304 also checks bundle");
        bundleManifest(assets,2,3,"",other);
        check(OfficialWords.check(c,true).contains("失败") && OfficialWords.words().spellings.count==50,
                "same bundle must not swap spelling table");
        w.edit().remove("next_at").apply();
        words(3,2,"",false);
        check(OfficialWords.check(c,true).contains("早于") && OfficialWords.installedV2(c)==3,"ignore older channel");
        p.edit().putBoolean(OfficialWords.AUTO,false).apply();
        requests.clear(); bundleManifest(assets,4,4,"",other);
        OfficialWords.check(c,true); cold();
        check(OfficialWords.installedV2(c)==3 && OfficialWords.hasPending(c) && requests.size()==1,
                "rule-only delta from assets waits for approval without full download");
        OfficialWords.applyPending(c); cold();
        check(OfficialWords.installedV2(c)==4 && OfficialWords.words().spellings.count==0 && OfficialWords.canRollback(c),
                "newer signed snapshot replaces and overrides built-in");
        OfficialWords.rollback(c); cold();
        check(OfficialWords.installedV2(c)==3 && !OfficialWords.canRollback(c) && OfficialWords.words().spellings.count==50,
                "rollback restores bundle and spelling rules");
        p.edit().putBoolean(OfficialWords.AUTO,true).apply();
        words(5,5,"",false); OfficialWords.check(c,true); cold();
        check(OfficialWords.installedV2(c)==5,"full update outranks bundle");
        OfficialWords.disable(c,false); cold();
        check(OfficialWords.installedV2(c)==3 && !OfficialWords.enabled(c),"clear downloads keeps offline pack");
        OfficialWords.enable(c);
        bundleManifest(assets,6,3,base,rules); OfficialWords.check(c,true); cold();
        check(OfficialWords.installedV2(c)==0 && OfficialWords.status(c).contains("已撤回"),"withdrawn bundle stays disabled");
        words(7,6,base,false); OfficialWords.check(c,true); cold();
        check(OfficialWords.installedV2(c)==6,"accept later version after bundle revocation");
        OfficialWords.rollback(c);
        check(OfficialWords.installedV2(c)==0,"rollback cannot restore withdrawn asset");
        fresh("bundle-size");
        c.getAssets().root = assets.toFile(); cold();
        bundleManifest(assets,1,3,"",rules);
        String raw=new String(Base64.getDecoder().decode((String)OfficialWords.Json.parse(
                new String(server.get(WORDS+MANIFEST),UTF_8)).get("payload")),UTF_8);
        String size="\"size\":"+Files.size(assets.resolve("official.tsv"));
        check(raw.contains(size),"signed bundle length present");
        server.put(WORDS+MANIFEST,signed(raw.replace(size,"\"size\":13")));
        check(OfficialWords.check(c,true).contains("失败") && requests.size()==1
                && OfficialWords.installedV2(c)==3 && !OfficialWords.hasPending(c),
                "an identical digest is insufficient if the signed length disagrees");

        fresh("upgrade-bundle"); words(1,1,"",false); OfficialWords.check(c,true);
        p.edit().putBoolean(OfficialWords.AUTO,false).apply();
        words(2,2,"",false); OfficialWords.check(c,true);
        check(OfficialWords.hasPending(c) && OfficialWords.installedV2(c)==1,"old installed and pending snapshots");
        c.getAssets().root=assets.toFile(); cold();
        check(!OfficialWords.hasPending(c) && !OfficialWords.canRollback(c) && OfficialWords.installedV2(c)==3
                && !w.contains("tried") && !w.contains("etag2") && !p.getBoolean(OfficialWords.AUTO,true),
                "APK upgrade retires older copies and refreshes check without changing consent");
    }

    static void modelFlow() throws Exception {
        fresh("upgrade-model");
        int bundled=ModelUpdates.BUILTIN_VERSION;
        p.edit().putBoolean(ModelUpdates.AUTO,false).apply();
        m.edit().putString("sha","old").putInt("version",bundled).putInt("baseline",5)
                .putString("prev","older").putInt("prev_version",bundled-1)
                .putString("pending","old").putInt("pending_version",bundled)
                .putString("pending_manifest","stale").putString("pending_channel","stable")
                .putString("revoked","other").putInt("serial_stable",9).putInt("highest_stable",bundled)
                .putString("etag","old").putLong("tried",1L).apply();
        check(!ModelUpdates.canRollback(c) && !ModelUpdates.hasPending(c)
                && ModelUpdates.activeVersion(c)==bundled && ModelUpdates.activeBaseline(c)==0,
                "new builtin takes priority before initialization");
        check(ModelUpdates.open(c)==null && m.getString("sha","").isEmpty() && m.getString("prev","").isEmpty()
                && !m.contains("pending_manifest") && !m.contains("etag") && !m.contains("tried"),
                "upgrade clears stale model snapshots and cached update checks");
        check(!p.getBoolean(ModelUpdates.AUTO,true) && ModelUpdates.enabled(c) && m.getInt("serial_stable",0)==9
                && m.getInt("highest_stable",0)==bundled && m.getString("revoked","").equals("other"),
                "upgrade preserves update consent and anti-rollback checks");
        fresh("model");
        words(1,1,"",false); OfficialWords.check(c,true);
        model(1,ModelUpdates.BUILTIN_VERSION+1,2,"");
        p.edit().putBoolean(OfficialWords.ON,false).putBoolean(ModelUpdates.AUTO,false).apply();
        requests.clear();
        ModelUpdates.check(c,true);
        check(requests.size()==1 && m.getInt("wait_baseline",0)==2,"wait for dependency without opting into words");
        OfficialWords.enable(c); words(2,2,"",false); OfficialWords.check(c,true);
        check(!m.contains("tried"),"dependency completion makes next check due");
        busy=MODEL+"files/"+vocabSha;
        check(ModelUpdates.check(c,true).contains("失败") && !m.contains("etag"),"failed vocab download retries");
        busy=""; m.edit().putLong("next_at",1).apply();
        ModelUpdates.check(c,false);
        check(ModelUpdates.hasPending(c) && ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION,"model pending for approval");
        OfficialWords.rollback(c);
        check(ModelUpdates.applyPendingNow(c).contains("需要先更新"),"manual check after words rollback");
        p.edit().putBoolean(ModelUpdates.AUTO,true).apply();
        int before=notModified;
        ModelUpdates.check(c,true);
        check(before<notModified && ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION,"304 cannot bypass model baseline");
        words(3,3,"",false); OfficialWords.check(c,true);
        String message=ModelUpdates.check(c,true);
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION+1 && ModelUpdates.activeBaseline(c)==2,"auto after words recovery: "+message);
        Neural n=ModelUpdates.open(c);
        check(n!=null && WordPack.modelBaseline==2,"cold open matching model");
        n.close();
        OfficialWords.rollback(c);
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION && ModelUpdates.open(c)==null && WordPack.modelBaseline==0,"active model rolled back with words");
        words(4,4,"",false); OfficialWords.check(c,true); ModelUpdates.check(c,true);
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION+1,"same-version recovery after word upgrade");
        AppUpdate.version=44;
        check(ModelUpdates.open(c)==null && !ModelUpdates.canRollback(c),"maxApp checked at cold start");
        AppUpdate.version=43;
        ModelUpdates.check(c,true);
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION+1,"recover after compatibility restored");
        ModelUpdates.disable(c,true);
        check(!ModelUpdates.enabled(c) && ModelUpdates.canRollback(c) && OfficialWords.enabled(c),"independent offline model");
        ModelUpdates.disable(c,false);
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION && OfficialWords.installedV2(c)==4,"remove model only");
    }

    static void modelPending() throws Exception {
        fresh("pending");
        model(1,ModelUpdates.BUILTIN_VERSION+1,0,"");
        p.edit().putBoolean(ModelUpdates.AUTO,false).apply();
        ModelUpdates.check(c,true);
        Path path=c.getFilesDir().toPath().resolve("models/"+vocabSha+".vocab");
        byte[] data=Files.readAllBytes(path); data[0]^=1; Files.write(path,data);
        try { ModelUpdates.applyPendingNow(c); throw new AssertionError("bad vocabulary accepted"); } catch (IOException ok) {}
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION && !ModelUpdates.hasPending(c),"recheck vocabulary digest");
        ModelUpdates.check(c,true);
        AppUpdate.version=44;
        try { ModelUpdates.applyPendingNow(c); throw new AssertionError("incompatible model accepted"); } catch (IOException ok) {}
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION,"pending maxApp enforced");
        AppUpdate.version=43;
        ModelUpdates.check(c,true);
        check(ModelUpdates.hasPending(c),"fresh pending");
        model(2,ModelUpdates.BUILTIN_VERSION+2,0,vocabSha); ModelUpdates.check(c,true); ModelUpdates.applyPendingNow(c);
        check(!ModelUpdates.hasPending(c) && ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION,"revoked pending vocabulary refused");
        fresh("metered"); model(1,ModelUpdates.BUILTIN_VERSION+1,0,"");
        c.connectivity.metered=true;
        ModelUpdates.check(c,false); OfficialWords.check(c,false);
        check(requests.isEmpty(),"automatic metered checks off");
        p.edit().putBoolean(ModelUpdates.METERED,true).putInt(ModelUpdates.DAYS,0).apply();
        ModelUpdates.check(c,false);
        check(requests.isEmpty(),"manual-only respected");
        p.edit().putInt(ModelUpdates.DAYS,7).apply();
        ModelUpdates.check(c,false); OfficialWords.check(c,false);
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION+1 && requests.size()==3,"model permission does not permit word download");
        ModelUpdates.rollback(c); ModelUpdates.check(c,true);
        check(ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION,"manual rollback is sticky");
    }

    static void mismatchedModel() throws Exception {
        byte[] good=vocab;
        String text=new String(good, UTF_8).trim();
        String[] bad={text+"\n㐀", text.replaceFirst("<bos>", "<bad>"), text.substring(0,text.lastIndexOf('\n'))};
        for(int i=0;i<bad.length;i++) {
            fresh("vocab"+i);
            vocab=bad[i].getBytes(UTF_8); vocabSha=WordPack.sha256(vocab);
            model(1,ModelUpdates.BUILTIN_VERSION+1,0,"");  // 签名、长度和摘要均有效，但与网络的输出维数或保留字不匹配
            p.edit().putBoolean(ModelUpdates.AUTO,i!=1).apply();
            String outcome=ModelUpdates.check(c,true);
            check(outcome.contains("失败") && ModelUpdates.activeVersion(c)==ModelUpdates.BUILTIN_VERSION && !ModelUpdates.hasPending(c),
                    "reject incompatible vocabulary "+i+": "+outcome);
        }
        vocab=good; vocabSha=WordPack.sha256(vocab);
    }

    static void assetCache() throws Exception {
        Path assets=Files.createDirectory(root.resolve("cache-assets")), cache=root.resolve("isolated-cache");
        Context app=new Context(root.resolve("isolated").toFile());
        app.getAssets().root=assets.toFile();
        byte[] plain={1,2,3,4,5}, rebuilt="cached index".getBytes(UTF_8);
        Files.write(assets.resolve("plain.bin"),plain);
        check(Arrays.equals(ModelAssets.bytes(app,"plain.bin"),plain) && !Files.exists(cache),
                "ordinary assets never create a cache directory");
        check(app.getCacheDir().toPath().equals(cache) && Files.isDirectory(cache),"cache beside files, inside the test directory");
        // 只有 PBA1 头，没有正文：必须命中缓存目录里的副本才能读出。
        java.util.zip.CRC32 crc=new java.util.zip.CRC32(); crc.update(rebuilt,0,rebuilt.length);
        try (DataOutputStream out=new DataOutputStream(Files.newOutputStream(assets.resolve(PredictionSpec.EXACT.asset)))) {
            out.writeInt(0x50424131); out.writeByte(1); out.writeInt(rebuilt.length); out.writeInt((int)crc.getValue());
        }
        Files.write(cache.resolve("prelude-exact-zh.bin"),rebuilt);
        check(Arrays.equals(ModelAssets.bytes(app,PredictionSpec.EXACT.asset),rebuilt),"exact index read from the cache directory");
        // 缓存命中仍按流读取，不为它另建整份数组。
        check("stream:cached index".equals(builtin(app)),"cache hit stays a stream");
        Path index=assets.resolve(PredictionSpec.EXACT.asset);
        Files.write(index,"plain index".getBytes(UTF_8));
        check("stream:plain index".equals(builtin(app)),"plain asset stays a stream");
        byte[] packed=planes("decoded index 16".getBytes(UTF_8));
        Files.write(index,packed);
        check("array:decoded index 16".equals(builtin(app)),"decoded asset handed over as an array");
        packed[12]^=1;
        Files.write(index,packed);
        check(builtin(app)==null,"damaged asset reaches neither decoder");
        check(app.getFilesDir().list().length==0,"asset cache never touches user files");
    }

    /** 走正式的内置加载路径，返回实际调用的解码入口和读到的内容。 */
    static String builtin(Context app) {
        String[] seen={null};
        new LocalPrediction<String>(PredictionSpec.EXACT) {
            String decode(InputStream in) throws IOException {
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                for (int b;(b=in.read())>=0;) out.write(b);
                return "stream:"+new String(out.toByteArray(),UTF_8);
            }
            @Override String decode(byte[] bytes) { return "array:"+new String(bytes,UTF_8); }
            public void apply(Engine engine,String value) { seen[0]=value; }
        }.attach(app,null);
        return seen[0];
    }

    /** 最小的 PBA1 类型 5 文件，原文长度须为 4 的倍数。 */
    static byte[] planes(byte[] raw) throws IOException {
        java.util.zip.CRC32 crc=new java.util.zip.CRC32(); crc.update(raw,0,raw.length);
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try (DataOutputStream out=new DataOutputStream(bytes)) {
            out.writeInt(0x50424131); out.writeByte(5); out.writeInt(raw.length); out.writeInt((int)crc.getValue());
            for (int plane=0;plane<4;plane++) {
                ByteArrayOutputStream body=new ByteArrayOutputStream();
                try (OutputStream deflate=new java.util.zip.DeflaterOutputStream(body)) {
                    for (int i=plane;i<raw.length;i+=4) deflate.write(raw[i]);
                }
                out.writeInt(body.size()); body.writeTo(out);
            }
        }
        return bytes.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        root=Paths.get(args[0]);
        assetCache();
        model=Files.readAllBytes(Paths.get(args[1],"lm/model.onnx"));
        vocab=Files.readAllBytes(Paths.get(args[1],"lm/vocab.txt"));
        modelSha=WordPack.sha256(model); vocabSha=WordPack.sha256(vocab);
        KeyPairGenerator g=KeyPairGenerator.getInstance("EC"); g.initialize(256); key=g.generateKeyPair();
        OfficialWords.KEYS[0]=new String[]{KEY,Base64.getEncoder().encodeToString(key.getPublic().getEncoded())};
        URL.setURLStreamHandlerFactory(protocol->"https".equals(protocol) ? new URLStreamHandler(){
            protected URLConnection openConnection(URL u){
                if (!"updates.invalid".equals(u.getHost())) throw new AssertionError("external request");
                return new LocalHttp(u);
            }
        }:null);
        race(); wordsFlow(); rulesFlow(); revoke(); legacyAndDelta(); modelFlow(); modelPending(); mismatchedModel(); bundled(Paths.get(args[2]));
        System.out.println("PASS "+checks+" update assertions ("+notModified+" cached responses)");
    }
}
