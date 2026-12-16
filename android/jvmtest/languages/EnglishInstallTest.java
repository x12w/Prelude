package com.shurufa.ime;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.Arrays;
import java.util.Base64;
import static com.shurufa.ime.UpdateProbe.*;
import static com.shurufa.ime.InstallTest.reject;

/** Signed, local-only English updates including actual dictionary and ORT outputs. */
public final class EnglishInstallTest {
    static final String PATH="/prelude/languages/v1/"+LanguagePacks.CHANNEL+"/", INDEX=PATH+"manifest.json";
    static final String CUSTOM="preludefixture";
    static String row(byte[] data,int version) throws Exception {
        String digest=LanguageArchive.digest(data);
        server.put(PATH+digest+".plp",data);
        return "{\"code\":\"en\",\"version\":"+version+",\"minApp\":60,\"size\":"+data.length
                +",\"sha256\":\""+digest+"\"}";
    }

    static String doc(int serial,String offer,String revoked) {
        return "{\"channel\":\""+LanguagePacks.CHANNEL+"\",\"serial\":"+serial+",\"issued\":"+(EXPIRES-86400)
                +",\"expires\":"+EXPIRES+",\"format\":\"PreludeLanguages1\",\"revoked\":["+revoked+"],"
                +"\"packs\":[]"+(offer==null ? "" : ",\"english\":"+offer)+"}";
    }

    static byte[] bytes(InputStream data) throws Exception {
        try (InputStream in=data; ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            int n;
            byte[] buffer=new byte[8192];
            while ((n=in.read(buffer))!=-1) out.write(buffer,0,n);
            return out.toByteArray();
        }
    }

