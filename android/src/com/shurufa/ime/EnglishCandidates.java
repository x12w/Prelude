package com.shurufa.ime;

import java.util.List;

/** The first item remains the word accepted by Space. Literal symbols and
 * emoji require an explicit pick, even when a name has no word completion. */
final class EnglishCandidates {
    static LanguageEngine.Result build(EnglishEngine engine,String typed,String previous,boolean auto,
            boolean lock,boolean symbols,boolean emoji,List<String> recent) {
        LanguageEngine.Result result=new LanguageEngine.Result();
        if (typed.isEmpty()) return result;
        List<String> out=result.words;
        String correction=auto && engine!=null ? engine.autoCorrect(typed,previous) : null;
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
