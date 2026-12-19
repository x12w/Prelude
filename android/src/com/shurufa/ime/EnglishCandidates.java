package com.shurufa.ime;

import java.util.List;

/** The first item remains the word accepted by Space. Literal symbols and
 * emoji require an explicit pick, even when a name has no word completion. */
final class EnglishCandidates {
    static LanguageEngine.Result build(EnglishEngine engine,String typed,String previous,boolean auto,
            boolean lock,boolean symbols,boolean emoji,List<String> recent) {
        return build(engine,typed,previous,auto,lock,symbols,emoji,recent,InterestLexicon.EMPTY);
    }

    static LanguageEngine.Result build(EnglishEngine engine,String typed,String previous,boolean auto,
            boolean lock,boolean symbols,boolean emoji,List<String> recent,InterestLexicon interests) {
        if (engine!=null && engine.privacy || !"en".equals(interests.language)) interests=InterestLexicon.EMPTY;
        LanguageEngine.Result result=new LanguageEngine.Result();
        if (typed.isEmpty()) return result;
        List<String> out=result.words;
        String correction=auto && engine!=null && !interests.contains(typed) ? engine.autoCorrect(typed,previous) : null;
        if (correction!=null) out.add(EnglishEngine.matchCase(typed,correction,lock));
        if (!out.contains(typed)) out.add(typed);
        result.conversion=out.get(0);
        if (symbols) {
            result.symbol=SymbolNames.find("en",typed);
            if (result.symbol!=null) out.add(result.symbol);
        }
        if (engine!=null) for (EnglishEngine.Suggestion item:engine.suggest(typed,previous,12)) {
            String word=EnglishEngine.matchCase(typed,item.word,lock);
            if (!out.contains(word) && !word.equalsIgnoreCase(typed)) out.add(word);
        }
        if (interests!=InterestLexicon.EMPTY) {
            String left=WordContext.last(WordContext.english(previous));
            int count=0;
            for (InterestLexicon.Hit hit:interests.lookup(typed.toLowerCase(java.util.Locale.ROOT),left,true)) {
                String word=EnglishEngine.matchCase(typed,hit.entry.word,lock);
                if (word.equals(typed)) continue;
                // Preserve the literal typed case (including ordinary Space), and
                // offer the dictionary's original acronym or brand spelling separately.
                int at=(hit.exact || hit.related || typed.length()>=3 ? 1 : 3)
                        +(result.symbol==null ? 0 : 1)+count*2;
                int previousIndex=out.indexOf(word);
                if (previousIndex>=0 && previousIndex<=at) continue;
                if (previousIndex>=0) out.remove(previousIndex);
                out.add(Math.min(at,out.size()),word);
                if (++count==3) break;
            }
        }
        if (emoji) {
            EmojiSuggestions pool=new EmojiSuggestions();
            pool.english(typed);
            if (result.symbol!=null) pool.reserveSymbol(result.symbol,out.indexOf(result.symbol));
            if (!pool.empty()) {
                EmojiSuggestions.Ranked ranked=pool.rank(recent,out.size(),2);
                result.emojis.addAll(ranked.all);
                for (int i=0;i<ranked.inline.size();i++) out.add(ranked.positions[i],ranked.inline.get(i));
            }
        }
        return result;
    }
}
