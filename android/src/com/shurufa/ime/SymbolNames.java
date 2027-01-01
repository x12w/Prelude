package com.shurufa.ime;

import java.util.HashMap;
import java.util.Map;

/** Exact, optional literals for built-in and downloaded keyboards. Keep these
 * separate from user frequencies, language models, and long-press mappings. */
final class SymbolNames {
    private static final String[] CODES={"zh","en","ja","ko","es","fr","de","pt","ru"};
    private static final Map<String,String> TABLE=new HashMap<>();

    static {
        // Wubi and handwriting use literals. Pinyin and T9 use SymbolCandidates.
        for (String[] row : SymbolData.local()) {
            if (row.length != CODES.length + 1) throw new IllegalArgumentException(row[0]);
            for (int i = 0; i < CODES.length; i++) {
                String code = CODES[i];
                for (String spelling : row[i + 1].split(" ")) {
                    String key = code + ":" + ScriptInput.fold(code, spelling);
                    String old = TABLE.put(key, row[0]);
                    if (old != null && !old.equals(row[0])) throw new IllegalArgumentException(key);
                }
            }
        }
    }

    static String find(String code,String input) {
        if (input.isEmpty() || input.length()>48) return null;
        String literal=TABLE.get(code+":"+ScriptInput.strokes(code,input));
        if (literal!=null && code.equals("zh")) {
            int i=",.:;?!".indexOf(literal);
            if (i>=0) return "，。：；？！".substring(i,i+1);
            if (literal.equals("…")) return "……";
        }
        return literal;
    }
}
