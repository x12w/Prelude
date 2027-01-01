package com.shurufa.ime;

import java.util.Collections;
import java.util.HashSet;

/** 以完整字符串上屏。空格、反斜线、组合附标均为颜文字的一部分。 */
final class Kaomoji {
    private Kaomoji() { }
    static final String[] TABS = {"最近", "开心", "喜欢", "委屈", "害羞", "生气", "惊讶", "打气", "日常"};
    static final String[][] CATS = SymbolData.faces();

    private static final HashSet<String> KNOWN = new HashSet<>();
    static { for (String[] category : CATS) Collections.addAll(KNOWN, category); }
    static boolean contains(String item) { return KNOWN.contains(item); }
}