    public static void main(String[] args) throws Exception {
        root=Paths.get(args[0]);
        Path assets=Paths.get(args[1]), fixtures=Paths.get(args[2]);
        KeyPairGenerator gen=KeyPairGenerator.getInstance("EC"); gen.initialize(256); key=gen.generateKeyPair();
        OfficialWords.KEYS[0]=new String[]{KEY,Base64.getEncoder().encodeToString(key.getPublic().getEncoded())};
        URL.setURLStreamHandlerFactory(protocol->"https".equals(protocol) ? new URLStreamHandler() {
            protected URLConnection openConnection(URL url) {
                if (!"updates.invalid".equals(url.getHost()) || !url.getPath().startsWith(PATH))
                    throw new AssertionError("unexpected request");
                return new LocalHttp(url);
            }
        } : null);
        fresh("english");
        c.getAssets().root=assets.toFile();
        p.edit().putString("mode","english").putBoolean("en_predict",false).apply();
        EnglishArchive builtin=new EnglishArchive(LanguagePacks.assets(c));
        EnglishEngine live=builtin.open(true);
        check(!live.known(CUSTOM) && live.probe(),"built-in model");
        check(LanguagePacks.version(c,"en")==1 && LanguagePacks.englishToken(c).isEmpty()
                && requests.isEmpty(),"offline defaults");
        live.learn("hi","personalfixture");
        check(live.hasUserWord("personalfixture"),"user counts");
        byte[] base=Files.readAllBytes(fixtures.resolve("base.plp"));
        byte[] changed=Files.readAllBytes(fixtures.resolve("changed.plp"));
        byte[] invalid=Files.readAllBytes(fixtures.resolve("invalid.plp"));
        String v2=row(base,2), v3=row(changed,3), sha=LanguageArchive.digest(changed);
        server.put(INDEX,signed(doc(1,null,"")));
        LanguagePacks.check(c);
        check(LanguagePacks.action(c,"en")==LanguagePacks.Action.CHECK,"legacy catalog");
        for (String bad:new String[]{doc(2,v2.replace("\"en\"","\"ja\""),""),
                doc(2,v2.replace("\"version\":2","\"version\":1"),""),
                doc(2,v2,"\""+LanguageArchive.digest(base)+"\""),
                doc(2,null,"").replace("\"packs\":[]","\"packs\":["+v2+"]")}) {
            server.put(INDEX,signed(bad));
            reject(()->LanguagePacks.check(c));
        }
        server.put(INDEX,signed(doc(2,v2,"")));
        reject(()->LanguagePacks.install(c,"en"));
        check(LanguagePacks.action(c,"en")==LanguagePacks.Action.APP,"minimum reader");
        AppUpdate.version=60;
        check(LanguagePacks.action(c,"en")==LanguagePacks.Action.UPDATE && LanguagePacks.attention(c,"en"),
                "offer upgrade for built-in");
        LanguagePacks.install(c,"en");
        String original=LanguagePacks.englishToken(c);
        EnglishArchive installed=LanguagePacks.readEnglish(c,original);
        check(Arrays.equals(bytes(installed.candidates()),bytes(builtin.candidates()))
                && Arrays.equals(installed.keys(),builtin.keys()),"graph reconstruction");
        check(!LanguagePacks.codes().contains("en") && !LanguageProfile.validCode("en")
                && LanguageProfile.forCode("en").isEmpty(),"exactly one English keyboard");
        server.put(INDEX,signed(doc(3,v3,"")));
        server.put(PATH+sha+".plp",Arrays.copyOf(changed,changed.length-1));
        reject(()->LanguagePacks.install(c,"en"));
        check(original.equals(LanguagePacks.englishToken(c)),"interrupted transfer");
        server.put(PATH+sha+".plp",changed);
        LanguagePacks.install(c,"en");
        check(LanguagePacks.version(c,"en")==3 && LanguagePacks.englishToken(c).equals(sha)
                && !LanguagePacks.attention(c,"en"),"atomic switch");
        server.remove(INDEX);
        InstallTest.coldLanguages();
        check(LanguagePacks.restore(c) && LanguagePacks.available("en")!=null,"cached offer");
        installed=LanguagePacks.readEnglish(c,sha);
        live.adopt(installed.open(true));
        check(live.hasUserWord("personalfixture") && live.known(CUSTOM),"dictionary replaced without losing history");
        check("tomorrow".equals(live.predict("how are",1).get(0)),"changed next-word weights");
        check(live.predict(CUSTOM,3).contains(CUSTOM),"new word without an existing model label");
        live.privacy=true;
        check(live.predict(CUSTOM,3).isEmpty(),"private mode also suppresses new pair suggestions");
        live.privacy=false;
        try (KeyPredictor keys=installed.openKeys(); KeyPredictor defaults=builtin.openKeys()) {
            check(keys.next(KeyPredictor.ENGLISH,"","he")[25]>.92
                    && defaults.next(KeyPredictor.ENGLISH,"","he")[25]<.5,"changed English key weights");
        }
        live.adopt(installed.open(false));
        check(live.known(CUSTOM) && !live.probe(),"dictionary only");
        server.put(INDEX,signed(doc(4,v2,"")));
        reject(()->LanguagePacks.check(c));
        server.put(INDEX,signed(doc(4,row(invalid,4),"")));
        reject(()->LanguagePacks.install(c,"en"));
        check(sha.equals(LanguagePacks.englishToken(c)),"invalid revision did not replace working pack");
        reject(()->new EnglishArchive(LanguagePacks.assets(c),3,LanguageArchive.digest(invalid),invalid));
        Path file=c.getFilesDir().toPath().resolve("languages/"+sha+".plp");
        byte[] corrupt=changed.clone();
        corrupt[80]^=1;
        Files.write(file,corrupt);
        reject(()->LanguagePacks.readEnglish(c,sha));
        LanguagePacks.verifyInstalled(c);
        check(LanguagePacks.englishToken(c).isEmpty()
                && LanguagePacks.action(c,"en")==LanguagePacks.Action.REPAIR,"corrupt pack uses offline fallback");
        Files.write(file,changed);
        LanguagePacks.verifyInstalled(c);
        check(sha.equals(LanguagePacks.englishToken(c)),"repair");
        server.put(INDEX,signed(doc(5,null,"\""+sha+"\"")));
        LanguagePacks.check(c);
        check(!Files.exists(file) && LanguagePacks.version(c,"en")==1 && !LanguagePacks.downloadedEnglish(c),
                "revoked update falls back");
        live.adopt(builtin.open(true));
        check(live.hasUserWord("personalfixture") && !live.known(CUSTOM) && live.probe()
                && "english".equals(p.getString("mode","")) && !p.getBoolean("en_predict",true),
                "reset preserves layout, switches and records");
        live.adopt(new EnglishEngine());
        check(!live.ready() && live.hasUserWord("personalfixture"),"disabling releases dictionary only");
        System.out.println("PASS "+checks+" English update checks ("+LanguagePacks.CHANNEL+")");
    }
}
