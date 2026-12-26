package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.Base64;
import java.util.Arrays;
import static com.shurufa.ime.UpdateProbe.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class InstallTest {
    private static final String CHANNEL=LanguagePacks.CHANNEL;
    private static final String ROOT="/prelude/languages/v1/"+CHANNEL+"/", INDEX=ROOT+"manifest.json";
    interface Operation { void run() throws Exception; }
    static void reject(Operation op) throws Exception {
        try { op.run(); } catch (IOException expected) { checks++; return; }
        throw new AssertionError("operation must be rejected");
    }
    static void coldLanguages() throws Exception {
        java.lang.reflect.Field attached = LanguagePacks.class.getDeclaredField("attached");
        attached.setAccessible(true); attached.setBoolean(null,false);
        java.lang.reflect.Field catalog=LanguagePacks.class.getDeclaredField("catalog");
        catalog.setAccessible(true); catalog.set(null,null);
        for (String code : LanguageProfile.FIRST) {
            LanguagePacks.invalidate(code);
            LanguageProfile.register(code,java.util.Collections.emptyList());
        }
        LanguagePacks.attach(c);
    }
    static String updateKorean(String catalog, Path blob) throws Exception {
        byte[] bytes=Files.readAllBytes(blob);
        String sha=LanguageArchive.digest(bytes);
        String pack="{\"code\":\"ko\",\"minApp\":54,\"sha256\":\""+sha+"\",\"size\":"+bytes.length+",\"version\":2}";
        String updated=catalog.replaceFirst("\\{\"code\":\"ko\"[^}]+\\}",pack)
                .replace("\"serial\":2","\"serial\":3");
        server.put(INDEX,signed(updated));
        LanguageProfile selected=LanguageProfile.forCode("ko").get(1);
        LanguagePacks.select(c,selected);
        LanguageEngine old=LanguagePacks.engine(c,"ko");
        server.put(ROOT+sha+".plp",bytes);
        reject(()->LanguagePacks.install(c,"ko"));  // old client keeps the compatible pack
        check(LanguagePacks.action(c,"ko")==LanguagePacks.Action.APP && LanguagePacks.attention(c,"ko"),
                "show application prerequisite before an incompatible update");
        AppUpdate.version=54;
        check(LanguagePacks.action(c,"ko")==LanguagePacks.Action.UPDATE
                && LanguagePacks.action(c,"ja")==LanguagePacks.Action.CHECK,"only Korean needs an update");
        server.put(ROOT+sha+".plp",Arrays.copyOf(bytes,bytes.length-1));
        reject(()->LanguagePacks.install(c,"ko"));
        check(LanguagePacks.version(c,"ko")==1 && LanguagePacks.engine(c,"ko")==old,"failed update keeps v1");
        server.put(ROOT+sha+".plp",bytes);
        LanguagePacks.install(c,"ko");
        check(!LanguagePacks.attention(c,"ko") && LanguagePacks.action(c,"ko")==LanguagePacks.Action.CHECK,
                "clear update hint after installing the verified revision");
        check(LanguagePacks.version(c,"ko")==2 && LanguagePacks.engine(c,"ko")!=old,"live engine replaced");
        server.remove(INDEX);
        coldLanguages();
        check(LanguagePacks.mode(c).equals(selected.mode) && LanguagePacks.version(c,"ko")==2,"layout survives");
        LanguageEngine ko=LanguagePacks.engine(c,"ko");
        check(ko.entries.length==60002 && ko.candidates.size==4096,"offline Korean v2");
        LanguageTest.contract(ko,LanguageProfile.get(selected.mode));
        for (String code:LanguageProfile.FIRST)
            if (!code.equals("ko")) check(LanguagePacks.version(c,code)==1,"unaffected "+code);
        return updated;
    }
    public static void main(String[] args) throws Exception {
        Path source=Paths.get(args[0]);
        root=Paths.get(args[1]);
        KeyPairGenerator g=KeyPairGenerator.getInstance("EC"); g.initialize(256); key=g.generateKeyPair();
        OfficialWords.KEYS[0]=new String[]{KEY,Base64.getEncoder().encodeToString(key.getPublic().getEncoded())};
        URL.setURLStreamHandlerFactory(protocol->"https".equals(protocol) ? new URLStreamHandler() {
            protected URLConnection openConnection(URL u) {
                if (!"updates.invalid".equals(u.getHost()) || !u.getPath().startsWith(ROOT))
                    throw new AssertionError("wrong endpoint");
                return new LocalHttp(u);
            }
        } : null);
        fresh("languages");
        LanguagePacks.attach(c);
        check(LanguageProfile.all().isEmpty() && requests.isEmpty(),"no default requests");
        String catalog=new String(Files.readAllBytes(source.resolve("UNSIGNED.json")),UTF_8);
        if (CHANNEL.equals("stable")) {
            android.content.SharedPreferences storage=c.getSharedPreferences("prelude_languages",0);
            storage.edit().putInt("serial",99).putString("catalog",new String(signed(catalog),UTF_8)).apply();
            check(!LanguagePacks.restore(c),"beta catalog is never a stable update offer");
        }
        catalog=catalog.replace("\"beta\"","\""+CHANNEL+"\"");
        byte[] clean=signed(catalog);
        reject(()->LanguagePacks.check(c));
        for (String bad:new String[]{
                catalog.replace("\""+CHANNEL+"\"",CHANNEL.equals("beta")?"\"stable\"":"\"beta\""),
                catalog.replace("PreludeLanguages1","PreludeModel1"),
                catalog.replace("\"ja\"","\"zh\""),catalog.replace("\"ja\"","\"ko\""),
                catalog.replace("\"ja\"","\"../\""),
                catalog.replaceFirst("\"expires\":[0-9]+","\"expires\":2"),
                catalog.replaceFirst("\"size\":[0-9]+","\"size\":999999999"),
                catalog.replaceFirst("\"version\":1","\"version\":0"),
                catalog.replaceFirst("\"serial\":1","\"serial\":0")}) {
            server.put(INDEX,signed(bad));
            reject(()->LanguagePacks.check(c));
        }
        byte[] tampered=clean.clone(); tampered[clean.length-10]^=1;
        server.put(INDEX,tampered);
        reject(()->LanguagePacks.check(c));
        server.put(INDEX,clean);
        LanguagePacks.Index index=LanguagePacks.check(c);
        check(index.packs.size()==7,"catalog");
        if (CHANNEL.equals("stable")) {
            android.content.SharedPreferences storage=c.getSharedPreferences("prelude_languages",0);
            check(storage.getInt("serial",0)==99 && storage.getInt("stable_serial",0)==1,
                    "stable serial is independent of earlier beta offers");
        }
        check(LanguagePacks.lastCheck(c)>0 && LanguagePacks.action(c,"es")==LanguagePacks.Action.APP,
                "record verified check time and block a new keyboard on an old client");
        reject(()->LanguagePacks.install(c,"ja")); // minimum app version
        AppUpdate.version=53;
        check(LanguagePacks.action(c,"es")==LanguagePacks.Action.INSTALL && !LanguagePacks.attention(c,"es"),
                "uninstalled languages are not pending updates");
        for (LanguagePacks.Item it:index.packs.values()) {
            String name=it.sha+".plp";
            byte[] data=Files.readAllBytes(source.resolve(name));
            server.put(ROOT+name,Arrays.copyOf(data,data.length/2));
            reject(()->LanguagePacks.install(c,it.code));
            check(LanguagePacks.version(c,it.code)==0,"partial file");
            server.put(ROOT+name,data);
            LanguagePacks.install(c,it.code);
            check(LanguagePacks.version(c,it.code)==1,"active");
            int before=requests.size();
            check(LanguagePacks.engine(c,it.code).code.equals(it.code) && requests.size()==before,"offline inference");
            server.put(ROOT+name,new byte[data.length]);
            reject(()->LanguagePacks.install(c,it.code));
            LanguagePacks.invalidate(it.code);
            check(LanguagePacks.engine(c,it.code).code.equals(it.code),"bad download keeps active version");
            server.put(ROOT+name,data);
        }
        check(LanguageProfile.all().size()==22,"15 downloaded + 7 supplemental layouts");
        for (String id:new String[]{"ja.gojuon","ko.cheonjiin","ko.naratgeul","ko.danmoeum",
                "fr.bepo","de.neo","ru.phonetic"}) {
            LanguageProfile profile=LanguageProfile.get("ext."+id);
            check(profile!=null && profile.supplemental,"supplemental layout "+id);
        }
        LanguagePacks.verifyInstalled(c);
        for (String code:LanguagePacks.codes()) check(!LanguagePacks.attention(c,code),"intact resource "+code);
        EditorTest.verify(c);
        LanguageProfile current=LanguageProfile.forCode("ja").get(1);
        c.getSharedPreferences("settings",0).edit().putString("mode","t9").apply();
        LanguagePacks.select(c,current);
        android.content.SharedPreferences receipts=c.getSharedPreferences("prelude_languages",0);
        String other=CHANNEL.equals("stable") ? "beta" : "stable";
        String fromOther=catalog.replace("\""+CHANNEL+"\"","\""+other+"\"");
        byte[] prior=signed(fromOther);
        int requestsBeforeRestore=requests.size();
        receipts.edit().putString("signed_ja",new String(prior,UTF_8)).apply();
        coldLanguages();
        LanguagePacks.verifyInstalled(c);
        check(!receipts.getBoolean("damaged_ja",false) && LanguagePacks.engine(c,"ja")!=null
                && requests.size()==requestsBeforeRestore,CHANNEL+" restores installed "+other+" keyboard offline");
        receipts.edit().putString("signed_ja",new String(signed(fromOther.replace(
                "\""+other+"\"","\"unknown\"")),UTF_8)).apply();
        reject(()->LanguagePacks.read(c,"ja"));
        receipts.edit().putString("signed_ja",new String(signed(fromOther.replace(
                index.packs.get("ja").sha,index.packs.get("ko").sha)),UTF_8)).apply();
        reject(()->LanguagePacks.read(c,"ja"));
        receipts.edit().putString("signed_ja",new String(prior,UTF_8)).apply();
        server.put(INDEX,prior);
        reject(()->LanguagePacks.check(c));
        server.put(INDEX,clean);
        LanguageEngine j=LanguagePacks.engine(c,"ja");
        LanguageEngine k=LanguagePacks.engine(c,"ko");
        check(!j.code.equals(k.code) && LanguagePacks.engine(c,"ja").code.equals("ja"),"alternating languages");
        LanguagePacks.invalidate("ko");
        check(k!=LanguagePacks.engine(c,"ko"),"invalidating a secondary cache removes its engine");
        LanguagePacks.trim();
        check(j!=LanguagePacks.engine(c,"ja"),"memory trim releases both engines");
        int before=requests.size();
        server.remove(INDEX);
        coldLanguages();
        check(LanguageProfile.all().size()==22 && LanguagePacks.mode(c).equals(current.mode),"offline cold restart");
        check(LanguagePacks.available("ja")==null && LanguagePacks.restore(c)
                && LanguagePacks.available("ja").version==1 && requests.size()==before,"verified offline catalog");
        check(!LanguagePacks.restore(c),"reuse verified catalog");
        check(LanguagePacks.engine(c,"ja").code.equals("ja") && requests.size()==before,"offline cold load");
        String newer=catalog.replace("\"serial\":1","\"serial\":2");
        LanguagePacks.Item ja=index.packs.get("ja");
        server.put(INDEX,signed(newer.replace(ja.sha,index.packs.get("ko").sha)));
        reject(()->LanguagePacks.check(c)); // same version cannot point to different bytes
        server.put(INDEX,signed(newer));
        LanguagePacks.check(c);
        server.put(INDEX,clean);
        reject(()->LanguagePacks.check(c));
        if (args.length==3) {
            newer=updateKorean(newer,Paths.get(args[2]));
            LanguagePacks.select(c,current);
        }
        server.put(INDEX,signed(newer.replaceFirst("\"serial\":[23]","\"serial\":4")
                .replaceFirst("\\{\"code\":\"ja\"[^}]+\\},","")
                .replace("\"revoked\":[]","\"revoked\":[\""+ja.sha+"\"]")));
        LanguagePacks.check(c);
        check(LanguagePacks.mode(c).equals("t9") && LanguageProfile.forCode("ja").isEmpty(),"restore last Chinese layout");
        c.getSharedPreferences("settings",0).edit().putString("mode","ext.ko.missing").apply();
        check(LanguagePacks.mode(c).equals(LanguagePacks.preferred(c,"ko")),"alternate layout");
        c.getSharedPreferences("settings",0).edit().putString("mode","ext.zz.missing")
                .putString("last_chinese","ext.zz.any").apply();
        check(LanguagePacks.mode(c).equals("qwerty"),"invalid fallback");
        reject(()->LanguagePacks.engine(c,"ja"));
        check(LanguagePacks.action(c,"ja")==LanguagePacks.Action.UNAVAILABLE,"withdrawn package not offered");
        String sha=index.packs.get("es").sha;
        LanguagePacks.invalidate("es");
        Files.write(c.getFilesDir().toPath().resolve("languages/"+sha+".plp"),new byte[12]);
        reject(()->LanguagePacks.engine(c,"es"));
        c.getSharedPreferences("settings",0).edit().putString("language_counts_es","prueba").apply();
        LanguagePacks.verifyInstalled(c);
        check(LanguagePacks.action(c,"es")==LanguagePacks.Action.REPAIR && !LanguagePacks.attention(c,"de"),
                "flag only the damaged file");
        LanguagePacks.install(c,"es");
        check(LanguagePacks.action(c,"es")==LanguagePacks.Action.CHECK && LanguagePacks.engine(c,"es")!=null
                && "prueba".equals(c.getSharedPreferences("settings",0).getString("language_counts_es","")),
                "verified repair preserves learning");
        android.content.SharedPreferences choices=c.getSharedPreferences("settings",0);
        choices.edit().putBoolean("onboarded",false).apply();
        InputChoices.bootstrap(choices);
        check(InputChoices.modes(choices).length==0,"available packs cannot opt in on first use");
        String spanish=LanguageProfile.forCode("es").get(0).mode;
        check(InputChoices.save(choices,"en",java.util.Collections.singleton("english"),false,false,false)
                && InputChoices.save(choices,"es",java.util.Collections.singleton(spanish),true,true,true),
                "enable one installed layout");
        check(InputChoices.setQuick(choices,Arrays.asList(spanish,"english")) && InputChoices.disable(choices,"es",false),
                "pause selected pack");
        LanguagePacks.install(c,"es");
        check(!InputChoices.uses(choices,"es") && InputChoices.quick(choices).equals(Arrays.asList("english")),
                "repair cannot re-enable suspended language");
        coldLanguages();
        check(!InputChoices.uses(choices,"es") && InputChoices.resume(choices,"es")
                && InputChoices.quick(choices).equals(Arrays.asList(spanish,"english"))
                && InputChoices.methods(choices,"es").size()==1
                && "prueba".equals(choices.getString("language_counts_es","")),"resume one layout, order and learning");
        check(InputChoices.disable(choices,"es",false),"pause before uninstall");
        LanguagePacks.remove(c,"es");
        check(InputChoices.saved(choices,"es").isEmpty() && !choices.getString(InputChoices.TAP,"").contains(spanish)
                && !InputChoices.option(choices,"es",InputChoices.DICTIONARY),"uninstall removes selection and shortcut");
        check(LanguagePacks.restore(c),"restore valid catalog");
        LanguagePacks.install(c,"es");
        check(!InputChoices.resume(choices,"es") && !InputChoices.uses(choices,"es")
                && InputChoices.needsSetup(choices,spanish) && choices.getString("language_counts_es","").isEmpty(),
                "a new download requires a new explicit choice");
        for (String code:LanguageProfile.FIRST) LanguagePacks.remove(c,code);
        check(LanguageProfile.all().isEmpty(),"remove");
        check(c.getFilesDir().toPath().resolve("languages").toFile().list().length==0,"no temp files");
        System.out.println("PASS "+checks+" language installation checks");
    }
}
