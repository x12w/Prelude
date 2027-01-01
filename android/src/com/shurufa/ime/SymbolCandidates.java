package com.shurufa.ime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 只对完整读音给出可点选的字面符号。独立于汉字词频、补全、纠错和个人记录。 */
final class SymbolCandidates {
    private static final Map<String, Rule> letters = new HashMap<>();
    private static final Map<String, List<Rule>> digits = new HashMap<>();

    private static final class Rule {
        final String text, spelling;
        final int position;
        Rule(String text, String spelling) {
            this.text = text;
            this.spelling = spelling;
            // 单音节同音字多，给两个汉字留位。明确说出符号名时排在首选之后。
            position = spelling.indexOf(' ') < 0 ? 2 : 1;
        }

        /** 手动分词只能落在真实音节边界。九键已锁定的字母必须逐个匹配。 */
        boolean matches(String input, boolean t9) {
            int j = 0;
            for (int i = 0; i < input.length(); i++) {
                char c = input.charAt(i);
                if (j == spelling.length())
                    return t9 && c == '\'' && i == input.length() - 1 && i > 0 && Character.isLetter(input.charAt(i-1));
                if (spelling.charAt(j) == ' ') {
                    j++;
                    if (c == '\'') continue;
                }
                char py = spelling.charAt(j++);
                if (c != py && !(t9 && c == KeyGeometry.t9Digit(py))) return false;
            }
            return j == spelling.length();
        }
    }

    static {
        for (String[] row : SymbolData.pinyin()) {
            for (int i = 1; i < row.length; i++) {
                String name = row[i], key = name.replace(" ", "");
                Rule rule = new Rule(row[0], name);
                if (letters.put(key, rule) != null) throw new IllegalArgumentException(name);
                String t9 = KeyGeometry.toT9(key);
                List<Rule> options = digits.get(t9);
                if (options == null) digits.put(t9, options = new ArrayList<>());
                options.add(rule);
            }
        }
    }

    static void insert(List<Engine.Candidate> result, String input, boolean t9) {
        if (input.length() < 3 || input.length() > 22) return;
        String code = input.replace("'", "");
        Rule match = null;
        if (!t9) {
            match = letters.get(code);
            if (match == null || !match.matches(input, false)) return;
        } else {
            List<Rule> choices = digits.get(KeyGeometry.toT9(code));
            if (choices == null) return;
            for (Rule item : choices) {
                if (item.matches(input, true)) { match = item; break; }
            }
            if (match == null) return;
        }
        String entered = match.spelling.replace(' ', '\'');
        if (result.isEmpty()) {
            // 旧基础词典把“率”记作 lu，手动分词 yuan'zhou'lv 可能连一个词都没有。
            // 只在完整名称精确命中且无文字候选时补上词名，避免空格或连打自动提交符号。
            if (!match.text.equals("π")) return;
            Engine.Candidate name = new Engine.Candidate("圆周率", "圆周率", input.length(), 0, new int[0], 0, false);
            name.extra = "yuan zhou lv";
            name.entered = entered;
            result.add(name);
        }
        for (Engine.Candidate c : result) if (match.text.equals(c.text)) return;
        Engine.Candidate symbol = new Engine.Candidate(match.text, match.text, input.length(),
                result.get(result.size() - 1).score, new int[0], 0, false);
        symbol.symbolInput = input;
        symbol.entered = entered;
        result.add(Math.min(match.position, result.size()), symbol);
    }

    private SymbolCandidates() {}
}
