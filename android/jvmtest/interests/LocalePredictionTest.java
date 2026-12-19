package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Optional end-to-end replay against locally verified language archives. */
final class LocalePredictionTest {
    private static void check(boolean ok,String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static boolean found(List<String> options,String target) {
        for (String s:options) if (s.equalsIgnoreCase(target)) return true;
        return false;
    }

    static void run(Path root,Path index,InterestStore.Library full,InterestCatalog.Selection selected)
            throws Exception {
        int files=0;
        for (String row:Files.readAllLines(index)) {
            String[] cols=row.split("\t");
            String code=cols[0];
            InterestLexicon lex=selected.forLanguage(code);
            int version=Integer.parseInt(cols[1]);
            byte[] bytes=Files.readAllBytes(index.getParent().resolve(cols[2]+".plp"));
            String sha=LanguageArchive.digest(bytes);
            check(sha.equals(cols[2]),code+" language archive");
            LinkedHashMap<String,WordPack.Term> words=new LinkedHashMap<>();
            LinkedHashMap<String,String[]> pairs=new LinkedHashMap<>();
            for (InterestCatalog.Pack p:full.forLanguage(code).packs.values()) {
                for (WordPack.Term t:p.words) words.put(t.word+"\t"+t.reading,t);
                for (String[] link:p.local.links) pairs.put(link[0]+"\t"+link[1],link);
            }
            if ("en".equals(code)) {
                EnglishArchive data=new EnglishArchive(name -> Files.newInputStream(
                        root.resolve(name.equals("daily-en.bin") || name.equals("spoken-en.tsv") ? "prediction" : "android/models").resolve(name)),
                        version,sha,bytes);
                data.verify();
                EnglishEngine engine=data.open(true);
                try {
                    english(engine,lex,words.values(),pairs.values());
                } finally {
                    engine.loadDaily(null);
                }
            } else {
                LanguageArchive data=new LanguageArchive(code,version,sha,bytes);
                LanguageEngine engine=new LanguageEngine(data);
                for (LanguageProfile p:data.profiles) {
                    replay(engine,p,lex,words.values(),pairs.values(),selected.forLanguage("en"));
                    engine.clearContext();
                }
            }
            files++;
        }
        check(files==8,"eight local language archives");
    }

    private static void english(EnglishEngine engine,InterestLexicon lex,Collection<WordPack.Term> words,
                                Collection<String[]> pairs) {
        int full=0, prefixes=0, prefixCases=0, next=0;
        for (WordPack.Term t:words) {
            String raw=t.word.toLowerCase(Locale.ROOT);
            LanguageEngine.Result strip=EnglishCandidates.build(engine,raw,"",true,false,false,false,
                    Collections.emptyList(),lex);
            check(strip.conversion.equals(raw),"unintended autocorrection "+t.word);
            if (strip.words.contains(t.word)) full++;
            if (raw.length()>2) prefixCases++;
            if (raw.length()>2 && found(EnglishCandidates.build(engine,raw.substring(0,raw.length()-1),
                    "",true,false,false,false,Collections.emptyList(),lex).words,t.word)) prefixes++;
        }
        for (String[] pair:pairs) if (found(engine.predict(pair[0],12,lex),pair[1])) next++;
        LanguageEngine.Result trial=EnglishCandidates.build(null,"lfg","",false,false,false,false,
                Collections.emptyList(),lex);
        check(trial.words.contains("LFG") && "lfg".equals(trial.conversion),"practice can offer LFG");
        engine.privacy=true;
        check(!EnglishCandidates.build(engine,"lfg","",false,false,false,false,
                Collections.emptyList(),lex).words.contains("LFG"),"private English suggestions");
        check(engine.predict("looking",12,lex).isEmpty(),"English private prediction");
        engine.privacy=false;
        System.out.println("en exact="+full+"/"+words.size()+" prefix="+prefixes+"/"+prefixCases+" next="+next+"/"+pairs.size());
        check(full==words.size() && prefixes>0 && next>0,"English dictionary recall");
    }

    private static LanguageEngine.Result result(LanguageEngine engine,LanguageProfile profile,String raw,
                    String[] left,InterestLexicon lex,boolean useDictionary,boolean useModel) {
        return engine.predict(profile,raw,left,Collections.emptyMap(),true,false,false,true,
                useDictionary,useModel,lex);
    }

    private static void replay(LanguageEngine engine,LanguageProfile p,InterestLexicon lex,
                    Collection<WordPack.Term> words,Collection<String[]> pairs,InterestLexicon other) {
        String[] none=new String[0];
        int n=0, full=0, prefixes=0, prefixCases=0, initials=0, onsetCases=0, next=0;
        for (WordPack.Term t:words) {
            String raw=p.kana() ? t.reading : ScriptInput.fold(p.code,t.reading);
            check(!raw.isEmpty(),p.mode+" empty reading");
            if (++n==1) {
                check(result(engine,p,raw,none,lex,false,true).words.isEmpty(),"disabled dictionary");
                check(result(engine,p,raw,none,other,true,true).words.equals(
                        result(engine,p,raw,none,InterestLexicon.EMPTY,true,true).words),"language boundary");
            }
            LanguageEngine.Result complete=result(engine,p,raw,none,lex,true,true);
            if (found(complete.words,t.word)) full++;
            if (raw.length()>2) prefixCases++;
            if (raw.length()>2 && found(result(engine,p,raw.substring(0,raw.length()-1),none,
                    lex,true,true).words,t.word)) prefixes++;
            if (p.korean() && t.word.length()>1) onsetCases++;
            if (p.korean() && t.word.length()>1 && found(result(engine,p,ScriptInput.initials(t.word),
                    none,lex,true,true).words,t.word)) initials++;
        }
        for (String[] pair:pairs)
            if (found(result(engine,p,"",new String[]{pair[0]},lex,true,true).words,pair[1])) next++;
        System.out.println(p.mode+" exact="+full+"/"+n+" prefix="+prefixes+"/"+prefixCases
                +(p.korean() ? " onset="+initials+"/"+onsetCases : "")
                +" next="+next+"/"+pairs.size());
        check(n>0 && full==n && prefixes>0 && next>0 && (!p.korean() || initials>0),p.mode+" dictionary recall");
    }
}
