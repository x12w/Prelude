package com.shurufa.ime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class LanguageTest {
    static int checks;
    static void check(boolean condition,String why) {
        checks++;
        if (!condition) throw new AssertionError(why);
    }
    static LanguageEngine load(Path folder,String code) throws Exception {
        String spec=Files.readAllLines(folder.resolve("pack.log")).stream()
                .filter(s -> s.startsWith(code+" ")).findFirst().get();
        String sha = spec.split(" ")[2];
        byte[] blob=Files.readAllBytes(folder.resolve("v1/"+sha+".plp"));
        check(blob.length==Integer.parseInt(spec.split(" ")[1]),"length");
        LanguageArchive pack = new LanguageArchive(code,1,sha,blob);
        for (int i=0; i<4; i++) {
            try {
                byte[] corrupted = blob.clone();
                if (i==0) corrupted[corrupted.length/2] ^= 1;
                if (i==1) corrupted = Arrays.copyOf(corrupted, corrupted.length/2);
                new LanguageArchive(i==2 ? "zz" : code, i==3 ? 2 : 1,
                        i==1 ? LanguageArchive.digest(corrupted) : sha,corrupted);
                throw new AssertionError("corruption: "+i);
            } catch (IOException expected) { checks++; }
        }
        LanguageProfile.register(code,pack.profiles);
        check(pack.profiles.size()>=2,code+" presets");
        return new LanguageEngine(pack);
    }

    static String[] cases(String code) {
        switch (code) {
            case "ja": return new String[]{"konnichiha","konnichiwa","arigatou","nihongo","tokyo","toukyou","kyouhatenki","gakkou","ashita","neko","buta","oha","watashi","konn","kanji","ohayougozaimasu","arigatougozaimasu","yoroshikuonegai"};
            case "ko": return new String[]{"dkssud","dkssudgktpdy","rkatkgkqslek","gksrnr","dks","gks","dsgt","rkddkwl","ehowl"};
            case "es": return new String[]{"hola","buen","gracias","corazon","espanol","donde","manana","gato","hols","hloa","niño","que"};
            case "pt": return new String[]{"bom","ola","obrig","voce","coracao","portugues","obrigdo","cachorro"};
            case "de": return new String[]{"hal","hallo","guten","schon","strasse","grusse","munchen","danke","katze"};
            case "fr": return new String[]{"bonjour","merci","éco","ecole","cafe","coeur","francais","ça","chat","bonjor","bonj"};
            case "ru": return new String[]{"прив","привет","здрав","спасибо","хоро","кошк","кот","ежик","превет"};
        }
        throw new IllegalArgumentException(code);
    }

    public static void main(String[] args) throws Exception {
        Path folder = Paths.get(args[0]);
        for (String code : LanguageProfile.FIRST) {
            long start = System.nanoTime();
            LanguageEngine engine = load(folder,code);
            System.out.println(code+" loaded "+engine.entries.length+" in "+(System.nanoTime()-start)/1000000+"ms");
            LanguageProfile p = LanguageProfile.forCode(code).get(0);
            Map<String,Integer> learned = new HashMap<>();
            String[] previous = {};
            for (String raw : cases(code)) {
                LanguageEngine.Result r = engine.predict(p,raw,previous,learned,true,true,true);
                List<String> w = r.words;
                System.out.println(code+" "+raw+" "+w.subList(0,Math.min(6,w.size())));
                check(w.contains(ScriptInput.compose(code, raw)),"literal");
                check(r.prior.length == p.letters.length(),"key width");
                double total=0;
                for (float x:r.prior) { check(x>0 && x<1,"range"); total+=x; }
                check(Math.abs(total-1)<.001,"prior mass");
                check(!engine.predict(p,raw,previous,learned,false,false,false).words.isEmpty(),"private literal");
            }
            for (LanguageProfile alt:LanguageProfile.forCode(code)) {
                LanguageEngine.Result n = engine.predict(alt,"",previous,learned,true,true,true);
                check(n.words.size()>=10 && n.prior.length==alt.letters.length(),"cold start");
                LanguageEngine.Result follow = engine.predict(alt,"",new String[]{n.words.get(0)},learned,true,true,true);
                check(!n.words.equals(follow.words),"context");
                String chosen = n.words.get(3);
                learned.put(chosen,8);
                check(engine.predict(alt,"",previous,learned,true,true,true).words.indexOf(chosen)<3,"learning");
                learned.clear();
            }
        }
        System.out.println(checks+" language assertions");
    }
}
