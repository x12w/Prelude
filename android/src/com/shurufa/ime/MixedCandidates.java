package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 排序与候选栏是否已绘制无关。快速确认只需判断整词能否排到第一。 */
final class MixedCandidates {
    private static final MixedCandidates NONE=new MixedCandidates(-1,false);
    final int position;
    private final boolean exact;

    private MixedCandidates(int position,boolean exact) {
        this.position=position;
        this.exact=exact;
    }

    static MixedCandidates rank(String input,Engine chinese,EnglishEngine english,int shift) {
        if (chinese==null || english==null || input.length()<2 || !letters(input)) return NONE;
        boolean pinyin=chinese.isFullPinyin(input);
        int rank=english.dictionaryRank(input);
        int length=input.length();
        boolean exact=length>=3 ? rank<(pinyin ? 5000 : 20000) : rank<1000 && !pinyin;
        if (!exact && (pinyin || length<4)) return NONE;
        int at=pinyin ? 3 : !exact ? 1 : length>=5 ? 0 : length>=3 ? 1 : 2;
        if (shift>0) at++;
        else if (shift<0 && at>1) at--;
        return new MixedCandidates(at,exact);
    }

    // A completion can be tapped, but automatic confirmation never adds untyped letters.
    boolean confirmsInput() { return exact && position == 0; }

    List<String> words(String input,EnglishEngine english) {
        if (position<0) return Collections.emptyList();
        if (exact) return Collections.singletonList(input);
        List<String> result=new ArrayList<>(2);
        for (EnglishEngine.Suggestion suggestion:english.dictionaryCompletions(input,6)) {
            String word=suggestion.word;
            if (!suggestion.corrected && !word.equals(input) && word.startsWith(input)
                    && letters(word) && english.dictionaryRank(word)<20000) {
                result.add(word);
                if (result.size()==2) break;
            }
        }
        return result;
    }

    private static boolean letters(String text) {
        for (int i=0;i<text.length();i++)
            if (text.charAt(i)<'a' || text.charAt(i)>'z') return false;
        return !text.isEmpty();
    }
}
