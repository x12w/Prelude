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
        // A catalog can update only some languages. Keep the common version as a fallback.
        int version=Integer.getInteger("languageVersion."+code,Integer.getInteger("languageVersion",1));
        Path archive=folder.resolve(System.getProperty("languageDirectory","v1"));
        byte[] blob=Files.readAllBytes(archive.resolve(sha+".plp"));
        check(blob.length==Integer.parseInt(spec.split(" ")[1]),"length");
        LanguageArchive pack = new LanguageArchive(code,version,sha,blob);
        for (int i=0; i<4; i++) {
            try {
                byte[] corrupted = blob.clone();
                if (i==0) corrupted[corrupted.length/2] ^= 1;
                if (i==1) corrupted = Arrays.copyOf(corrupted, corrupted.length/2);
                new LanguageArchive(i==2 ? "zz" : code, i==3 ? version+1 : version,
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

    static void contract(LanguageEngine e,LanguageProfile p) {
        String code=p.code;
        Map<String,Integer> empty=Collections.emptyMap();
        String[] none={};
        for (String[] sample:new String[][]{
                {"ja","konn","こんにちは","ありがとう","ございます","buta","🐖"},
                {"ko","dsgt","안녕하세요","안녕하세요","반가워요","ehowl","🐖"},
                {"es","espanol","español","muchas","gracias","corazon","❤️"},
                {"fr","éco","école","merci","beaucoup","coeur","❤️"},
                {"de","strasse","Straße","vielen","Dank","herz","❤️"},
                {"pt","coracao","coração","boa","noite","coracao","❤️"},
                {"ru","прив","привет","доброе","утро","кот","🐱"}}) {
            if (!sample[0].equals(code)) continue;
            LanguageEngine.Result prefix=e.predict(p,sample[1],none,empty,true,true,true);
            check(prefix.words.get(0).equals(sample[2]),"prefix "+code+prefix.words);
            List<String> next=e.predict(p,"",new String[]{sample[3]},empty,true,true,true).words;
            check(next.contains(sample[4]) && next.indexOf(sample[4])<4,"phrase "+code+next);
            LanguageEngine.Result r=e.predict(p,sample[5],none,empty,true,true,true);
            check(!r.emojis.isEmpty() && r.emojis.get(0).equals(sample[6]),"common emoji "+code+r.emojis);
            check(r.words.contains(sample[6]),"inline emoji");
            int n=0, last=-4;
            for (int i=0; i<r.words.size(); i++) if (r.emojis.contains(r.words.get(i))) {
                check(i-last>=4 && i>=1,"spacing "+r.words);
                last=i; n++;
            }
            check(n<=2,"bounded inline emoji");
            check(e.predict(p,sample[5],none,empty,true,false,false).emojis.isEmpty(),"no emoji");
        }
        if (p.japanese()) {
            String[] recovered=e.japaneseContext(new String[]{"私は日本語が好きです"});
            check(String.join("",recovered).equals("私は日本語が好きです") &&
                    Arrays.asList(recovered).contains("が") &&
                    recovered[recovered.length-1].equals("です"),"Japanese editor phrase boundaries");
            String[] chosen={"日本","語","です"};
            check(Arrays.equals(chosen,e.japaneseContext(chosen)),"known selections stay separate");
            char[] longInput=new char[320];
            Arrays.fill(longInput,'鿿');
            check(e.japaneseContext(new String[]{new String(longInput)}).length==e.candidates.window,
                    "unknown Japanese text bounded");
            check(e.predict(p,"konn",none,empty,true,true,false).conversion.equals("こん"),"no suffix on Space");
            check(e.predict(p,"konnichih",none,empty,true,true,false).conversion.equals("こんにちh"),"unresolved consonant");
            check(e.predict(p,"toukyou",none,empty,true,true,false).conversion.equals("東京"),"kana conversion");
        } else if (p.korean()) {
            for (String w : new String[]{"안녕하세요","감사합니다","오늘","지금","고마워요"}) {
                String keys=ScriptInput.fold("ko",w);
                String part=keys.substring(0,(keys.length()+1)/2);
                LanguageEngine.Result r=e.predict(p,part,none,empty,true,true,false);
                int rank=r.words.indexOf(w);
                check(rank>=0 && rank<5,"Korean completion "+w+" "+r.words);
                check(r.conversion.equals(ScriptInput.compose("ko",part)),"Korean Space is literal");
                check(!e.predict(p,part,none,empty,true,false,false,false).words.contains(w),
                        "Korean completion off");
                check(e.predict(p,keys,none,empty,true,true,false).conversion.equals(w),"whole syllable");
            }
            for (String w : new String[]{"고마워","좋아요","안녕하세요","잠깐만","생일"}) {
                String q=ScriptInput.initials(w);
                LanguageEngine.Result r=e.predict(p,q,none,Collections.singletonMap(w,8),true,false,false);
                check(r.words.contains(w) && r.words.contains(ScriptInput.compose("ko",q)),"initials "+w);
                for (String candidate:r.known.keySet())
                    check(ScriptInput.initials(candidate).startsWith(q),"different initials");
            }
            check(!e.predict(p,"dsgt",none,empty,true,false,false,false).words.contains("안녕하세요"),
                    "no long initials when completion off");
            String shortKey=ScriptInput.fold("ko","자");
            LanguageEngine.Result r=e.predict(p,shortKey,none,empty,true,true,false);
            check(!r.emojis.isEmpty() && r.words.indexOf(r.emojis.get(0))==5,"short Korean emoji");
            String glyph=r.emojis.get(0);
            check(e.predict(p,shortKey,none,Collections.singletonMap(glyph,2),true,true,false)
                    .words.indexOf(glyph)==1,"learned Korean emoji");
        } else if (code.equals("fr")) {
            for (String s:new String[]{"é","É","Éc","ÉCO"}) {
                LanguageEngine.Result r=e.predict(p,s,none,empty,true,true,true);
                for (String w:r.words) if (!r.emojis.contains(w)) check(w.startsWith(s.substring(0,1)),"mark "+w);
            }
            check(e.predict(p,"e",none,empty,true,true,false).emojis.isEmpty(),"single ambiguous key");
            check(e.predict(p,"éocle",none,empty,true,true,false).words.contains("école"),"accent and swapped keys");
            check(!e.predict(p,"bonj",none,empty,true,false,false,false).words.contains("bonjour"),"completion off");
            check(!e.predict(p,"bonjor",none,empty,false,false,false).words.contains("bonjour"),"correction off");
            LanguageEngine.Result upper=e.predict(p,"BONJ",none,empty,true,true,false);
            check("bonjour".equals(upper.known.get("BONJOUR")),"canonical word in memory");
        } else if (code.equals("ru")) {
            for (String w:e.predict(p,"ё",none,empty,true,false,false).words)
                check(w.startsWith("ё"),"explicit ё");
        }
    }

    // Check the preparation and runtime representations before trusting key accuracy.
    static void strokes(Path folder,LanguageEngine engine) throws Exception {
        Path data=folder.resolve("out/"+engine.code);
        byte[] expected=Files.readAllBytes(data.resolve("valid.keys"));
        int i=0;
        for (String line:Files.readAllLines(data.resolve("valid.lines"))) {
            check(expected[i++]==0,"sentence break "+engine.code);
            int word=0;
            for (String term:line.split(" ")) {
                if (word++!=0 && !engine.code.equals("ja")) check(expected[i++]==1,"word break");
                String reading=term.substring(term.indexOf(':')+1);
                String keys=ScriptInput.fold(engine.code,reading).toLowerCase(java.util.Locale.ROOT);
                for (int k=0; k<keys.length(); k++) {
                    int id=engine.alphabet.indexOf(keys.charAt(k));
                    if (id>=0 && (i>=expected.length || expected[i++]!=id+2))
                        throw new AssertionError(engine.code+" stroke "+i+" "+reading+" "+keys);
                }
            }
        }
        check(i==expected.length,"stroke count "+engine.code);
    }

    public static void main(String[] args) throws Exception {
        Path folder = Paths.get(args[0]);
        for (String code : LanguageProfile.FIRST) {
            long start = System.nanoTime();
            LanguageEngine engine = load(folder,code);
            System.out.println(code+" loaded "+engine.entries.length+" in "+(System.nanoTime()-start)/1000000+"ms");
            LanguageProfile p = LanguageProfile.forCode(code).get(0);
            contract(engine,p);
            strokes(folder,engine);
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
                String[] context={n.words.get(0),follow.words.get(0)};
                float[] fused=engine.predict(alt,"",context,learned,true,false,true).prior;
                float[] single=engine.predict(alt,"",context,learned,true,false,true,true,true,false).prior;
                check(!Arrays.equals(fused,single)==(engine.candidates.window>8),"versioned first-key model");
                check(Arrays.equals(engine.predict(alt,"",context,learned,true,false,true).prior,fused),
                        "restore candidate probabilities after disabling");
                float[] plain=engine.predict(alt,"",context,learned,true,false,true,true,false,false).prior;
                engine.predict(alt,"",new String[]{n.words.get(1)},learned,true,false,true);
                check(Arrays.equals(engine.predict(alt,"",context,learned,true,false,true,true,false,true).prior,plain),
                        "dictionary disabled ignores earlier words");
                engine.clearContext();
                check(Arrays.equals(engine.predict(alt,"",previous,learned,true,false,true).prior,n.prior),
                        "fresh field has no previous first-key context");
                String chosen = n.words.get(3);
                learned.put(chosen,8);
                check(engine.predict(alt,"",previous,learned,true,true,true).words.indexOf(chosen)<3,"learning");
                learned.clear();
            }
        }
        System.out.println(checks+" language assertions");
    }
}
